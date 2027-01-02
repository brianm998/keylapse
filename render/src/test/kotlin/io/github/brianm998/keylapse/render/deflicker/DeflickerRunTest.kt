package io.github.brianm998.keylapse.render.deflicker

import io.github.brianm998.keylapse.core.*
import io.github.brianm998.keylapse.core.deflicker.Area
import io.github.brianm998.keylapse.core.deflicker.DeflickerState
import io.github.brianm998.keylapse.core.deflicker.Smoothing
import io.github.brianm998.keylapse.engine.*
import io.github.brianm998.keylapse.render.FakeRunProxies
import io.github.brianm998.keylapse.render.RecordingEngine
import io.github.brianm998.keylapse.render.preview.PreviewCache
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.sqrt
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DeflickerRunTest {
    private val root = Files.createTempDirectory("deflicker")
    private val fake = FakeEngine(root.resolve("engine"))
    private val cache = PreviewCache(root.resolve("cache"), 1_000_000)
    private val runner = DeflickerRun(fake, "1.0", cache, 96)
    private val exposure = ControlKey("exposure", InterpolationKind.LINEAR, SettingValue.Numeric(0.0))
    private val random = Random(4395)
    private val points = (1..30).map { Keyframe(it, SettingValue.Numeric(if (random.nextBoolean()) 0.2 else -0.2)) }
    private val base = BaseLayer(mapOf("temperature" to SettingValue.Numeric(5300.0)))
    private val keys = KeyframeLayer(listOf(Keyframes(exposure, points)))
    private val previous = DeflickerLayer(mapOf(2 to 0.13, 40 to 0.4))
    private val jobs = points.map {
        val source = Files.createFile(root.resolve("frame-" + it.frame))
        val temperature = ControlKey("temperature", InterpolationKind.MIRED, SettingValue.Numeric(5500.0))
        FrameJob(source, it.frame, resolveFrame(SettingsLayers(base, keys), it.frame, listOf(exposure, temperature)).values)
    }

    @AfterTest fun cleanup() { root.toFile().deleteRecursively() }

    @Test fun correctsPointTwoEvWithoutEditingUserSettingsAndReusesCachedPreviews() = runBlocking {
        val before = jobs.map { it.settings.toMap() }
        val initial = runner.run(jobs, options = DeflickerOptions(tolerance = 2.0, frameLimit = 2.0))
        assertEquals(0, initial.passes)
        val events = runner.events(jobs, previous, DeflickerOptions()).toList()
        val result = (events.last() as DeflickerEvent.Finished).result
        val progress = events.filterIsInstance<DeflickerEvent.Pass>()
        assertEquals((1..result.passes).toList(), progress.map { it.number })
        assertTrue(progress.all { it.rms != null && it.rms >= 0.01 })
        assertEquals(initial.analysis.before, result.analysis.before)
        assertEquals(initial.analysis.target, result.analysis.target)
        assertTrue(result.passes in 1..5)
        assertTrue(result.gain > 1.5)
        assertTrue(result.rms!! < 0.01, result.toString())
        assertEquals(DeflickerState.CONVERGED, result.analysis.state)
        assertEquals(30, result.analysis.target.size)
        assertEquals(points, keys.byControl.getValue("exposure").frames)
        assertEquals(mapOf("temperature" to SettingValue.Numeric(5300.0)), base.values)
        assertEquals(before, jobs.map { it.settings })
        assertEquals(0.4, result.layer.exposureOffset(40))
        val counts = jobs.map { fake.attemptsFor(it.index) }
        assertEquals(result.analysis, runner.run(jobs).analysis)
        assertEquals(counts, jobs.map { fake.attemptsFor(it.index) })
    }

    @Test fun flickerSummaryHasBeforeAndAfterWithoutExtraRenders() = runBlocking {
        // A nearly constant target, so that what is left is only what the correction missed.
        val result = runner.run(jobs, options = DeflickerOptions(Smoothing.Fixed(101)))
        val f = result.analysis.flicker!!
        // The input alternates randomly by +-0.2 EV between 0.0 and 0.4 apart; measured from the same decodes.
        fun rmsStep(values: Map<Int, Double>) =
            sqrt(values.keys.filter { it + 1 in values }.map { (values.getValue(it + 1) - values.getValue(it)).pow(2) }.average())
        assertEquals(rmsStep(result.analysis.before), f.rmsBeforeEv!!, 0.003)
        assertEquals(rmsStep(result.analysis.after), f.rmsAfterEv!!, 0.003)
        assertTrue(f.rmsBeforeEv!! > 0.2 && f.rmsAfterEv!! < 0.02, f.toString())
        assertTrue(f.stillJumping.isEmpty())
        assertEquals(0, f.notChecked)
        assertTrue(f.worstRegionBefore != null && f.worstRegionAfter != null)
        // One probe and one measurement per frame, plus one render per correcting pass: the check adds none.
        assertTrue(jobs.all { fake.attemptsFor(it.index) <= 2 + result.passes })
    }

    @Test fun aFrameTheEngineCannotCorrectIsListedAndSkippedFramesAreNotChecked() = runBlocking {
        fake.inject(1, FakeEngine.Fault.UNRESPONSIVE)
        val limited = object : RawEngine by fake {
            override fun controls(version: String) = fake.controls(version).map {
                if (it.shared == SharedControl.EXPOSURE) it.copy(min = -0.2, max = -0.1, default = -0.1) else it
            }
        }
        // Frame 10 starts 0.3 EV below the others; the exposure range (-0.2 to -0.1) can only give back 0.1 EV of that, and the others cannot move into it without getting worse.
        val uneven = jobs.map { job ->
            job.copy(settings = mapOf("exposure" to SettingValue.Numeric(if (job.index == 10) -0.3 else 0.0)))
        }
        val result = DeflickerRun(limited, "1.0", cache, 96).run(uneven, options = DeflickerOptions(Smoothing.Fixed(101)))
        val f = result.analysis.flicker!!
        assertEquals(1, f.notChecked)
        // A jump is between two frames, so frame 10 is listed with both its neighbours.
        assertEquals(listOf(9, 10, 11), f.stillJumping.map { it.frame }, f.toString())
        assertTrue(f.stillJumping.first().jumpEv > 0.05)
        assertTrue(f.stillJumping.none { it.frame == 1 })
        assertEquals(f.stillJumping.sortedByDescending { it.jumpEv }, f.stillJumping)
    }

    @Test fun reportsFramesDonePerStage() = runBlocking {
        val events = runner.events(jobs, previous, DeflickerOptions()).toList()
        val result = (events.last() as DeflickerEvent.Finished).result
        val frames = events.filterIsInstance<DeflickerEvent.Frames>()
        val stages = frames.groupBy { it.stage to it.pass }
        assertEquals(listOf(DeflickerStage.MEASURE to 0, DeflickerStage.RESPONSE to 0) + (1..result.passes).map { DeflickerStage.PASS to it }, stages.keys.toList())
        for ((_, group) in stages) {
            assertEquals(listOf(0, 12, 24, 30), group.map { it.done }.take(4))
            assertTrue(group.all { it.total == group.first().total })
            assertEquals(group.first().total, group.last().done)
        }
        assertEquals(30, stages.getValue(DeflickerStage.MEASURE to 0).first().total)
        // Listening changes nothing: a run without listeners gives the same layer and passes.
        val plain = runner.run(jobs, previous, DeflickerOptions())
        assertEquals(result.layer, plain.layer)
        assertEquals(result.passes, plain.passes)
    }

    @Test fun unchangedFramesAreNotRenderedAgainEvenAfterCacheEviction() = runBlocking {
        cache.maxBytes = 0
        val mostlyFlat = jobs.map { job ->
            job.copy(settings = mapOf("exposure" to SettingValue.Numeric(if (job.index == 22) 0.2 else 0.0)))
        }
        val result = runner.run(mostlyFlat, options = DeflickerOptions(Smoothing.Fixed(5)))
        assertTrue(result.passes > 0)
        // Every frame is probed once, so frame 5 is rendered twice and never again.
        assertEquals(2, fake.attemptsFor(5))
        assertTrue(fake.attemptsFor(22) > 1)
    }

    @Test fun skipsFramesWhosePreviewDoesNotRespondToExposure() = runBlocking {
        for (i in 1..3) fake.inject(i, FakeEngine.Fault.UNRESPONSIVE)
        val result = runner.run(jobs, previous)
        assertEquals(setOf(1, 2, 3), result.skipped.keys)
        assertTrue(result.skipped.values.all { "does not respond" in it })
        assertEquals(result.skipped.keys, result.analysis.skipped)
        assertEquals(2, fake.attemptsFor(1))
        assertEquals(0.13, result.layer.exposureOffset(2))
        assertTrue(result.rms!! < 0.01, result.toString())
        assertEquals(DeflickerState.CONVERGED, result.analysis.state)
    }

    @Test fun skipsFailuresAndKeepsTheirOldOffsets() = runBlocking {
        fake.inject(2, FakeEngine.Fault.FAIL_ALWAYS)
        val result = runner.run(jobs, previous)
        assertEquals(setOf(2), result.skipped.keys)
        assertEquals(1, fake.attemptsFor(2))
        assertEquals(0.13, result.layer.exposureOffset(2))
        assertTrue(2 !in result.analysis.target)
        assertTrue(result.rms!! < 0.01)
    }

    @Test fun unusableAreaDoesNotReportFalseConvergence() = runBlocking {
        val result = runner.run(jobs.take(3), previous, DeflickerOptions(area = Area(200, 200, 1, 1)))
        assertEquals(3, result.skipped.size)
        assertEquals(null, result.rms)
        assertEquals(previous.offsets, result.layer.offsets)
    }

    @Test fun clampsAndKeepsTheBestMeasuredLayer() = runBlocking {
        val limited = object : RawEngine by fake {
            override fun controls(version: String) = fake.controls(version).map {
                if (it.shared == SharedControl.EXPOSURE) it.copy(min = -0.21, max = 0.21) else it
            }
        }
        val dark = jobs.mapIndexed { i, job ->
            job.copy(settings = mapOf("exposure" to SettingValue.Numeric(if (i == 3) 0.21 else -0.21)))
        }
        val result = DeflickerRun(limited, "1.0", cache, 96).run(dark, options = DeflickerOptions(tolerance = 1e-8))
        assertTrue(result.rms!! > 1e-8)
        assertEquals(DeflickerState.BEST_EFFORT, result.analysis.state)
        assertTrue(result.layer.exposureOffset(4) < 0)
        assertTrue(result.passes <= 5)
        for (index in result.analysis.before.keys) {
            assertTrue(abs(result.analysis.target.getValue(index) - result.analysis.after.getValue(index)) <=
                abs(result.analysis.target.getValue(index) - result.analysis.before.getValue(index)) + 1e-12)
        }
    }

    @Test fun cancellationLeavesPreviousLayerAlone() = runBlocking {
        fake.inject(2, FakeEngine.Fault.STALL)
        var published = previous
        val job = launch { published = runner.run(jobs, previous).layer }
        withTimeout(5000) { while (fake.attemptsFor(2) == 0) yield() }
        job.cancelAndJoin()
        assertTrue(published === previous)
        assertEquals(mapOf(2 to 0.13, 40 to 0.4), previous.offsets)
    }

    private fun cacheFor(name: String) = PreviewCache(root.resolve(name), 10_000_000)

    /**
     * Engine whose frames answer exposure changes their own way: [respond] gets the frame, its baseline exposure, the
     * requested exposure and how many non-probe changes were asked before, and returns the exposure to draw.
     */
    private inner class Quirky(frames: List<FrameJob>, val respond: (index: Int, base: Double, ev: Double, corrections: Int) -> Double) : RawEngine by fake {
        val renders = ConcurrentHashMap<Int, MutableList<Double>>()
        private val corrections = ConcurrentHashMap<Int, Int>()
        private val baselines = frames.associate { it.index to ((it.settings["exposure"] as SettingValue.Numeric).value) }

        override suspend fun renderPreviews(jobs: List<FrameJob>, longEdge: Int) = fake.renderPreviews(jobs.map { job ->
            val ev = (job.settings["exposure"] as SettingValue.Numeric).value
            val base = baselines.getValue(job.index)
            renders.getOrPut(job.index) { mutableListOf() } += ev
            val probe = abs(abs(ev - base) - 0.2) < 1e-9
            val n = if (ev == base || probe) corrections[job.index] ?: 0 else corrections.merge(job.index, 1, Int::plus)!! - 1
            job.copy(settings = job.settings + ("exposure" to SettingValue.Numeric(respond(job.index, base, ev, n))))
        }, longEdge)
    }

    private fun many(count: Int): List<FrameJob> {
        val rnd = Random(77)
        return (1..count).map {
            val source = Files.createFile(root.resolve("many-" + it))
            FrameJob(source, it, mapOf("exposure" to SettingValue.Numeric(if (rnd.nextBoolean()) 0.2 else -0.2)))
        }
    }

    private fun worst(result: DeflickerResult) =
        result.analysis.after.keys.maxOf { abs(result.analysis.target.getValue(it) - result.analysis.after.getValue(it)) }

    @Test fun aClampedFrameIsTriedOnceAndNeverGetsWorse() = runBlocking {
        val all = many(40)
        val bright = object : RawEngine by fake {
            override fun controls(version: String) = fake.controls(version).map {
                if (it.shared == SharedControl.EXPOSURE) it.copy(min = -0.21, max = 0.21) else it
            }

            // Frame 4 is much brighter than the rest, so it would need less than the lowest exposure.
            override suspend fun renderPreviews(jobs: List<FrameJob>, longEdge: Int) = fake.renderPreviews(jobs.map {
                if (it.index != 4) it else it.copy(settings = it.settings + ("exposure" to SettingValue.Numeric((it.settings.getValue("exposure") as SettingValue.Numeric).value + 0.5)))
            }, longEdge)
        }
        val result = DeflickerRun(bright, "1.0", cacheFor("q"), 96).run(all, options = DeflickerOptions(Smoothing.Fixed(15)))
        assertTrue(4 in result.clamped, result.clamped.toString())
        assertTrue(result.passes <= 5)
        assertEquals(-0.21, result.layer.exposureOffset(4) + (all[3].settings.getValue("exposure") as SettingValue.Numeric).value, 1e-9)
        for (index in result.analysis.before.keys) {
            assertTrue(abs(result.analysis.target.getValue(index) - result.analysis.after.getValue(index)) <=
                abs(result.analysis.target.getValue(index) - result.analysis.before.getValue(index)) + 1e-12)
        }
    }

    @Test fun aFrameStillFarOffIsCorrectedEvenWhenTheRmsIsMet() = runBlocking {
        val all = many(300)
        // Frame 150 only takes half of its first correction; every other frame is exact.
        val engine = Quirky(all) { index, base, ev, n -> if (index == 150 && n == 0 && ev != base && abs(abs(ev - base) - 0.2) > 1e-9) base + (ev - base) / 2 else ev }
        val events = DeflickerRun(engine, "1.0", cacheFor("q"), 96).events(all, DeflickerLayer(), DeflickerOptions(Smoothing.Fixed(15))).toList()
        val result = (events.last() as DeflickerEvent.Finished).result
        assertTrue(result.passes >= 2, result.toString())
        assertTrue(worst(result) <= 0.02, worst(result).toString())
        assertEquals(DeflickerState.CONVERGED, result.analysis.state)
        assertTrue(result.overLimit.isEmpty())
        // Count the renders of each pass: everybody at first, then only the few frames over the limit.
        val renders = events.filterIsInstance<DeflickerEvent.Frames>().filter { it.stage == DeflickerStage.PASS && it.done == 0 }.map { it.total }
        assertEquals(result.passes, renders.size)
        assertTrue(renders.first() > 200, renders.toString())
        assertTrue(renders.last() <= 10, renders.toString())
        assertTrue(engine.renders.getValue(150).size >= 4)
    }

    @Test fun aFrameThatCannotBeCorrectedIsReportedAsOverTheLimit() = runBlocking {
        val all = many(300)
        val engine = Quirky(all) { index, base, ev, _ -> if (index == 150 && abs(abs(ev - base) - 0.2) > 1e-9) base else ev }
        val result = DeflickerRun(engine, "1.0", cacheFor("q"), 96).run(all, options = DeflickerOptions(Smoothing.Fixed(15)))
        assertEquals(DeflickerState.BEST_EFFORT, result.analysis.state)
        assertTrue(150 in result.overLimit)
        // Two failed tries in a row and it is left alone: measure, probe, two tries.
        assertEquals(4, engine.renders.getValue(150).size)
        assertTrue(result.passes <= 5)
        assertTrue(150 !in result.layer.offsets)
    }

    @Test fun anOvershootingCorrectionIsFollowedByASmallerStep() = runBlocking {
        val all = many(40)
        val engine = Quirky(all) { index, base, ev, n -> if (index == 20 && n == 0 && abs(abs(ev - base) - 0.2) > 1e-9) base + (ev - base) * 1.8 else ev }
        val result = DeflickerRun(engine, "1.0", cacheFor("q"), 96).run(all, options = DeflickerOptions(Smoothing.Fixed(15)))
        val base = (all[19].settings["exposure"] as SettingValue.Numeric).value
        val moves = engine.renders.getValue(20).map { abs(it - base) }.filter { it > 1e-9 && abs(it - 0.2) > 1e-9 }
        assertTrue(moves.size >= 2, moves.toString())
        assertTrue(moves[1] < moves[0], moves.toString())
        assertTrue(worst(result) <= 0.02)
        assertEquals(DeflickerState.CONVERGED, result.analysis.state)
    }

    @Test fun framesWithDifferentResponsesAllConverge() = runBlocking {
        val all = many(60)
        val engine = Quirky(all) { index, base, ev, _ -> base + (ev - base) * listOf(0.7, 1.0, 1.3)[index % 3] }
        val result = DeflickerRun(engine, "1.0", cacheFor("q"), 96).run(all, options = DeflickerOptions(Smoothing.Fixed(15)))
        assertTrue(worst(result) <= 0.02, worst(result).toString())
        assertEquals(DeflickerState.CONVERGED, result.analysis.state)
        assertTrue(result.passes <= 5)
    }

    private fun flat() = jobs.map { it.copy(settings = mapOf("exposure" to SettingValue.Numeric(if (it.index % 7 == 0) 0.2 else 0.0))) }

    @Test fun proxiesAreUsedForEveryFrameOfARun() = runBlocking {
        val engine = RecordingEngine(fake)
        val proxies = FakeRunProxies()
        val result = DeflickerRun(engine, "1.0", cacheFor("p1"), 96, proxies).run(flat())
        assertEquals(1, proxies.prepared)
        assertTrue(engine.renders.isNotEmpty() && engine.renders.all { it.second })
        assertEquals(DeflickerRun(fake, "1.0", cacheFor("p2"), 96).run(flat()).analysis, result.analysis)
    }

    @Test fun noProxiesWhenPrepareSaysNoOrNoProviderIsGiven() = runBlocking {
        val engine = RecordingEngine(fake)
        DeflickerRun(engine, "1.0", cacheFor("p1"), 96, FakeRunProxies(detail = null)).run(flat())
        assertTrue(engine.renders.isNotEmpty() && engine.renders.none { it.second })
        val plain = RecordingEngine(fake)
        DeflickerRun(plain, "1.0", cacheFor("p2"), 96).run(flat())
        assertTrue(plain.renders.none { it.second })
    }

    @Test fun oneFrameWithoutAProxySendsTheWholeRunToFullRaws() = runBlocking {
        val engine = RecordingEngine(fake)
        val result = DeflickerRun(engine, "1.0", cacheFor("p1"), 96, FakeRunProxies(missing = setOf(17))).run(flat())
        assertTrue(engine.sourcesAreSeparated(), engine.renders.toString())
        // Frame 17 is in the second batch of 12: the missing proxy is found before any of that batch is rendered.
        assertEquals(jobs.take(12).map { it.index }.toSet(), engine.renders.filter { it.second }.map { it.first }.toSet())
        // Every frame was rendered from the full raw after the restart.
        assertEquals(jobs.map { it.index }.toSet(), engine.renders.filter { !it.second }.map { it.first }.toSet())
        assertEquals(DeflickerRun(fake, "1.0", cacheFor("p2"), 96).run(flat()).analysis, result.analysis)
    }

    @Test fun oneFailedProxyRenderRestartsTheRunOnFullRaws() = runBlocking {
        val engine = RecordingEngine(fake, failProxy = setOf(9))
        val result = DeflickerRun(engine, "1.0", cacheFor("p1"), 96, FakeRunProxies()).run(flat())
        assertTrue(engine.sourcesAreSeparated(), engine.renders.toString())
        assertEquals(listOf(true, false), engine.renders.filter { it.first == 9 }.map { it.second }.take(2))
        assertEquals(jobs.map { it.index }.toSet(), engine.renders.filter { !it.second }.map { it.first }.toSet())
        assertTrue(result.skipped.isEmpty())
        assertEquals(DeflickerRun(fake, "1.0", cacheFor("p2"), 96).run(flat()).analysis, result.analysis)
    }

    @Test fun aRunLeavesKeyframesAndSourceFilesAlone() = runBlocking {
        val sourcesBefore = jobs.map { Files.size(it.source) to Files.getLastModifiedTime(it.source) }
        val settingsBefore = jobs.map { it.settings.toMap() }
        DeflickerRun(RecordingEngine(fake), "1.0", cacheFor("p1"), 96, FakeRunProxies()).run(jobs)
        assertEquals(sourcesBefore, jobs.map { Files.size(it.source) to Files.getLastModifiedTime(it.source) })
        assertEquals(settingsBefore, jobs.map { it.settings })
        assertEquals(points, keys.byControl.getValue("exposure").frames)
    }
}
