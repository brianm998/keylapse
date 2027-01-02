package io.github.brianm998.keylapse.app.live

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

/** Real renders of the dragged frame, from a gated fake engine: one at a time, the newest value last, nothing else renders. */
class DragRendersTest {
    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())

    /** Waits for the work to end: JUnit deletes the temporary folder next, and a render could still be writing there. */
    @AfterTest fun stop() = runBlocking { withTimeout(20_000) { scope.coroutineContext.job.cancelAndJoin() } }

    private fun n(v: Double) = SettingValue.Numeric(v)

    /** Every frame has an 4x proxy; opening it gives a path (the fake engine does not read it). */
    private class Proxies(val dir: Path, val has: (FrameJob) -> Boolean = { true }, val opens: Boolean = true) : PreviewInputProvider {
        override fun inputFor(job: FrameJob, detail: PreviewDetail): PreviewInput =
            if (detail != PreviewDetail.FULL && has(job)) PreviewInput.Proxy(4) else PreviewInput.Full
        override fun open(job: FrameJob, input: PreviewInput): PreviewSource? =
            if (input is PreviewInput.Proxy && opens) PreviewSource(dir.resolve("proxy-${job.index}.dng"), input) else null
    }

    /** Records every call; calls from a proxy wait at a gate per exposure value until opened. */
    private class Gated(private val out: Path) : RawEngine by FakeEngine(out) {
        class Call(val index: Int, val exposure: Double, val fromProxy: Boolean)
        val calls: MutableList<Call> = Collections.synchronizedList(ArrayList())
        val running = AtomicInteger()
        val maxRunning = AtomicInteger()
        val gates = ConcurrentHashMap<Double, CompletableDeferred<Unit>>()
        @Volatile var gating = true
        private val runs = AtomicInteger()

        fun gate(exposure: Double) = gates.computeIfAbsent(exposure) { CompletableDeferred() }

        override suspend fun renderPreviews(jobs: List<FrameJob>, longEdge: Int): Flow<FrameResult> = flow {
            val proxy = jobs.all { it.fromProxy }
            for (j in jobs) calls += Call(j.index, (j.settings[FakeEngine.EXPOSURE_KEY] as SettingValue.Numeric).value, j.fromProxy)
            if (proxy) maxRunning.accumulateAndGet(running.incrementAndGet()) { a, b -> maxOf(a, b) }
            try {
                if (proxy && gating) gate((jobs.first().settings[FakeEngine.EXPOSURE_KEY] as SettingValue.Numeric).value).await()
                emitAll(FakeEngine(out.resolve("run-${runs.incrementAndGet()}")).renderPreviews(jobs, longEdge))
            } finally {
                if (proxy) running.decrementAndGet()
            }
        }
    }

    private suspend fun until(what: String, check: () -> Boolean) {
        try {
            withTimeout(20_000) { while (!check()) delay(5) }
        } catch (e: TimeoutCancellationException) {
            fail("timed out waiting for $what")
        }
    }

    private fun job(src: Path, index: Int, ev: Double) = FrameJob(src, index, mapOf(FakeEngine.EXPOSURE_KEY to n(ev)))

    private class Rig(val renders: DragRenders, val queue: PreviewQueue, val engine: Gated, val got: MutableList<Double>)

    private fun rig(dir: Path, proxies: Proxies = Proxies(dir), decodeOk: Boolean = true): Rig {
        val src = dir.resolve("src.raw").also { Files.write(it, byteArrayOf(1)) }
        val engine = Gated(dir.resolve("out"))
        val cache = PreviewCache(dir.resolve("cache"), 100_000_000)
        val queue = PreviewQueue(scope, engine, "1.0", cache, 32, 1, inputs = proxies, detail = PreviewDetail.QUARTER, fallbackToOriginal = false)
        val got = Collections.synchronizedList(ArrayList<Double>())
        val renders = DragRenders(scope, queue, 1, { proxies.inputFor(it, PreviewDetail.QUARTER) is PreviewInput.Proxy },
            decode = { Argb(1, 1, intArrayOf(0)) }) { _, settings -> got += (settings[FakeEngine.EXPOSURE_KEY] as SettingValue.Numeric).value }
        return Rig(renders, queue, engine, got).also { jobSource = src }
    }

    private lateinit var jobSource: Path

    @Test
    fun oneRenderRunsAtATimeAndOnlyTheNewestValueWaits(@TempDir dir: Path) = runBlocking {
        val r = rig(dir)
        r.renders.request(job(jobSource, 1, 1.0))
        until("the first render is running") { r.engine.calls.size == 1 }
        // A fast drag: values arrive while the first render is still running; none of them cancels it.
        for (v in listOf(2.0, 3.0, 4.0, 5.0)) r.renders.request(job(jobSource, 1, v))
        delay(100)
        assertEquals(1, r.engine.calls.size, "no second render starts while one runs")
        r.engine.gate(1.0).complete(Unit)
        until("the first picture") { r.got == listOf(1.0) }
        // The running render was shown, then the newest value, and the ones in between were skipped.
        until("the newest render is running") { r.engine.calls.size == 2 }
        assertEquals(5.0, r.engine.calls.last().exposure)
        r.engine.gate(5.0).complete(Unit)
        until("the last picture") { r.got == listOf(1.0, 5.0) }
        assertEquals(1, r.engine.maxRunning.get())
        assertTrue(r.engine.calls.all { it.fromProxy }, "every drag render is from the proxy")
        r.renders.close()
    }

    @Test
    fun theLastValueIsRenderedEvenWhenItArrivesWhileARenderRuns(@TempDir dir: Path) = runBlocking {
        val r = rig(dir)
        r.engine.gating = false
        r.renders.request(job(jobSource, 1, 1.0))
        until("first") { r.got == listOf(1.0) }
        r.engine.gating = true
        r.renders.request(job(jobSource, 1, 2.0))
        until("running") { r.engine.calls.size == 2 }
        r.renders.request(job(jobSource, 1, 3.0))
        r.engine.gate(2.0).complete(Unit)
        until("second") { r.got == listOf(1.0, 2.0) }
        r.engine.gate(3.0).complete(Unit)
        until("last") { r.got == listOf(1.0, 2.0, 3.0) }
        r.renders.close()
    }

    @Test
    fun aFrameWithoutAProxyForTheseSettingsRendersNothing(@TempDir dir: Path) = runBlocking {
        val r = rig(dir, Proxies(dir, has = { false }))
        r.renders.request(job(jobSource, 1, 1.0))
        delay(200)
        assertTrue(r.engine.calls.isEmpty())
        assertTrue(r.got.isEmpty())
        r.renders.close()
    }

    @Test
    fun aPictureThatDidNotComeFromTheProxyIsNotShown(@TempDir dir: Path) = runBlocking {
        // The proxy file has gone: the queue would use the original, which is not a 4x picture.
        val r = rig(dir, Proxies(dir, opens = false))
        r.engine.gating = false
        r.renders.request(job(jobSource, 1, 1.0))
        until("rendered") { r.engine.calls.isNotEmpty() }
        delay(200)
        assertTrue(r.got.isEmpty())
        r.renders.close()
    }

    @Test
    fun closingCancelsTheRunningRenderAndLaterRequestsDoNothing(@TempDir dir: Path) = runBlocking {
        val r = rig(dir)
        r.renders.request(job(jobSource, 1, 1.0))
        until("running") { r.engine.calls.size == 1 }
        r.renders.close()
        until("cancelled") { r.engine.running.get() == 0 }
        r.renders.request(job(jobSource, 1, 2.0))
        r.engine.gate(1.0).complete(Unit)
        delay(100)
        assertEquals(1, r.engine.calls.size)
        assertTrue(r.got.isEmpty())
    }
}
