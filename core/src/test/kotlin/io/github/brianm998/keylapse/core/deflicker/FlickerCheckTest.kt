package io.github.brianm998.keylapse.core.deflicker

import kotlin.math.pow
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class FlickerCheckTest {
    private val w = 32
    private val h = 32

    /** A flat gray frame at [ev] relative to 0.2 linear, with [cornerEv] added in the top-left quarter. */
    private fun frame(ev: Double, cornerEv: Double = 0.0): FloatArray {
        val out = FloatArray(w * h * 3)
        for (y in 0 until h) for (x in 0 until w) {
            val e = ev + if (x < w / 4 && y < h / 4) cornerEv else 0.0
            val lin = 0.2 * 2.0.pow(e)
            val s = (if (lin <= 0.0031308) lin * 12.92 else 1.055 * lin.pow(1 / 2.4) - 0.055).toFloat()
            val i = (y * w + x) * 3
            out[i] = s; out[i + 1] = s; out[i + 2] = s
        }
        return out
    }

    private fun run(n: Int = 60, extra: (Int) -> Pair<Double, Double> = { 0.0 to 0.0 }): FlickerMeasurement {
        val acc = FlickerAccumulator()
        for (i in 0 until n) {
            val (d, c) = extra(i)
            acc.add(frame(-1.0 - i * 0.01 + d, c), w, h)
        }
        return acc.measure()
    }

    private val baseline = FlickerBaseline(0.025, 0.06)

    @Test fun steadyRampPasses() {
        val m = run()
        assertTrue(m.rmsEv < 0.01, "rms ${m.rmsEv}")
        assertEquals(FlickerVerdict.Pass, judgeFlicker(m, baseline))
    }

    @Test fun randomFlickerFails() {
        val r = Random(1)
        val m = run { (r.nextDouble() - 0.5) * 0.4 to 0.0 }
        assertTrue(judgeFlicker(m, baseline) is FlickerVerdict.Fail, "rms ${m.rmsEv}")
    }

    @Test fun singleBrightFrameFailsAndIsNamed() {
        val m = run { if (it == 30) 0.4 to 0.0 else 0.0 to 0.0 }
        assertTrue(judgeFlicker(m, baseline) is FlickerVerdict.Fail)
        assertEquals(30, m.worst.first().frame)
    }

    @Test fun flickerInOneCornerFails() {
        val r = Random(2)
        val m = run { 0.0 to (r.nextDouble() - 0.5) * 0.8 }
        assertTrue(judgeFlicker(m, baseline) is FlickerVerdict.Fail, "rms ${m.rmsEv} in ${m.rmsRegion}")
        assertTrue(m.worst.first().region.contains("row 1 column 1"))
    }

    @Test fun clippedFramesAreNotJudged() {
        val acc = FlickerAccumulator()
        repeat(40) { acc.add(FloatArray(w * h * 3) { 1f }, w, h) }
        val v = judgeFlicker(acc.measure(), baseline)
        assertTrue(v is FlickerVerdict.NotJudged)
    }

    @Test fun noBaselineIsNotJudgedAndMakesOne() {
        val m = run()
        val v = judgeFlicker(m, null)
        assertTrue(v is FlickerVerdict.NotJudged && v.baseline == m.baseline)
    }

    @Test fun ceilingCapsAnAcceptedBadBaseline() {
        val r = Random(3)
        val m = run { (r.nextDouble() - 0.5) * 0.8 to 0.0 }
        assertTrue(judgeFlicker(m, FlickerBaseline(0.5, 1.0)) is FlickerVerdict.Fail)
    }

    private fun rows(n: Int, ev: (Int) -> Double, corner: (Int) -> Double = { 0.0 }, skip: Set<Int> = emptySet()): Map<Int, DoubleArray> =
        (1..n).filter { it !in skip }.associateWith { measureRegions(frame(ev(it), corner(it)), w, h, null) }

    @Test fun summaryAgreesWithTheValuesPutIn() {
        // Alternating +-0.1 EV: neighbours differ by 0.2 EV; after correction only a ramp of 0.01 EV per frame is left.
        val before = rows(20, { -1.0 + if (it % 2 == 0) 0.1 else -0.1 })
        val after = rows(20, { -1.0 - it * 0.01 })
        val s = summarizeFlicker(before, after, 0)
        assertEquals(0.2, s.rmsBeforeEv!!, 0.01)
        assertEquals(0.01, s.rmsAfterEv!!, 0.002)
        assertTrue(s.stillJumping.isEmpty())
        assertEquals(0, s.notChecked)
    }

    @Test fun aFrameThatStillJumpsIsListedWorstFirstAndSkippedFramesAreNotChecked() {
        val before = rows(20, { -1.0 })
        val after = rows(20, { -1.0 + if (it == 5) 0.3 else if (it == 12) 0.1 else 0.0 }, skip = setOf(8))
        val s = summarizeFlicker(before, after, 1)
        // A jump is between two frames, so the neighbours of an odd frame are listed with it.
        assertEquals(listOf(4, 5, 6, 11, 12, 13), s.stillJumping.map { it.frame })
        assertEquals(1, s.notChecked)
        assertTrue(s.lines().any { "1 frame could not be checked" in it })
        assertTrue(s.lines().any { "6 frames still jump" in it })
        // Frame 7 has a missing neighbour at 8 and a smooth one at 6: nothing to compare with the gap.
        assertTrue(s.stillJumping.none { it.frame == 7 || it.frame == 9 })
    }

    @Test fun flickerInOneCornerShowsInTheRegionNumbers() {
        val before = rows(20, { -1.0 }, { if (it % 2 == 0) 0.5 else 0.0 })
        val after = rows(20, { -1.0 })
        val s = summarizeFlicker(before, after, 0)
        assertEquals("cell row 1 column 1", s.worstRegionBefore!!.region)
        assertTrue(s.worstRegionBefore!!.rmsEv > 0.2)
        assertEquals(0.0, s.worstRegionAfter!!.rmsEv, 1e-6)
    }
}
