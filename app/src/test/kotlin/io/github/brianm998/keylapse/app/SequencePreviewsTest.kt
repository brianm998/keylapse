package io.github.brianm998.keylapse.app

import io.github.brianm998.keylapse.app.playback.Viewport
import io.github.brianm998.keylapse.app.thumbs.SequencePreviews
import io.github.brianm998.keylapse.app.thumbs.previewJobs
import io.github.brianm998.keylapse.app.thumbs.removeOldPreviewFiles
import io.github.brianm998.keylapse.core.*
import io.github.brianm998.keylapse.engine.*
import io.github.brianm998.keylapse.project.*
import io.github.brianm998.keylapse.render.preview.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*

/** One owner per sequence: one cache, one queue set per engine that is set up, the active engine first. */
class SequencePreviewsTest {
    private val exposure = ControlKey("exposure", InterpolationKind.LINEAR, SettingValue.Numeric(0.0))
    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())

    @AfterTest fun stop() = scope.cancelAndWait()

    private fun layer(vararg frames: Pair<Int, Double>) =
        KeyframeLayer(listOf(Keyframes(exposure, frames.map { Keyframe(it.first, SettingValue.Numeric(it.second)) })))

    private fun sources(dir: Path, count: Int): Path {
        val src = Files.createDirectory(dir.resolve("src"))
        for (n in 1..count) Files.write(src.resolve("$n.raw"), byteArrayOf(n.toByte()))
        return src
    }

    /** "fake" is active; "other" is set up as well unless [otherSetUp] is false. */
    private fun project(src: Path, count: Int, otherSetUp: Boolean = true, otherVersion: String = "1.0"): Project {
        val one = Project(
            src.toString(), (1..count).map { FrameRecord("$it.raw", 1, 1) }, EngineRef("fake", "1.0"),
            preview = PreviewSettings(64, 48),
        ).withKeyframes(layer(1 to 0.0, count to 1.0))
        if (!otherSetUp) return one
        return one.withEngine(EngineRef("other", otherVersion)).withKeyframes(layer(2 to 1.0)).withEngine(EngineRef("fake", "1.0"))
    }

    private class Counting(
        private val out: Path,
        override val id: String,
        private val log: MutableList<Pair<String, Int>>,
        @Volatile var delayMs: Long = 0,
        private val detection: Detection = Detection.Installed("1.0", Path.of("fake-engine")),
    ) : RawEngine by FakeEngine(out, id, detection) {
        val jobs: MutableList<Int> = Collections.synchronizedList(ArrayList())
        val finished = AtomicInteger()
        val running = AtomicInteger()
        private val calls = AtomicInteger()

        override suspend fun renderPreviews(jobs: List<FrameJob>, longEdge: Int): Flow<FrameResult> = flow {
            this@Counting.jobs += jobs.map { it.index }
            for (j in jobs) log += id to j.index
            running.incrementAndGet()
            try {
                if (delayMs > 0) delay(delayMs)
                emitAll(FakeEngine(out.resolve("run-${calls.incrementAndGet()}"), id).renderPreviews(jobs, longEdge))
                finished.addAndGet(jobs.size)
            } finally {
                running.decrementAndGet()
            }
        }
    }

    private suspend fun until(what: String, check: () -> Boolean) {
        try {
            withTimeout(60_000) { while (!check()) delay(10) }
        } catch (e: TimeoutCancellationException) {
            fail("timed out waiting for $what")
        }
    }

    private class Rig(
        val previews: SequencePreviews,
        val projects: MutableStateFlow<Project>,
        val playing: MutableStateFlow<Boolean>,
        val boost: MutableStateFlow<Boolean>,
        val cache: PreviewCache,
    ) {
        fun ready(id: String) = previews.progress.value[id]?.ready ?: 0
    }

    private fun rig(dir: Path, p: Project, vararg engines: RawEngine, playing: Boolean = false): Rig {
        val byId = engines.associateBy { it.id }
        val projects = MutableStateFlow(p)
        val flag = MutableStateFlow(playing)
        val boost = MutableStateFlow(false)
        val cache = PreviewCache(dir.resolve("cache"), 100_000_000)
        val previews = SequencePreviews(scope, cache, 64, { ref -> byId[ref.id] ?: error("${ref.id} is not set up here") }, projects, boost, flag)
        return Rig(previews, projects, flag, boost, cache)
    }

    @Test
    fun baseAndResolvedPreviewsUseSeparateQueueKeys(@TempDir dir: Path) = runBlocking {
        val p = project(sources(dir, 3), 3, otherSetUp = false).withBase(BaseLayer(mapOf("exposure" to SettingValue.Numeric(0.25))))
        val r = rig(dir, p, Counting(dir.resolve("out"), "fake", ArrayList()))
        try {
            r.previews.setViewer(Viewport(1, null, emptyList()))
            val queues = withTimeout(10_000) { r.previews.active.filterNotNull().first() }
            withTimeout(10_000) { queues.statuses.first { it[1] is PreviewStatus.Ready } }
            r.previews.setViewer(Viewport(1, -1, emptyList()))
            val result = withTimeout(10_000) { queues.statuses.first { it[-1] is PreviewStatus.Ready } }
            assertNotEquals(result[-1], result[1])
        } finally { r.previews.close() }
    }

    @Test
    fun withOneEngineTheViewerAndTheStripShareEveryRender(@TempDir dir: Path) = runBlocking {
        val log = Collections.synchronizedList(ArrayList<Pair<String, Int>>())
        val fake = Counting(dir.resolve("out"), "fake", log)
        val r = rig(dir, project(sources(dir, 8), 8, otherSetUp = false), fake)
        try {
            // The Frame view and the strip want the same frames, and the strip wants more.
            r.previews.setViewer(Viewport(2, null, listOf(3, 4, 5)))
            r.previews.setView(2, setOf(1, 2, 3, 4, 5, 6))
            until("all frames ready") { r.ready("fake") == 8 }
            assertEquals((1..8).toList(), fake.jobs.sorted(), "each frame was rendered exactly once")
            assertEquals(8, r.cache.count)
        } finally { r.previews.close() }
    }

    @Test
    fun twoEnginesBothRenderWithoutSwitchingTheActiveOneFirst(@TempDir dir: Path) = runBlocking {
        val log = Collections.synchronizedList(ArrayList<Pair<String, Int>>())
        val fake = Counting(dir.resolve("out"), "fake", log)
        val other = Counting(dir.resolve("out2"), "other", log)
        val r = rig(dir, project(sources(dir, 8), 8), fake, other)
        try {
            r.previews.setViewer(Viewport(1, null, listOf(2, 3)))
            until("both engines ready") { r.ready("fake") == 8 && r.ready("other") == 8 }
            val order = synchronized(log) { log.toList() }
            assertEquals(16, order.size)
            assertTrue(order.indexOfLast { it.first == "fake" } < order.indexOfFirst { it.first == "other" }, "$order")
            assertEquals(setOf("fake", "other"), r.previews.engineIds)
            assertEquals(2, r.cache.count / 8, "one cache holds both engines' pictures")
            assertEquals(16, r.cache.count)
            // Switching the active engine reuses the queues and renders nothing again.
            val queues = r.previews.queuesOf("other")
            r.projects.value = r.projects.value.withEngine(EngineRef("other", "1.0"))
            until("other is active") { r.previews.active.value?.ref?.id == "other" }
            assertSame(queues, r.previews.active.value)
            awaitQuiet("the switch to other", busy = { r.previews.active.value?.rendering() == true }, calls = { fake.jobs.size + other.jobs.size })
            assertEquals(8, fake.jobs.size)
            assertEquals(8, other.jobs.size)
        } finally { r.previews.close() }
    }

    @Test
    fun aSliderEditOnTheActiveEngineIsServedBeforeMoreBackgroundWork(@TempDir dir: Path) = runBlocking {
        val log = Collections.synchronizedList(ArrayList<Pair<String, Int>>())
        val fake = Counting(dir.resolve("out"), "fake", log)
        val other = Counting(dir.resolve("out2"), "other", log, delayMs = 600)
        val r = rig(dir, project(sources(dir, 6), 6), fake, other)
        try {
            r.previews.setViewer(Viewport(1, null, emptyList()))
            until("active ready and background started") { r.ready("fake") == 6 && other.running.get() > 0 }
            val finishedBefore = other.finished.get()
            val edited = r.projects.value.withKeyframes(layer(1 to 0.0, 6 to 2.0))
            val before = r.previews.active.value!!.normal.statuses.value[6]
            r.projects.value = edited
            until("edit rendered") { r.previews.active.value!!.normal.statuses.value[6].let { it is PreviewStatus.Ready && it != before } }
            assertEquals(finishedBefore, other.finished.get(), "no background batch finished before the edit was served")
            until("background resumes and finishes") { r.ready("other") == 6 }
        } finally { r.previews.close() }
    }

    @Test
    fun nothingBackgroundStartsWhilePlaying(@TempDir dir: Path) = runBlocking {
        val log = Collections.synchronizedList(ArrayList<Pair<String, Int>>())
        val fake = Counting(dir.resolve("out"), "fake", log)
        val other = Counting(dir.resolve("out2"), "other", log)
        val r = rig(dir, project(sources(dir, 8), 8), fake, other, playing = true)
        try {
            r.previews.setViewer(Viewport(1, null, listOf(2, 3)))
            until("the needed frames") { fake.jobs.toSet() == setOf(1, 2, 3) }
            awaitQuiet("playback rendering", busy = { r.previews.active.value?.rendering() == true }, calls = { fake.jobs.size + other.jobs.size })
            assertEquals(setOf(1, 2, 3), fake.jobs.toSet(), "only the current frame and the read-ahead render while playing")
            assertTrue(other.jobs.isEmpty(), "the other engine does not start while playing")
            r.playing.value = false
            until("everything renders once playback stops") { r.ready("fake") == 8 && r.ready("other") == 8 }
        } finally { r.previews.close() }
    }

    @Test
    fun undoingAnEnginesKeyframesStopsItsRendersAndClosingStopsAll(@TempDir dir: Path) = runBlocking {
        val log = Collections.synchronizedList(ArrayList<Pair<String, Int>>())
        val fake = Counting(dir.resolve("out"), "fake", log)
        val other = Counting(dir.resolve("out2"), "other", log, delayMs = 60_000)
        val p = project(sources(dir, 4), 4)
        val r = rig(dir, p, fake, other)
        try {
            r.previews.setViewer(Viewport(1, null, emptyList()))
            until("the other engine is rendering in the background") { r.ready("fake") == 4 && other.running.get() > 0 }
            r.projects.value = p.withEngine(EngineRef("other", "1.0")).withKeyframes(KeyframeLayer()).withEngine(EngineRef("fake", "1.0"))
            until("the other engine is gone") { r.previews.queuesOf("other") == null && other.running.get() == 0 }
            assertNull(r.previews.progress.value["other"])
            // Closing stops what is still running.
            fake.delayMs = 60_000
            r.projects.value = r.projects.value.withKeyframes(layer(1 to 0.5, 4 to 1.5))
            until("the active engine is rendering again") { fake.running.get() > 0 }
            r.previews.close()
            until("nothing renders after closing") { fake.running.get() == 0 && other.running.get() == 0 }
        } finally { r.previews.close() }
    }

    @Test
    fun anEngineAtAnotherVersionOrNotInstalledRendersNothingAndSaysWhy(@TempDir dir: Path) = runBlocking {
        val log = Collections.synchronizedList(ArrayList<Pair<String, Int>>())
        val fake = Counting(dir.resolve("out"), "fake", log)
        val newer = Counting(dir.resolve("out2"), "other", log, detection = Detection.Installed("2.0", Path.of("x")))
        val r = rig(dir, project(sources(dir, 3), 3), fake, newer)
        try {
            r.previews.setViewer(Viewport(1, null, emptyList()))
            until("the version mismatch is reported") { r.previews.progress.value["other"]?.unavailable != null }
            val why = r.previews.progress.value.getValue("other")
            assertTrue("1.0" in why.unavailable!! && "2.0" in why.unavailable!!, why.unavailable)
            assertEquals(0, why.ready)
            assertTrue(newer.jobs.isEmpty(), "it was never asked to render")
            until("the active engine renders, not held back by the other one") { r.ready("fake") == 3 }
        } finally { r.previews.close() }
    }

    /**
     * The active engine works while the other one is told to wait, and finishes before anything watching it has run, so
     * no change from busy to idle is ever seen. The other engine must start all the same.
     */
    @Test
    fun theOtherEngineStartsWhenTheActiveOneFinishedUnseen(@TempDir dir: Path) = runBlocking {
        val parking = Parking()
        val gate = CompletableDeferred<Unit>()
        val fake = object : RawEngine by FakeEngine(dir.resolve("a"), "fake") {
            // The last thing asked of an engine before its watchers are started; they stay parked until the next engine is opened.
            override fun approximatePreview(): ApproximatePreview? { parking.parkFrom = Thread.currentThread(); return null }
            override suspend fun renderPreviews(jobs: List<FrameJob>, longEdge: Int): Flow<FrameResult> = flow {
                gate.await()
                emitAll(FakeEngine(dir.resolve("a"), "fake").renderPreviews(jobs, longEdge))
            }
        }
        val other = FakeEngine(dir.resolve("b"), "other")
        val previews = SequencePreviews(
            CoroutineScope(scope.coroutineContext + parking), PreviewCache(dir.resolve("cache"), 100_000_000), 64,
            { if (it.id == "fake") fake else other.also { parking.parkFrom = null } },
            MutableStateFlow(project(sources(dir, 3), 3)), flowOf(false), flowOf(false),
        )
        try {
            previews.setViewer(Viewport(1, null, emptyList()))
            until("the other engine waits") { previews.progress.value["other"]?.waiting == 3 }
            delay(300) // What follows from the other engine's own start is over.
            assertEquals(3, previews.progress.value["other"]?.waiting, "it is held back while the active one works")
            gate.complete(Unit)
            until("the active engine is done") { !previews.queuesOf("fake")!!.isBusy() }
            parking.release()
            until("the other engine renders") { previews.progress.value["other"]?.ready == 3 }
        } finally { parking.release(); previews.close() }
    }

    @Test
    fun anEngineThatCannotBeOpenedOrHasNoStoredVersionIsReported(@TempDir dir: Path) = runBlocking {
        val log = Collections.synchronizedList(ArrayList<Pair<String, Int>>())
        val fake = Counting(dir.resolve("out"), "fake", log)
        val r = rig(dir, project(sources(dir, 3), 3), fake)
        try {
            r.previews.setViewer(Viewport(1, null, emptyList()))
            until("the missing engine is reported") { r.previews.progress.value["other"]?.unavailable == "other is not set up here" }
            assertEquals("other is not set up here", r.previews.failures.value["other"])
            until("the active one renders") { r.ready("fake") == 3 }
        } finally { r.previews.close() }
        val blank = rig(dir.resolve("b").also { Files.createDirectories(it) }, project(sources(dir.resolve("b"), 3), 3, otherVersion = ""), fake)
        try {
            until("the blank version is reported") { blank.previews.progress.value["other"]?.unavailable?.contains("not recorded") == true }
        } finally { blank.previews.close() }
    }

    /** Runs every coroutine the moment it may run, inside the call that let it: a queue renders while it is being fed. */
    private object AtOnce : CoroutineDispatcher() {
        override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) = block.run()
    }

    /** With [AtOnce] the collector applies the inputs inside the constructor: it must find every field already set. */
    @Test
    fun theFirstInputsCanBeAppliedBeforeTheConstructorReturns(@TempDir dir: Path) {
        val errors = Collections.synchronizedList(ArrayList<Throwable>())
        val parent = CoroutineScope(AtOnce + SupervisorJob() + CoroutineExceptionHandler { _, e -> errors.add(e) })
        val engine = Boostable(dir.resolve("out"))
        val full = object : PreviewInputProvider {
            override fun inputFor(job: FrameJob, detail: PreviewDetail) = PreviewInput.Full
            override fun open(job: FrameJob, input: PreviewInput): PreviewSource? = null
        }
        try {
            val previews = SequencePreviews(
                parent, PreviewCache(dir.resolve("cache"), 100_000_000), 64, { engine },
                MutableStateFlow(project(sources(dir, 3), 3, otherSetUp = false)), MutableStateFlow(false), MutableStateFlow(false),
                dragProxies = { full },
            )
            assertEquals(emptyList(), errors)
            assertNotNull(previews.active.value)
        } finally { parent.cancelAndWait() }
    }

    @Test
    fun boostHoldsTheNormalQueueFromTheFirstFrameItIsGiven(@TempDir dir: Path) {
        val parent = CoroutineScope(AtOnce + SupervisorJob())
        val engine = Boostable(dir.resolve("out"))
        val previews = SequencePreviews(
            parent, PreviewCache(dir.resolve("cache"), 100_000_000), 64, { engine },
            MutableStateFlow(project(sources(dir, 6), 6, otherSetUp = false)), boost = MutableStateFlow(true), playing = MutableStateFlow(false),
        )
        try {
            previews.setViewer(Viewport(1, null, emptyList()))
            val normal = previews.queuesOf("fake")!!.normal.statuses.value
            assertEquals(listOf(1), normal.filterValues { it is PreviewStatus.Ready }.keys.toList())
        } finally { parent.cancelAndWait() }
    }

    @Test
    fun theReasonIsInFailuresWhenProgressFirstSaysAnEngineRendersNothing(@TempDir dir: Path) {
        val parent = CoroutineScope(AtOnce + SupervisorJob())
        val engine = Boostable(dir.resolve("out"))
        val src = sources(dir, 3)
        val projects = MutableStateFlow(project(src, 3, otherSetUp = false))
        val previews = SequencePreviews(
            parent, PreviewCache(dir.resolve("cache"), 100_000_000), 64,
            { if (it.id == "fake") engine else error("${it.id} is not set up here") }, projects, MutableStateFlow(false), MutableStateFlow(false),
        )
        val seen = ArrayList<String?>()
        try {
            parent.launch {
                previews.progress.collect { if (it["other"]?.unavailable != null) seen += previews.failures.value["other"] }
            }
            projects.value = project(src, 3)
            assertEquals("other is not set up here", seen.firstOrNull())
        } finally { parent.cancelAndWait() }
    }

    /** Runs one queued step at a time, in the order [pick] says: every coroutine of the previews runs on the test's thread. */
    private class Stepped : CoroutineDispatcher() {
        private val steps = ArrayList<Runnable>()
        override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) { steps.add(block) }
        fun runAll(pick: (Int) -> Int) { while (steps.isNotEmpty()) steps.removeAt(pick(steps.size)).run() }
    }

    @Test
    fun theOtherEngineRendersWhateverOrderTheActiveOnesRendersAndWatchersRunIn(@TempDir dir: Path) {
        val src = sources(dir, 3)
        val stuck = (0 until 100).filter { seed ->
            val out = dir.resolve("seed-$seed")
            val steps = Stepped()
            val random = java.util.Random(seed.toLong())
            val parent = CoroutineScope(steps + SupervisorJob())
            val log = ArrayList<Pair<String, Int>>()
            val other = Counting(out.resolve("other"), "other", log)
            val byId = listOf(Counting(out.resolve("fake"), "fake", log), other).associateBy { it.id }
            val previews = SequencePreviews(
                parent, PreviewCache(out.resolve("cache"), 100_000_000), 64, { byId.getValue(it.id) },
                MutableStateFlow(project(src, 3)), MutableStateFlow(false), MutableStateFlow(false),
            )
            previews.setViewer(Viewport(1, null, emptyList()))
            steps.runAll(random::nextInt)
            // Nothing is left to run: a frame of the other engine that is not rendered now never will be.
            val rendered = other.finished.get()
            parent.cancel()
            steps.runAll { 0 }
            rendered != 3
        }
        assertEquals(emptyList(), stuck, "step orders in which the other engine never rendered")
    }

    @Test
    fun oldPreviewFilesAreRemovedFromTheWorkingFolderOnly(@TempDir dir: Path) {
        val source = Files.createDirectory(dir.resolve("source"))
        val photo = Files.write(source.resolve("a.raw"), byteArrayOf(1))
        val work = WorkingFolder.create(dir.resolve("work"), "seq", source)
        val old = Files.write(work.previews.resolve("0123.jpg"), byteArrayOf(1, 2, 3))
        val leftover = Files.write(work.previews.resolve("0123.1.tmp"), byteArrayOf(1))
        val kept = Files.write(work.previews.resolve("notes.txt"), byteArrayOf(1))
        val cached = Files.write(Files.createDirectories(work.previews.resolve("cache")).resolve("abcd.jpg"), byteArrayOf(1, 2))
        val outside = Files.write(dir.resolve("outside.jpg"), byteArrayOf(9))
        val link = Files.createSymbolicLink(work.previews.resolve("link.jpg"), outside)
        removeOldPreviewFiles(work)
        assertFalse(Files.exists(old))
        assertFalse(Files.exists(leftover))
        assertTrue(Files.exists(kept) && Files.exists(cached) && Files.exists(outside) && Files.exists(link, java.nio.file.LinkOption.NOFOLLOW_LINKS))
        assertTrue(Files.exists(photo), "the source folder is untouched")
    }

    /** A fake engine with Boost values; each call writes into its own folder. */
    private class Boostable(private val out: Path) : RawEngine by FakeEngine(out, boostable = true) {
        private val calls = AtomicInteger()
        @Volatile var delayMs = 0L
        override suspend fun renderPreviews(jobs: List<FrameJob>, longEdge: Int): Flow<FrameResult> = flow {
            if (delayMs > 0) delay(delayMs)
            emitAll(FakeEngine(out.resolve("run-${calls.incrementAndGet()}"), boostable = true).renderPreviews(jobs, longEdge))
        }
    }

    /** Runs everything where it is asked for. `Dispatchers.Unconfined` would put nested work off until the caller is done. */
    private object Inline : CoroutineDispatcher() {
        override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) = block.run()
    }

    /** Work starts at once here, on the thread that asks for it, so a queue given frames before its hold would start them. */
    @Test
    fun withBoostOnFromTheStartNoOtherNormalFrameIsStarted(@TempDir dir: Path) = runBlocking {
        val normal = Collections.synchronizedSet(HashSet<Int>())
        val fake = Boostable(dir.resolve("out"))
        val boostValues = checkNotNull(fake.boostValues("1.0"))
        val engine = object : RawEngine by fake {
            override suspend fun renderPreviews(jobs: List<FrameJob>, longEdge: Int): Flow<FrameResult> {
                normal += jobs.filterNot { it.settings.entries.containsAll(boostValues.entries) }.map { it.index }
                return fake.renderPreviews(jobs, longEdge)
            }
        }
        val previews = SequencePreviews(
            CoroutineScope(scope.coroutineContext + Inline), PreviewCache(dir.resolve("cache"), 100_000_000), 64, { engine },
            MutableStateFlow(project(sources(dir, 12), 12, otherSetUp = false)), boost = flowOf(true), playing = flowOf(false),
        )
        try {
            previews.setViewer(Viewport(1, null, emptyList()))
            until("the current frame, boosted and normal") {
                val q = previews.active.value
                listOf(q?.boosted, q?.normal).all { it?.statuses?.value?.get(1) is io.github.brianm998.keylapse.render.preview.PreviewStatus.Ready }
            }
            assertEquals(setOf(1), normal.toSet())
        } finally { previews.close() }
    }

    @Test
    fun withBoostOnTheNormalQueueRendersEveryFrameOnlyWhileASequencePreviewWaits(@TempDir dir: Path) = runBlocking {
        run {
            val count = 12
            val p = project(sources(dir, count), count, otherSetUp = false)
            val projects = MutableStateFlow(p)
            val waiting = MutableStateFlow(false)
            val engine = Boostable(dir.resolve("out"))
            val previews = SequencePreviews(
                scope, PreviewCache(dir.resolve("cache"), 100_000_000), 64, { engine }, projects,
                boost = flowOf(true), playing = flowOf(false), sequenceWaiting = waiting,
            )
            try {
                previews.setViewer(Viewport(1, null, emptyList()))
                until("the boosted current frame") {
                    previews.active.value?.boosted?.statuses?.value?.get(1) is PreviewStatus.Ready
                }
                awaitQuiet("the boosted frame", busy = { previews.active.value?.rendering() == true }, calls = { previews.progress.value["fake"]?.ready ?: 0 })
                assertTrue((previews.progress.value["fake"]?.ready ?: 0) < count, "Boost holds the normal queue")
                waiting.value = true
                until("every normal picture") { (previews.progress.value["fake"]?.ready ?: 0) == count }
                // The readiness is for the project the queues were given, and says all are ready.
                val r = withTimeout(10_000) { previews.readiness.first { it.project == p && it.ready == count } }
                assertTrue(r.finished)
                assertEquals(emptyList(), r.failed)
                // An edit is reported for the new project, with its pictures waiting, never with the old count.
                engine.delayMs = 60_000
                val edited = p.withKeyframes(layer(1 to 0.0, count to 2.0))
                projects.value = edited
                val after = withTimeout(10_000) { previews.readiness.first { it.project == edited } }
                assertTrue(after.ready < count, "the new pictures are not there yet: $after")
            } finally { previews.close() }
        }
    }

    /** Records every job the engine is asked for, in its own folder per call. */
    private class Logging(private val out: Path) : RawEngine by FakeEngine(out) {
        val jobs: MutableList<FrameJob> = Collections.synchronizedList(ArrayList())
        private val calls = AtomicInteger()
        override suspend fun renderPreviews(jobs: List<FrameJob>, longEdge: Int): Flow<FrameResult> {
            this.jobs += jobs
            return FakeEngine(out.resolve("run-${calls.incrementAndGet()}")).renderPreviews(jobs, longEdge)
        }
        fun count() = synchronized(jobs) { jobs.size }
    }

    private fun PreviewQueue.allReady(count: Int) = statuses.value.let { s -> s.size == count && s.values.all { it is PreviewStatus.Ready } }

    @Test
    fun withTheDeflickerSwitchOffTheUncorrectedQueueTakesOverAndSwitchingBackAndForthCostsNoRender(@TempDir dir: Path) = runBlocking {
        val count = 4
        val p = project(sources(dir, count), count, otherSetUp = false)
            .withDeflicker(DeflickerLayer(mapOf(1 to 0.5, 2 to -0.5, 3 to 0.25, 4 to 0.125)), null)
        val shown = MutableStateFlow(true)
        val engine = Logging(dir.resolve("out"))
        val previews = SequencePreviews(
            scope, PreviewCache(dir.resolve("cache"), 100_000_000), 64, { engine }, MutableStateFlow(p),
            boost = flowOf(false), playing = flowOf(false), deflickerShown = shown,
        )
        try {
            previews.setViewer(Viewport(1, null, listOf(2, 3)))
            until("every corrected picture") { previews.active.value?.normal?.allReady(count) == true }
            val corrected = synchronized(engine.jobs) { engine.jobs.toList() }.associateBy { it.index }
            val progress = previews.progress.value["fake"]
            val q = checkNotNull(previews.active.value)
            assertTrue(q.uncorrected.statuses.value.isEmpty(), "nothing is made without the correction while the switch is on")

            shown.value = false
            until("every uncorrected picture") { previews.active.value?.uncorrected?.allReady(count) == true }
            // Off: exposure is base and keyframes without the offset; every other setting is the same as on.
            val plain = synchronized(engine.jobs) { engine.jobs.toList() }.takeLast(count).associateBy { it.index }
            val controls = engine.controls("1.0")
            val expected = p.withDeflicker(DeflickerLayer(), null).previewJobs(controls).associateBy { it.index }
            for (frame in 1..count) {
                assertEquals(expected.getValue(frame).settings, plain.getValue(frame).settings, "frame $frame")
                assertEquals(corrected.getValue(frame).settings - "exposure", plain.getValue(frame).settings - "exposure")
            }
            assertNotEquals(corrected.getValue(1).settings["exposure"], plain.getValue(1).settings["exposure"])
            // The corrected pictures, their progress and the waiting count are as they were.
            assertTrue(q.normal.allReady(count))
            assertEquals(progress, previews.progress.value["fake"])
            // The reading is for the uncorrected pictures.
            val reading = withTimeout(10_000) { previews.readiness.first { it.uncorrected && it.finished } }
            assertEquals(count, reading.ready)

            // On, off and on again: every picture is in the cache, so the engine is not called.
            val calls = engine.count()
            shown.value = true
            withTimeout(10_000) { previews.readiness.first { !it.uncorrected && it.finished } }
            shown.value = false
            until("the uncorrected pictures back") { previews.active.value?.uncorrected?.allReady(count) == true }
            shown.value = true
            delay(300)
            assertEquals(calls, engine.count())
            until("the uncorrected queue is empty again") { q.uncorrected.statuses.value.isEmpty() }
        } finally { previews.close() }
    }

    @Test
    fun theSwitchChangesNothingWhenTheEngineHasNoOffsets(@TempDir dir: Path) = runBlocking {
        val count = 3
        val p = project(sources(dir, count), count, otherSetUp = false)
        val engine = Logging(dir.resolve("out"))
        val previews = SequencePreviews(
            scope, PreviewCache(dir.resolve("cache"), 100_000_000), 64, { engine }, MutableStateFlow(p),
            boost = flowOf(false), playing = flowOf(false), deflickerShown = flowOf(false),
        )
        try {
            previews.setViewer(Viewport(1, null, emptyList()))
            until("every picture") { previews.active.value?.normal?.allReady(count) == true }
            assertTrue(previews.active.value!!.uncorrected.statuses.value.isEmpty())
            assertFalse(withTimeout(10_000) { previews.readiness.first { it.finished } }.uncorrected)
        } finally { previews.close() }
    }
}
