package io.github.brianm998.keylapse.render.preview

import io.github.brianm998.keylapse.core.SettingValue
import io.github.brianm998.keylapse.engine.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import java.nio.file.Files
import java.nio.file.attribute.FileTime
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class PreviewQueueTest {
    private val root = Files.createTempDirectory("preview queue ")
    private val photos = Files.createDirectory(root.resolve("photos"))
    private val fake = FakeEngine(root.resolve("engine out"))
    private val calls = mutableListOf<List<Int>>()
    private var gate: CompletableDeferred<Unit>? = null
    private var now = 1_000L
    private val cache get() = PreviewCache(root.resolve("cache"), 10_000_000) { now }

    private val engine = object : RawEngine by fake {
        override suspend fun renderPreviews(jobs: List<FrameJob>, longEdge: Int): Flow<FrameResult> {
            calls.add(jobs.map { it.index })
            gate?.await()
            return fake.renderPreviews(jobs, longEdge)
        }
    }

    private val scopes = mutableListOf<CoroutineScope>()

    // Not backgroundScope: advanceUntilIdle does not run background work.
    private fun scopeFor(s: TestCoroutineScheduler) = CoroutineScope(StandardTestDispatcher(s) + SupervisorJob()).also { scopes.add(it) }

    @AfterTest fun cleanup() {
        scopes.forEach { it.cancel() }
        root.toFile().deleteRecursively()
    }

    private fun jobs(n: Int, ev: Map<Int, Double> = emptyMap()) = (0 until n).map { i ->
        val src = photos.resolve("IMG_%03d.raw".format(i))
        if (!Files.exists(src)) Files.writeString(src, "raw $i")
        FrameJob(src, i, mapOf(FakeEngine.EXPOSURE_KEY to SettingValue.Numeric(ev[i] ?: 0.0)))
    }

    private fun TestScope.queue(cache: PreviewCache = this@PreviewQueueTest.cache, parallel: Int = 1, policy: BatchPolicy = BatchPolicy(2, 12)) =
        PreviewQueue(scopeFor(testScheduler), engine, "1.0", cache, 32, parallel, policy)

    private fun PreviewQueue.ready() = statuses.value.values.all { it is PreviewStatus.Ready }

    /** Proxies for the frames in [have] at the factor given; every other frame has none. */
    private inner class Proxies(val factors: Map<Int, Int>) : PreviewInputProvider {
        val opened = mutableListOf<Int>()
        val open = mutableSetOf<Int>()
        override fun inputFor(job: FrameJob, detail: PreviewDetail): PreviewInput =
            factors[job.index]?.takeIf { detail != PreviewDetail.FULL }?.let { PreviewInput.Proxy(it) } ?: PreviewInput.Full
        override fun open(job: FrameJob, input: PreviewInput): PreviewSource? {
            if (input !is PreviewInput.Proxy) return null
            opened.add(job.index)
            open.add(job.index)
            return PreviewSource(root.resolve("proxy-${job.index}.dng"), input) { open.remove(job.index) }
        }
    }

    private val seen = mutableListOf<List<FrameJob>>()
    private var failProxies = false
    private val proxyEngine = object : RawEngine by fake {
        override suspend fun renderPreviews(jobs: List<FrameJob>, longEdge: Int): Flow<FrameResult> {
            seen.add(jobs)
            if (failProxies && jobs.any { it.fromProxy }) return flowOf(*jobs.map { FrameResult.Failed(it.index, "bad proxy", true) }.toTypedArray())
            return fake.renderPreviews(jobs, longEdge)
        }
    }

    private fun TestScope.proxyQueue(p: Proxies?, detail: PreviewDetail = PreviewDetail.EIGHTH, parallel: Int = 1) =
        PreviewQueue(scopeFor(testScheduler), proxyEngine, "1.0", cache, 32, parallel, BatchPolicy(4, 4), p, detail)

    @Test fun `a proxy is used when there is one and the original when there is none, never mixed in a call`() = runTest {
        val p = Proxies(mapOf(0 to 8, 1 to 8, 3 to 8, 4 to 4))
        val q = proxyQueue(p)
        q.setFrames(jobs(5))
        advanceUntilIdle()
        assertTrue(q.ready())
        for (call in seen) assertEquals(1, call.map { it.fromProxy }.toSet().size, "a call mixes proxies and originals")
        val byIndex = seen.flatten().associateBy { it.index }
        assertEquals(setOf(0, 1, 3, 4), byIndex.filterValues { it.fromProxy }.keys)
        assertEquals(root.resolve("proxy-0.dng"), byIndex.getValue(0).source)
        assertEquals(photos.resolve("IMG_002.raw"), byIndex.getValue(2).source)
        // 8x and 4x proxies are different inputs: never together.
        assertTrue(seen.none { c -> c.any { it.index == 4 } && c.any { it.index != 4 } })
        assertTrue(p.open.isEmpty(), "proxies are released when the render ends")
    }

    @Test fun `a proxy picture never answers a full request`() = runTest {
        val q = proxyQueue(Proxies(mapOf(0 to 8)))
        q.setFrames(jobs(1))
        advanceUntilIdle()
        assertTrue(seen.single().single().fromProxy)
        q.setDetail(PreviewDetail.FULL)
        advanceUntilIdle()
        assertEquals(2, seen.size)
        assertFalse(seen.last().single().fromProxy)
    }

    @Test fun `a failed proxy render is repeated once from the original and the proxy is not used again`() = runTest {
        failProxies = true
        val p = Proxies(mapOf(0 to 8, 1 to 8))
        val q = proxyQueue(p)
        q.setFrames(jobs(2))
        advanceUntilIdle()
        assertTrue(q.ready())
        assertEquals(listOf(true, true, false, false), seen.flatten().map { it.fromProxy })
        val opened = p.opened.size
        q.setFrames(jobs(2, mapOf(0 to 1.0)))
        advanceUntilIdle()
        assertTrue(q.ready())
        assertFalse(seen.last().single().fromProxy)
        assertEquals(opened, p.opened.size)
    }

    @Test fun `without a provider the queue renders from the originals`() = runTest {
        val q = proxyQueue(null)
        q.setFrames(jobs(3))
        advanceUntilIdle()
        assertTrue(q.ready())
        assertTrue(seen.flatten().none { it.fromProxy })
    }

    @Test fun `unchanged keys are never rendered again, even after a restart`() = runTest {
        val c = cache
        val q = queue(c)
        q.setFrames(jobs(5))
        advanceUntilIdle()
        assertTrue(q.ready())
        assertEquals(5, calls.sumOf { it.size })

        q.setFrames(jobs(5))
        advanceUntilIdle()
        assertEquals(5, calls.sumOf { it.size })

        q.setFrames(jobs(5, mapOf(2 to 1.0)))
        advanceUntilIdle()
        assertEquals(listOf(2), calls.last())
        assertEquals(2, fake.attemptsFor(2))
        assertEquals(1, fake.attemptsFor(3))

        // New queue, new cache object over the same folder: nothing renders.
        val q2 = queue(cache)
        q2.setFrames(jobs(5, mapOf(2 to 1.0)))
        advanceUntilIdle()
        assertTrue(q2.ready())
        assertEquals(6, calls.sumOf { it.size })

        // A changed source (modified time) is a new key.
        Files.setLastModifiedTime(photos.resolve("IMG_001.raw"), FileTime.fromMillis(42_000))
        q2.setFrames(jobs(5, mapOf(2 to 1.0)))
        advanceUntilIdle()
        assertEquals(listOf(1), calls.last())
    }

    @Test fun `current frame first, then visible, then the rest, and a new viewport reorders waiting work`() = runTest {
        val g = CompletableDeferred<Unit>().also { gate = it }
        val q = queue(policy = BatchPolicy(1, 3))
        q.setViewport(5, setOf(4, 5, 6))
        q.setFrames(jobs(10))
        runCurrent()
        assertEquals(listOf(listOf(5)), calls)
        // The user scrolls to the end while the first frame is rendering.
        q.setViewport(9, setOf(8, 9))
        g.complete(Unit)
        advanceUntilIdle()
        assertEquals(listOf(5), calls[0])
        assertEquals(listOf(9), calls[1])
        assertEquals(listOf(8), calls[2])
        // Rest follows, nearest to the current frame first, in background batches.
        assertEquals(listOf(4, 6, 7), calls[3])
        assertEquals(listOf(1, 2, 3), calls[4])
        assertEquals(listOf(0), calls[5])
        assertTrue(q.ready())
    }

    @Test fun `frames needed soon come after the current frame and before visible ones`() = runTest {
        val g = CompletableDeferred<Unit>().also { gate = it }
        val q = queue(policy = BatchPolicy(1, 3))
        q.setViewport(5, setOf(1, 2), setOf(6, 7))
        q.setFrames(jobs(10))
        runCurrent()
        g.complete(Unit)
        advanceUntilIdle()
        assertEquals(listOf(listOf(5), listOf(6), listOf(7), listOf(2), listOf(1)), calls.take(5))
    }

    @Test fun `reach limits what starts and NONE cancels running work until it is lifted`() = runTest {
        val g = CompletableDeferred<Unit>().also { gate = it }
        val q = queue(policy = BatchPolicy(1, 3))
        q.setViewport(0, setOf(1))
        q.setFrames(jobs(6))
        runCurrent()
        assertEquals(listOf(listOf(0)), calls)
        q.setReach(Reach.NONE)
        runCurrent()
        assertEquals(PreviewStatus.Waiting, q.statuses.value[0], "the running batch was cancelled and its frame waits")
        g.complete(Unit)
        advanceUntilIdle()
        assertEquals(1, calls.size, "nothing starts while NONE")
        q.setReach(Reach.NEEDED)
        advanceUntilIdle()
        assertEquals(setOf(0, 1), q.statuses.value.filterValues { it is PreviewStatus.Ready }.keys, "only the needed frames render")
        q.setReach(Reach.ALL)
        advanceUntilIdle()
        assertTrue(q.ready())
    }

    @Test fun `batches are small for visible frames and larger in the background`() = runTest {
        val q = queue(policy = BatchPolicy(2, 12))
        q.setViewport(0, setOf(0, 1, 2))
        q.setFrames(jobs(30))
        advanceUntilIdle()
        assertEquals(listOf(2, 1, 12, 12, 3), calls.map { it.size })
        assertTrue(calls.all { it.size <= 12 })
    }

    @Test fun `a batch whose frames all changed is cancelled and the old result is never shown`() = runTest {
        gate = CompletableDeferred()
        val q = queue()
        val history = mutableListOf<PreviewStatus?>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { q.status(0).toList(history) }
        q.setFrames(jobs(1))
        runCurrent()
        assertEquals(PreviewStatus.Rendering, q.statuses.value[0])
        q.setFrames(jobs(1, mapOf(0 to 2.0)))
        gate!!.complete(Unit)
        advanceUntilIdle()
        assertEquals(listOf(listOf(0), listOf(0)), calls)
        val newKey = PreviewKey.of(jobs(1, mapOf(0 to 2.0))[0], "fake", "1.0", 32)
        val last = history.last() as PreviewStatus.Ready
        assertEquals(cache.lookup(newKey), last.file)
        assertEquals(1, history.filterIsInstance<PreviewStatus.Ready>().distinct().size)
    }

    @Test fun `a late result for an old key is cached but does not replace the newer one`() = runTest {
        gate = CompletableDeferred()
        val q = queue()
        q.setFrames(jobs(2))
        runCurrent()
        assertEquals(listOf(listOf(0, 1)), calls)
        q.setFrames(jobs(2, mapOf(0 to 2.0)))
        gate!!.complete(Unit)
        advanceUntilIdle()
        assertEquals(listOf(0, 1), calls[0])
        assertEquals(listOf(0), calls[1])
        val c = cache
        val oldKey = PreviewKey.of(jobs(2)[0], "fake", "1.0", 32)
        val newKey = PreviewKey.of(jobs(2, mapOf(0 to 2.0))[0], "fake", "1.0", 32)
        assertEquals(c.lookup(newKey), (q.statuses.value[0] as PreviewStatus.Ready).file)
        assertNotNull(c.lookup(oldKey))
        assertNotEquals(c.lookup(oldKey), c.lookup(newKey))
    }

    @Test fun `status goes waiting, rendering, ready, and failures carry the reason`() = runTest {
        fake.inject(1, FakeEngine.Fault.FAIL_ALWAYS)
        val q = queue(parallel = 2, policy = BatchPolicy(1, 1))
        val h0 = mutableListOf<PreviewStatus?>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { q.status(0).toList(h0) }
        assertNull(q.statuses.value[0])
        q.setFrames(jobs(2))
        advanceUntilIdle()
        assertEquals(listOf(null, PreviewStatus.Waiting, PreviewStatus.Rendering), h0.take(3))
        assertIs<PreviewStatus.Ready>(h0.last())
        assertEquals(PreviewStatus.Failed("injected permanent failure"), q.statuses.value[1])

        fake.clearFaults()
        q.retryFailed()
        advanceUntilIdle()
        assertTrue(q.ready())
    }

    @Test fun `at most maxParallel engine calls run at once`() = runTest {
        gate = CompletableDeferred()
        val q = queue(parallel = 2, policy = BatchPolicy(1, 1))
        q.setFrames(jobs(6))
        runCurrent()
        assertEquals(2, calls.size)
        assertEquals(2, q.statuses.value.values.count { it == PreviewStatus.Rendering })
        gate!!.complete(Unit)
        advanceUntilIdle()
        assertTrue(q.ready())
    }

    @Test fun `a frame that leaves and comes back while its first render is still stopping renders once more, not repeatedly`() = runTest {
        // Like a real engine process, each call needs time to stop after it is cancelled.
        val slowToStop = object : RawEngine by fake {
            override suspend fun renderPreviews(jobs: List<FrameJob>, longEdge: Int): Flow<FrameResult> {
                calls.add(jobs.map { it.index })
                try { delay(1_000) } finally { withContext(NonCancellable) { delay(100) } }
                return fake.renderPreviews(jobs, longEdge)
            }
        }
        val scope = scopeFor(testScheduler)
        val q = PreviewQueue(scope, slowToStop, "1.0", cache, 32, 2, BatchPolicy(1, 1))
        q.setFrames(jobs(1))
        advanceTimeBy(500)
        q.setFrames(emptyList())
        q.setFrames(jobs(1))
        advanceTimeBy(60_000)
        val ready = q.ready()
        scope.cancel() // Or a queue that restarts forever would hang the test instead of failing it.
        assertEquals(2, calls.size)
        assertTrue(ready)
    }

    @Test fun `visible ready frames are kept in the cache while the limit forces removal`() = runTest {
        val probe = queue()
        probe.setFrames(jobs(1))
        advanceUntilIdle()
        val one = cache.sizeBytes
        assertTrue(one > 0)
        calls.clear()
        val c = PreviewCache(root.resolve("cache2"), one * 3) { now++ }
        val q = queue(c, policy = BatchPolicy(4, 4))
        q.setViewport(0, setOf(0, 1))
        q.setFrames(jobs(8))
        advanceUntilIdle()
        assertTrue(q.statuses.value.values.all { it is PreviewStatus.Ready })
        assertTrue(c.sizeBytes <= one * 4, "cache ${c.sizeBytes} over limit")
        assertTrue(c.count < 8)
        for (i in 0..1) {
            val s = q.statuses.value[i]
            assertIs<PreviewStatus.Ready>(s)
            assertTrue(Files.exists(s.file), "visible frame $i must still be on disk")
        }
    }
}
