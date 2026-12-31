package io.github.brianm998.keylapse.render.suggest

import io.github.brianm998.keylapse.core.suggest.KeyframeReason
import io.github.brianm998.keylapse.core.suggest.SuggestOptions
import io.github.brianm998.keylapse.engine.FakeEngine
import io.github.brianm998.keylapse.engine.FrameJob
import io.github.brianm998.keylapse.render.FakeRunProxies
import io.github.brianm998.keylapse.render.RecordingEngine
import io.github.brianm998.keylapse.render.preview.PreviewCache
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SuggestRunTest {
    private val root = Files.createTempDirectory("suggest")
    private val sources = Files.createDirectory(root.resolve("source"))
    private val fake = FakeEngine(root.resolve("engine"))
    private val cache = PreviewCache(root.resolve("cache"), 100_000_000)
    private val jobs = (0 until 832).map { FrameJob(Files.createFile(sources.resolve("f$it")), it, emptyMap()) }
    private val guess = listOf(0, 208, 416, 623, 831)

    @AfterTest fun cleanup() { root.toFile().deleteRecursively() }

    private fun attempted() = jobs.map { it.index }.filter { fake.attemptsFor(it) > 0 }

    @Test fun steadySequenceRendersOnlyTheFirstGuess() = runBlocking {
        val before = Files.list(sources).use { it.map { p -> p.fileName.toString() }.sorted().toList() }
        val seen = mutableListOf<SuggestProgress>()
        val result = SuggestRun(fake, "1.0", cache).run(jobs) { seen += it }
        assertEquals(guess, attempted())
        assertEquals(guess, result.keyframes.map { it.frame })
        assertTrue(result.measured && result.substitutions.isEmpty())
        assertEquals(5, seen.last().measured)
        assertEquals(5, seen.last().keyframes)
        assertEquals(before, Files.list(sources).use { it.map { p -> p.fileName.toString() }.sorted().toList() })
    }

    @Test fun changingLimitsRendersOnlyFramesNotMeasuredBefore() = runBlocking {
        val run = SuggestRun(fake, "1.0", cache)
        run.run(jobs, SuggestOptions(maximum = 4))
        assertEquals(listOf(0, 831), attempted())
        val wide = run.run(jobs)
        assertEquals(guess, attempted())
        assertEquals(3, wide.rendered)
        fake.clearFaults()
        assertEquals(0, run.run(jobs, SuggestOptions(maximum = 4)).rendered)
        assertEquals(0, run.run(jobs, SuggestOptions(sensitivity = 3.0)).rendered)
        assertEquals(0, run.run(jobs).rendered)
    }

    @Test fun unreadableFrameIsReplacedByNeighbourAndReported() = runBlocking {
        fake.inject(416, FakeEngine.Fault.FAIL_ALWAYS)
        val result = SuggestRun(fake, "1.0", cache).run(jobs)
        assertEquals(1, fake.attemptsFor(416))
        assertEquals(listOf(Substitution(416, 415, "injected permanent failure", true)), result.substitutions)
        assertEquals(listOf(0, 208, 415, 623, 831), result.keyframes.map { it.frame })
        assertTrue(result.measured)
    }

    @Test fun unreadableEndStaysInThePlan() = runBlocking {
        fake.inject(0, FakeEngine.Fault.FAIL_ALWAYS)
        val result = SuggestRun(fake, "1.0", cache).run(jobs)
        assertEquals(guess, result.keyframes.map { it.frame })
        assertEquals(KeyframeReason.End, result.keyframes.first().reason)
        assertEquals(listOf(Substitution(0, 1, "injected permanent failure", false)), result.substitutions)
    }

    @Test fun everyRenderFailingGivesThePlanByLengthMarkedNotMeasured() = runBlocking {
        for (j in jobs) fake.inject(j.index, FakeEngine.Fault.FAIL_ALWAYS)
        val result = SuggestRun(fake, "1.0", cache).run(jobs)
        assertFalse(result.measured)
        assertEquals(guess, result.keyframes.map { it.frame })
        assertEquals(guess.toSet(), result.unmeasurable.keys)
    }

    @Test fun cancellingPublishesNothingAndStopsTheRender() = runBlocking {
        fake.inject(0, FakeEngine.Fault.STALL)
        var result: SuggestResult? = null
        val job = launch { result = SuggestRun(fake, "1.0", cache).run(jobs) }
        withTimeout(5000) { while (fake.attemptsFor(0) == 0) yield() }
        job.cancelAndJoin()
        assertNull(result)
        assertTrue(job.isCancelled)
        val after = attempted()
        yield()
        assertEquals(after, attempted())
    }

    private fun cacheFor(name: String) = PreviewCache(root.resolve(name), 10_000_000)

    @Test fun proxiesAreUsedForEveryMeasuredFrame() = runBlocking {
        val engine = RecordingEngine(fake)
        val result = SuggestRun(engine, "1.0", cacheFor("p1"), proxies = FakeRunProxies()).run(jobs)
        assertTrue(engine.renders.isNotEmpty() && engine.renders.all { it.second })
        assertEquals(guess, result.keyframes.map { it.frame })
    }

    @Test fun oneFrameWithoutAProxySendsTheWholeRunToFullRaws() = runBlocking {
        val engine = RecordingEngine(fake)
        val result = SuggestRun(engine, "1.0", cacheFor("p1"), proxies = FakeRunProxies(missing = setOf(416))).run(jobs)
        // The missing proxy is found before the first render, so nothing is rendered twice.
        assertTrue(engine.renders.none { it.second }, engine.renders.toString())
        assertEquals(guess.size, engine.renders.size, engine.renders.toString())
        assertEquals(guess.toSet(), engine.renders.filter { !it.second }.map { it.first }.toSet())
        assertEquals(guess, result.keyframes.map { it.frame })
    }

    @Test fun oneFailedProxyRenderRestartsTheRunOnFullRaws() = runBlocking {
        val engine = RecordingEngine(fake, failProxy = setOf(416))
        val run = SuggestRun(engine, "1.0", cacheFor("p1"), proxies = FakeRunProxies())
        val result = run.run(jobs)
        assertTrue(engine.sourcesAreSeparated(), engine.renders.toString())
        assertEquals(listOf(true, false), engine.renders.filter { it.first == 416 }.map { it.second })
        assertEquals(guess, result.keyframes.map { it.frame })
        assertTrue(result.substitutions.isEmpty())
        // Later runs on the same object stay on full raws.
        run.run(jobs, SuggestOptions(maximum = 4))
        assertTrue(engine.sourcesAreSeparated())
    }

    @Test fun withoutAProviderEverythingIsFullRaw() = runBlocking {
        val engine = RecordingEngine(fake)
        SuggestRun(engine, "1.0", cacheFor("p1")).run(jobs)
        assertTrue(engine.renders.none { it.second })
    }
}
