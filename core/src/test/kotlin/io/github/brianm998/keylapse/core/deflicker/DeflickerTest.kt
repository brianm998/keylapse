package io.github.brianm998.keylapse.core.deflicker

import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.sqrt
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertContentEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class DeflickerTest {
    private fun flat(w: Int, h: Int, v: Float) = FloatArray(w * h * 3) { v }

    @Test
    fun uniformGrayMatchesKnownValue() {
        val r = measureLuminance(flat(20, 20, 0.5f), 20, 20)
        val expected = ln(srgbToLinear(0.5)) / ln(2.0)
        assertEquals(expected, assertIs<Luminance.Value>(r).ev, 0.005)
        // mid gray is about -2.2 EV
        assertEquals(-2.2245, expected, 0.001)
    }

    @Test
    fun areaRestrictsMeasurement() {
        val img = flat(10, 10, 0.2f)
        for (y in 0 until 10) for (x in 5 until 10) for (c in 0..2) img[(y * 10 + x) * 3 + c] = 0.8f
        val left = assertIs<Luminance.Value>(measureLuminance(img, 10, 10, Area(0, 0, 5, 10)))
        assertEquals(ln(srgbToLinear(0.2)) / ln(2.0), left.ev, 0.005)
    }

    @Test
    fun clippedAndBlackPixelsAreDropped() {
        val img = flat(10, 10, 0.5f)
        for (p in 0 until 30) for (c in 0..2) img[p * 3 + c] = 1f
        for (p in 30 until 50) for (c in 0..2) img[p * 3 + c] = 0f
        val r = assertIs<Luminance.Value>(measureLuminance(img, 10, 10))
        assertEquals(50, r.usablePixels)
        assertEquals(ln(srgbToLinear(0.5)) / ln(2.0), r.ev, 0.005)
    }

    @Test
    fun movingBrightPatchesStayWithinTolerance() {
        val w = 100
        val h = 100
        fun frame(px: Int): FloatArray {
            val img = flat(w, h, 0.4f)
            // bright (but unclipped) headlight patches covering 8% of the frame
            for (y in 40 until 48) for (x in px until px + 10) for (c in 0..2) img[(y * w + x) * 3 + c] = 0.97f
            return img
        }
        val ref = (assertIs<Luminance.Value>(measureLuminance(flat(w, h, 0.4f), w, h))).ev
        for (px in listOf(0, 30, 80)) {
            val v = assertIs<Luminance.Value>(measureLuminance(frame(px), w, h)).ev
            assertTrue(abs(v - ref) < 0.05, "patch at $px shifted by ${v - ref}")
        }
        // the position of the patch must not matter
        val a = assertIs<Luminance.Value>(measureLuminance(frame(0), w, h)).ev
        val b = assertIs<Luminance.Value>(measureLuminance(frame(80), w, h)).ev
        assertEquals(a, b, 0.005)
    }

    @Test
    fun tooFewUsablePixelsSaysSo() {
        val r = measureLuminance(flat(10, 10, 1f), 10, 10)
        assertIs<Luminance.Insufficient>(r)
        assertIs<Luminance.Insufficient>(measureLuminance(flat(10, 10, 0f), 10, 10))
    }

    @Test
    fun targetFollowsRampAndEnds() {
        val ramp = DoubleArray(100) { -3.0 - 0.02 * it }
        val t = smoothTarget(ramp, 21)
        for (i in ramp.indices) assertEquals(ramp[i], t[i], 1e-6)
    }

    @Test
    fun targetRemovesNoise() {
        val rnd = Random(1)
        val truth = DoubleArray(200) { -3.0 - 0.01 * it }
        val noisy = DoubleArray(200) { truth[it] + (rnd.nextDouble() - 0.5) * 0.4 }
        val t = smoothTarget(noisy, 31)
        val rms = sqrt(truth.indices.sumOf { (t[it] - truth[it]) * (t[it] - truth[it]) } / 200)
        assertTrue(rms < 0.05, "rms $rms")
        assertTrue(smoothTarget(DoubleArray(0), 5).isEmpty())
        assertEquals(2.0, smoothTarget(doubleArrayOf(2.0), 9)[0], 1e-12)
    }

    @Test
    fun gainEstimatedAndClamped() {
        val base = doubleArrayOf(-3.0, -2.5, -3.2, -2.9, -3.1)
        assertEquals(1.3, estimateGain(base, DoubleArray(5) { base[it] + 0.26 }, 0.2), 1e-9)
        assertEquals(2.0, estimateGain(base, DoubleArray(5) { base[it] + 1.0 }, 0.2), 0.0)
        assertEquals(0.5, estimateGain(base, DoubleArray(5) { base[it] + 0.01 }, 0.2), 0.0)
    }

    @Test
    fun stepDoesNotChangeInputs() {
        val target = doubleArrayOf(-3.0, -3.0)
        val measured = doubleArrayOf(-3.2, -2.8)
        val layer = doubleArrayOf(0.1, 0.2)
        val t0 = target.copyOf(); val m0 = measured.copyOf(); val l0 = layer.copyOf()
        val r = deflickerStep(target, measured, 1.0, layer)
        assertContentEquals(t0, target); assertContentEquals(m0, measured); assertContentEquals(l0, layer)
        assertEquals(0.2, r.rmsError, 1e-12)
        assertEquals(0.3, r.layer[0], 1e-12)
        assertEquals(0.0, r.layer[1], 1e-12)
    }

    private fun simulate(trueGain: Double, assumedGain: Double): Double {
        val rnd = Random(42)
        val n = 100
        val base = DoubleArray(n) { -3.0 - 0.01 * it }
        val flicker = DoubleArray(n) { (rnd.nextDouble() * 2 - 1) * 0.2 * sqrt(3.0) }
        fun measure(layer: DoubleArray) = DoubleArray(n) { base[it] + flicker[it] + trueGain * layer[it] }
        var layer = DoubleArray(n)
        val target = smoothTarget(measure(layer), 25)
        var rms = Double.MAX_VALUE
        for (pass in 1..5) {
            val r = deflickerStep(target, measure(layer), assumedGain, layer)
            rms = r.rmsError
            if (rms < 0.01) return rms
            layer = r.layer
        }
        return sqrt(target.indices.sumOf { (target[it] - measure(layer)[it]).let { e -> e * e } } / n)
    }

    @Test
    fun simulatedEngineConverges() {
        assertTrue(simulate(1.0, 1.0) < 0.01)
        assertTrue(simulate(1.3, 1.3) < 0.01)
        assertTrue(simulate(1.3, 1.0) < 0.01)
    }
}
