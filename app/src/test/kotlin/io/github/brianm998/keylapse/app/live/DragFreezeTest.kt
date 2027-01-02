package io.github.brianm998.keylapse.app.live

import io.github.brianm998.keylapse.app.Parking
import io.github.brianm998.keylapse.app.playback.Viewport
import io.github.brianm998.keylapse.app.thumbs.EngineQueues
import io.github.brianm998.keylapse.app.thumbs.SequencePreviews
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
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*

/** While a slider is dragged the queues keep their jobs and render nothing for other frames; release hands over once. */
class DragFreezeTest {
    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())

    /** Waits for the work to end: JUnit deletes the temporary folder next, and a render could still be writing there. */
    @AfterTest fun stop() = runBlocking { withTimeout(20_000) { scope.coroutineContext.job.cancelAndJoin() } }

    private class Call(val index: Int, val exposure: Double, val fromProxy: Boolean)

    private class Gated(private val out: Path) : RawEngine by FakeEngine(out) {
        val calls: MutableList<Call> = Collections.synchronizedList(ArrayList())
        val gates = ConcurrentHashMap<Double, CompletableDeferred<Unit>>()
        private val runs = AtomicInteger()
        fun gate(ev: Double) = gates.computeIfAbsent(ev) { CompletableDeferred() }
        override suspend fun renderPreviews(jobs: List<FrameJob>, longEdge: Int): Flow<FrameResult> = flow {
            for (j in jobs) calls += Call(j.index, (j.settings[FakeEngine.EXPOSURE_KEY] as SettingValue.Numeric).value, j.fromProxy)
            if (jobs.all { it.fromProxy }) gate((jobs.first().settings[FakeEngine.EXPOSURE_KEY] as SettingValue.Numeric).value).await()
            emitAll(FakeEngine(out.resolve("run-${runs.incrementAndGet()}")).renderPreviews(jobs, longEdge))
        }
    }

    private object Proxies : PreviewInputProvider {
        override fun inputFor(job: FrameJob, detail: PreviewDetail): PreviewInput =
            if (detail == PreviewDetail.QUARTER) PreviewInput.Proxy(4) else PreviewInput.Full
        override fun open(job: FrameJob, input: PreviewInput) =
            (input as? PreviewInput.Proxy)?.let { PreviewSource(Path.of("proxy-${job.index}.dng"), it) }
    }

    private suspend fun until(what: String, engine: Gated? = null, queues: io.github.brianm998.keylapse.app.thumbs.EngineQueues? = null, check: () -> Boolean) {
        val first = engine?.calls?.size
        try {
            withTimeout(20_000) { while (!check()) delay(5) }
        } catch (e: TimeoutCancellationException) {
            fail("timed out waiting for $what" + (engine?.let { " (engine calls ${it.calls.size}, at start of wait $first)" } ?: "") +
                (queues?.let { " [drag statuses ${it.drag?.statuses?.value}, normal statuses ${it.normal.statuses.value}]" } ?: ""))
        }
    }

    /**
     * Waits until nothing of [queues] is waiting or rendering and [engine] has made no new call for a run of
     * consecutive checks, each after yielding the other threads. It ends on the engine's own state, never on a
     * fixed time that a loaded runner can overrun.
     */
    private suspend fun settled(queues: EngineQueues, engine: Gated) {
        var last = -1
        var stable = 0
        withTimeout(20_000) {
            while (stable < 20) {
                val n = engine.calls.size
                if (n == last && !queues.isBusy()) stable++ else { stable = 0; last = n }
                yield()
                Thread.sleep(1)
            }
        }
    }

    private fun edited(p: Project, ev: Double) = p.withBase(BaseLayer(mapOf("exposure" to SettingValue.Numeric(ev))))

    @Test
    fun dragRendersTheCurrentFrameFromTheProxyAndNothingElseUntilRelease(@TempDir dir: Path) = runBlocking {
        val src = Files.createDirectory(dir.resolve("src"))
        for (i in 1..3) Files.write(src.resolve("$i.raw"), byteArrayOf(i.toByte()))
        val start = Project(src.toString(), (1..3).map { FrameRecord("$it.raw", 1, 1) }, EngineRef("fake", "1.0"), preview = PreviewSettings(64, 48))
        val projects = MutableStateFlow(start)
        val engine = Gated(dir.resolve("out"))
        val previews = SequencePreviews(
            scope, PreviewCache(dir.resolve("cache"), 100_000_000), 64, { engine }, projects,
            MutableStateFlow(false), MutableStateFlow(false), dragProxies = { Proxies },
            // The slider ladder has its own tests; here it would add renders to the Gated engine's call list.
            ladderRestMs = Long.MAX_VALUE,
        )
        try {
            previews.setViewer(Viewport(2, null, emptyList()))
            val queues = withTimeout(10_000) { previews.active.filterNotNull().first() }
            until("every frame ready") { queues.normal.statuses.value.values.count { it is PreviewStatus.Ready } == 3 }
            settled(queues, engine)
            val before = engine.calls.size
            val got = Collections.synchronizedList(ArrayList<Double>())
            val session = assertNotNull(previews.beginDrag(scope, start, 2, false) { _, s -> got += (s[FakeEngine.EXPOSURE_KEY] as SettingValue.Numeric).value })
            // Every slider step edits the project; only the dragged frame is asked for, and from the proxy.
            for (ev in listOf(0.1, 0.2, 0.3, 0.4)) {
                projects.value = edited(projects.value, ev)
                session.request(projects.value)
                if (ev == 0.1) until("the first drag render runs", engine, queues) {
                    engine.calls.drop(before).any { it.index == 2 && it.fromProxy && it.exposure == 0.1 }
                }
            }
            settled(queues, engine)
            assertEquals(before + 1, engine.calls.size, "one drag render at a time, nothing for the other frames")
            engine.gate(0.1).complete(Unit)
            until("the newest value is rendered") { engine.calls.size == before + 2 }
            engine.gate(0.4).complete(Unit)
            until("both pictures") { got == listOf(0.1, 0.4) }
            settled(queues, engine)
            val during = engine.calls.drop(before)
            assertTrue(during.all { it.index == 2 && it.fromProxy }, "only frame 2, only from the proxy")
            assertEquals(listOf(0.1, 0.4), during.map { it.exposure })
            // Release: the final settings go to the queues once, and all frames render from the original.
            session.close()
            until("all frames ready for the final settings") {
                engine.calls.drop(before + 2).filter { !it.fromProxy }.map { it.index }.toSet() == setOf(1, 2, 3)
            }
            settled(queues, engine)
            val after = engine.calls.drop(before + 2)
            assertTrue(after.all { !it.fromProxy && it.exposure == 0.4 }, "only the final value is rendered after release")
            assertEquals(3, after.size)
        } finally {
            engine.gates.values.forEach { it.complete(Unit) }
            previews.close()
        }
    }

    @Test
    fun withoutAProxyTheDragStillPausesAndHandsOverTheFinalValueOnce(@TempDir dir: Path) = runBlocking {
        val src = Files.createDirectory(dir.resolve("src"))
        Files.write(src.resolve("1.raw"), byteArrayOf(1))
        val start = Project(src.toString(), listOf(FrameRecord("1.raw", 1, 1)), EngineRef("fake", "1.0"), preview = PreviewSettings(64, 48))
        val projects = MutableStateFlow(start)
        val engine = Gated(dir.resolve("out"))
        val none = object : PreviewInputProvider {
            override fun inputFor(job: FrameJob, detail: PreviewDetail) = PreviewInput.Full
            override fun open(job: FrameJob, input: PreviewInput): PreviewSource? = null
        }
        val previews = SequencePreviews(
            scope, PreviewCache(dir.resolve("cache"), 100_000_000), 64, { engine }, projects,
            MutableStateFlow(false), MutableStateFlow(false), dragProxies = { none },
            ladderRestMs = Long.MAX_VALUE,
        )
        try {
            previews.setViewer(Viewport(1, null, emptyList()))
            val queues = withTimeout(10_000) { previews.active.filterNotNull().first() }
            until("ready") { queues.normal.statuses.value.values.all { it is PreviewStatus.Ready } && queues.normal.statuses.value.isNotEmpty() }
            settled(queues, engine)
            val before = engine.calls.size
            val session = assertNotNull(previews.beginDrag(scope, start, 1, false) { _, _ -> })
            // Many steps: no engine call for any of them, nothing keyed again.
            for (i in 1..20) {
                projects.value = edited(start, i / 100.0)
                session.request(projects.value)
            }
            settled(queues, engine)
            assertEquals(before, engine.calls.size, "no engine call during the drag")
            session.close()
            session.close()
            until("the final value is rendered") { engine.calls.size > before }
            settled(queues, engine)
            val after = engine.calls.drop(before)
            assertEquals(1, after.size, "one call after release")
            assertEquals(0.2, after.single().exposure)
            assertTrue(!after.single().fromProxy)
            // Normal previews continue after release.
            projects.value = edited(start, 0.5)
            until("the edit is rendered") { engine.calls.any { it.exposure == 0.5 && !it.fromProxy } }
        } finally { previews.close() }
    }

    /** The pause of a drag reaches the previews after the first edit, and its end before they have seen the pause at all. */
    @Test
    fun anEditSeenBeforeThePauseOfItsDragRendersNothingUntilRelease(@TempDir dir: Path) = runBlocking {
        val src = Files.createDirectory(dir.resolve("src"))
        for (i in 1..3) Files.write(src.resolve("$i.raw"), byteArrayOf(i.toByte()))
        val start = Project(src.toString(), (1..3).map { FrameRecord("$it.raw", 1, 1) }, EngineRef("fake", "1.0"), preview = PreviewSettings(64, 48))
        val projects = MutableStateFlow(start)
        val engine = Gated(dir.resolve("out"))
        val parking = Parking()
        val previews = SequencePreviews(
            CoroutineScope(scope.coroutineContext + parking), PreviewCache(dir.resolve("cache"), 100_000_000), 64, { engine }, projects,
            MutableStateFlow(false), MutableStateFlow(false), dragProxies = { Proxies }, ladderRestMs = Long.MAX_VALUE,
        )
        try {
            previews.setViewer(Viewport(2, null, emptyList()))
            val queues = withTimeout(10_000) { previews.active.filterNotNull().first() }
            until("every frame ready") { queues.normal.statuses.value.values.count { it is PreviewStatus.Ready } == 3 }
            settled(queues, engine)
            val before = engine.calls.size
            parking.parkFrom = Thread.currentThread()
            val session = assertNotNull(previews.beginDrag(scope, start, 2, false) { _, _ -> })
            parking.parkFrom = null
            projects.value = edited(start, 0.4)
            delay(300)
            settled(queues, engine)
            assertEquals(before, engine.calls.size, "the edit of an open drag renders nothing by itself")
            session.close()
            parking.release()
            until("all frames are rendered with the final value") {
                engine.calls.drop(before).filter { it.exposure == 0.4 }.map { it.index }.toSet() == setOf(1, 2, 3)
            }
        } finally {
            parking.release()
            previews.close()
        }
    }
}
