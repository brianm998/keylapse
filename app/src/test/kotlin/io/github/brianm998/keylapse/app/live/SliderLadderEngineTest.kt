package io.github.brianm998.keylapse.app.live

import io.github.brianm998.keylapse.app.awaitQuiet
import io.github.brianm998.keylapse.app.cancelAndWait
import io.github.brianm998.keylapse.app.rendering
import io.github.brianm998.keylapse.app.playback.Viewport
import io.github.brianm998.keylapse.app.state.AppState
import io.github.brianm998.keylapse.app.state.EditCommand
import io.github.brianm998.keylapse.app.thumbs.SequencePreviews
import io.github.brianm998.keylapse.app.ui.frame.Viewer
import io.github.brianm998.keylapse.core.*
import io.github.brianm998.keylapse.engine.*
import io.github.brianm998.keylapse.project.*
import io.github.brianm998.keylapse.render.preview.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*

/** Slider ladders of the current frame (decision 4637): prepared in the background, blended during a drag, never stale. */
class SliderLadderEngineTest {
    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())

    @AfterTest fun stop() = scope.cancelAndWait()

    /** Counts every engine call; a call of several proxy renders (a ladder) can be held back. */
    private class Counting(private val out: Path) : RawEngine by FakeEngine(out, boostable = true) {
        val calls: MutableList<List<FrameJob>> = CopyOnWriteArrayList()
        @Volatile var gateLadder: CompletableDeferred<Unit>? = null
        val cancelled = AtomicInteger()
        private val runs = AtomicInteger()
        override suspend fun renderPreviews(jobs: List<FrameJob>, longEdge: Int): Flow<FrameResult> = flow {
            calls += jobs
            val gate = gateLadder
            if (gate != null && jobs.size > 1 && jobs.all { it.fromProxy }) {
                try { gate.await() } catch (e: CancellationException) { cancelled.incrementAndGet(); throw e }
            }
            emitAll(FakeEngine(out.resolve("run-${runs.incrementAndGet()}"), boostable = true).renderPreviews(jobs, longEdge))
        }
        fun ladders() = synchronized(calls) { calls.filter { it.size > 1 && it.all { j -> j.fromProxy } } }
        fun proxyRenders() = synchronized(calls) { calls.filter { c -> c.all { it.fromProxy } } }
    }

    private class Proxies(private val usable: Boolean = true) : PreviewInputProvider {
        override fun inputFor(job: FrameJob, detail: PreviewDetail): PreviewInput =
            if (usable && detail == PreviewDetail.QUARTER) PreviewInput.Proxy(4) else PreviewInput.Full
        override fun open(job: FrameJob, input: PreviewInput) =
            (input as? PreviewInput.Proxy)?.let { PreviewSource(Path.of("proxy-${job.index}.dng"), it) }
    }

    private class Rig(val dir: Path, val app: AppState, val engine: Counting, val previews: SequencePreviews, val boost: MutableStateFlow<Boolean>) {
        val project get() = app.sequence.value!!.project
        val controls = FakeEngine(dir, boostable = true).controls("1.0")
        val exposure = controls.single { it.key == FakeEngine.EXPOSURE_KEY }
        val tint = controls.single { it.key == FakeEngine.TINT_KEY }
        fun edit(spec: ControlSpec, v: Double) {
            app.execute(EditCommand.ChangeBaseValue(ControlKey(spec.cliName, spec.interpolation, SettingValue.Numeric(spec.default)), SettingValue.Numeric(v)))
        }
        fun ladder(frame: Int, spec: ControlSpec = exposure, boosted: Boolean = false) = previews.ladderFiles(project, frame, boosted, spec)
    }

    private suspend fun until(what: String, check: () -> Boolean) {
        try {
            withTimeout(60_000) { while (!check()) delay(5) }
        } catch (e: TimeoutCancellationException) {
            fail("timed out waiting for $what")
        }
    }

    private suspend fun rig(dir: Path, proxies: PreviewInputProvider = Proxies(), rest: Long = 50, frame: Int = 2): Rig {
        val src = Files.createDirectory(dir.resolve("src"))
        for (i in 1..3) Files.write(src.resolve("$i.raw"), byteArrayOf(i.toByte()))
        val start = Project(src.toString(), (1..3).map { FrameRecord("$it.raw", 1, 1) }, EngineRef("fake", "1.0"), preview = PreviewSettings(64, 48))
        val app = AppState(scope)
        app.open(dir.resolve("t.keylapse"), start)
        app.setCurrentFrame(frame)
        val engine = Counting(dir.resolve("out"))
        val boost = MutableStateFlow(false)
        val previews = SequencePreviews(
            scope, PreviewCache(dir.resolve("cache"), 100_000_000), 64, { engine },
            app.sequence.filterNotNull().map { it.project }, boost, MutableStateFlow(false),
            dragProxies = { proxies }, ladderRestMs = rest,
        )
        previews.setViewer(Viewport(frame, null, emptyList()))
        val queues = withTimeout(10_000) { previews.active.filterNotNull().first() }
        until("every frame ready") { queues.normal.statuses.value.let { s -> s.size == 3 && s.values.all { it is PreviewStatus.Ready } } }
        return Rig(dir, app, engine, previews, boost)
    }

    private suspend fun Rig.quiet() =
        awaitQuiet("the ladder work", busy = { previews.active.value?.rendering() == true }, calls = { engine.calls.size })

    private suspend fun Rig.viewer(frame: Int = 2): Viewer {
        val queues = previews.active.filterNotNull().first()
        val v = Viewer(app, 3, scope)
        v.previews = previews
        v.beginEngine("fake")
        v.wanted = "fake"
        v.controls = queues.controls
        v.approximation = queues.approximation
        v.statuses = queues.normal.statuses.value
        return v
    }

    @Test
    fun aDragInsideAReadyLadderMakesNoEngineCallAndShowsANewPictureEveryStep(@TempDir dir: Path) = runBlocking {
        val r = rig(dir)
        try {
            until("the ladder is ready") { r.ladder(2) != null }
            val files = r.ladder(2)!!
            assertEquals(SliderLadder.RUNGS, files.files.size)
            assertEquals(1, r.engine.ladders().size, "all rungs of the three controls in one call")
            val v = r.viewer()
            val calls = r.engine.calls.size
            v.beginDrag(r.exposure)
            val live = v.live!!
            until("the ladder is decoded") { live.frame.value.mark == LiveMark.APPROXIMATE }
            val seen = ArrayList<Argb>()
            for (i in 1..20) {
                r.edit(r.exposure, 0.05 * i)
                v.dragTo(r.project)
                val f = live.frame.value
                assertEquals(LiveMark.APPROXIMATE, f.mark)
                seen += f.picture!!
            }
            r.quiet()
            assertEquals(calls, r.engine.calls.size, "no engine call inside the ladder")
            assertEquals(20, seen.map { System.identityHashCode(it) }.toSet().size, "a new picture for every step")
            assertTrue(seen.zipWithNext().all { (a, b) -> !a.pixels.contentEquals(b.pixels) }, "and every step looks different")
            // Leaving the ladder falls back to a render of the proxy.
            r.edit(r.exposure, 4.5)
            v.dragTo(r.project)
            until("a drag render for the value outside the ladder") { r.engine.proxyRenders().any { it.size == 1 } }
            v.endDrag()
        } finally { r.previews.close() }
    }

    @Test
    fun aLadderIsNeverUsedForAnotherFrameBoostStateOrOtherValues(@TempDir dir: Path) = runBlocking {
        val r = rig(dir)
        // Ladder calls are held while an absence is checked, so a rebuilt ladder cannot turn up in between.
        var hold: CompletableDeferred<Unit>? = null
        fun open() { hold?.complete(Unit); r.engine.gateLadder = null; hold = null }
        fun close() { val h = CompletableDeferred<Unit>(); hold = h; r.engine.gateLadder = h }
        try {
            until("the ladder is ready") { r.ladder(2) != null }
            assertNull(r.ladder(1), "another frame")
            assertNull(r.ladder(2, boosted = true), "another Boost state")
            // Boost is on in the viewer but the ladders were made without it: the drag does not use them.
            val v = r.viewer()
            v.boostActive = true
            v.hasBoost = true
            v.beginDrag(r.exposure)
            assertNull(v.live!!.ladder, "no rungs of the unboosted ladder are used")
            v.endDrag()
            v.boostActive = false
            // Another control changed: the old rungs no longer belong to the frame.
            close()
            r.edit(r.tint, 20.0)
            assertNull(r.ladder(2), "other values")
            val calls = r.engine.ladders().size
            val w = r.viewer()
            w.beginDrag(r.exposure)
            r.edit(r.exposure, 0.3)
            w.dragTo(r.project)
            until("a drag render, not a ladder picture") { r.engine.proxyRenders().any { it.size == 1 } }
            w.endDrag()
            // The ladders are prepared again once the edit rests.
            open()
            until("new ladders") { r.engine.ladders().size > calls && r.ladder(2) != null }
            // A frame change: the new frame gets its own ladder and the old rungs go.
            close()
            r.app.setCurrentFrame(3)
            r.previews.setViewer(Viewport(3, null, emptyList()))
            assertNull(r.ladder(3))
            open()
            until("the ladder of frame 3") { r.ladder(3) != null }
            assertNull(r.ladder(2), "the frame's old rungs are dropped")
            // Boost on: the rungs are rendered with the boost values.
            r.boost.value = true
            until("boosted ladders") { r.ladder(3, boosted = true) != null }
            assertNull(r.ladder(3), "unboosted rungs are not offered once the boosted ones are made")
        } finally { open(); r.previews.close() }
    }

    @Test
    fun withoutAProxyNoLadderIsQueuedAndTheDragBehavesAsBefore(@TempDir dir: Path) = runBlocking {
        val r = rig(dir, Proxies(usable = false))
        try {
            r.quiet()
            assertNull(r.ladder(2))
            assertTrue(r.engine.proxyRenders().isEmpty(), "nothing from a proxy and nothing from the original for a ladder")
            val v = r.viewer()
            val calls = r.engine.calls.size
            v.beginDrag(r.exposure)
            r.edit(r.exposure, 0.3)
            v.dragTo(r.project)
            v.endDrag()
            r.quiet()
            assertTrue(r.engine.proxyRenders().isEmpty())
            assertTrue(r.engine.calls.size >= calls)
        } finally { r.previews.close() }
    }

    @Test
    fun aRunningLadderStopsForAnEditAndTheCurrentFramesPictureComesFirst(@TempDir dir: Path) = runBlocking {
        val r = rig(dir, rest = 300)
        val gate = CompletableDeferred<Unit>()
        r.engine.gateLadder = gate
        try {
            until("the held ladder starts") { r.engine.ladders().isNotEmpty() }
            val ladders = r.engine.ladders().size
            // An edit: the frame's real picture is rendered, and the held ladder is cancelled at once.
            r.edit(r.exposure, 1.0)
            until("the ladder call is cancelled") { r.engine.cancelled.get() == 1 }
            until("the edited frame is rendered") {
                synchronized(r.engine.calls) { r.engine.calls.any { c -> c.any { !it.fromProxy && (it.settings[FakeEngine.EXPOSURE_KEY] as? SettingValue.Numeric)?.value == 1.0 } } }
            }
            assertEquals(ladders, r.engine.ladders().size, "no ladder call follows before the frame has rested")
            // After the rest the ladders of the new settings are made.
            gate.complete(Unit)
            r.engine.gateLadder = null
            until("the new ladders") { r.engine.ladders().size > ladders && r.ladder(2) != null }
        } finally { gate.complete(Unit); r.previews.close() }
    }
}
