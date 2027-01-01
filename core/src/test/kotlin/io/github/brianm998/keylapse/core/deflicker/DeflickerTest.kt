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

    /** A fast ramp down (40 frames, 4 EV), a long flat night (500 frames) with noise, a fast ramp up. Returns the true curve and the noisy measurement. */
    private fun night(): Pair<DoubleArray, DoubleArray> {
        val ramp = 40
        val flat = 500
        fun ease(x: Double) = 0.5 - 0.5 * kotlin.math.cos(Math.PI * x)
        val truth = DoubleArray(2 * ramp + flat) {
            when {
                it < ramp -> -2.0 - 4.0 * ease(it / (ramp - 1.0))
                it < ramp + flat -> -6.0
                else -> -6.0 + 4.0 * ease((it - ramp - flat) / (ramp - 1.0))
            }
        }
        // Random noise of up to 0.2 EV either way.
        val random = Random(7)
        val noisy = DoubleArray(truth.size) { truth[it] + random.nextDouble(-0.2, 0.2) }
        return truth to noisy
    }

    /** RMS of the part of [values] with periods of 12 to 50 frames (DFT over the whole range). */
    private fun pulse(values: List<Double>): Double {
        val n = values.size
        val mean = values.average()
        var power = 0.0
        for (k in 1 until n / 2) {
            val period = n.toDouble() / k
            if (period < 12 || period > 50) continue
            var re = 0.0
            var im = 0.0
            for (t in 0 until n) {
                re += (values[t] - mean) * kotlin.math.cos(2 * Math.PI * k * t / n)
                im -= (values[t] - mean) * kotlin.math.sin(2 * Math.PI * k * t / n)
            }
            power += 2 * (re * re + im * im) / (n.toDouble() * n)
        }
        return sqrt(power / 2)
    }

    private fun rms(values: List<Double>) = sqrt(values.sumOf { it * it } / values.size)

    @Test
    fun autoRemovesSlowPulsesInTheFlatPartAndKeepsTheRamps() {
        val (truth, noisy) = night()
        val auto = adaptiveTarget(noisy)
        val fixed15 = smoothTarget(noisy, 15)
        val fixed61 = smoothTarget(noisy, 61)
        val flat = 90 until 490
        val flatPulse = { t: DoubleArray -> pulse(flat.map { t[it] - truth[it] }) }
        assertTrue(flatPulse(auto) <= flatPulse(fixed15) / 3, "auto ${flatPulse(auto)} fixed 15 ${flatPulse(fixed15)}")
        val ramps = (0 until 40).toList() + (truth.size - 40 until truth.size).toList()
        val rampError = { t: DoubleArray -> rms(ramps.map { t[it] - truth[it] }) }
        assertTrue(rampError(auto) <= rampError(fixed61) / 2, "auto ${rampError(auto)} fixed 61 ${rampError(fixed61)}")
    }

    @Test
    fun fixedWindowGivesTheSameTargetAsSmoothTarget() {
        val (_, noisy) = night()
        assertContentEquals(smoothTarget(noisy, 15), Smoothing.Fixed(15).target(noisy))
        assertContentEquals(adaptiveTarget(noisy), Smoothing.Auto.target(noisy))
        assertEquals(Smoothing.Auto, Smoothing.DEFAULT)
    }

    @Test
    fun adaptiveTargetIgnoresGapsWithoutClosingThemInTime() {
        val ramp = DoubleArray(200) { -3.0 - 0.02 * it }
        val gapped = ramp.copyOf().also { for (i in 80 until 120) it[i] = Double.NaN }
        val t = adaptiveTarget(gapped)
        assertTrue(t.all { it.isFinite() })
        for (i in ramp.indices) assertEquals(ramp[i], t[i], 0.02, "frame $i")
    }

    @Test
    fun adaptiveTargetIsFiniteForDegenerateInput() {
        assertEquals(0, adaptiveTarget(DoubleArray(0)).size)
        assertContentEquals(DoubleArray(5), adaptiveTarget(DoubleArray(5) { Double.NaN }))
        val constant = adaptiveTarget(DoubleArray(300) { -4.5 })
        for (v in constant) assertEquals(-4.5, v, 1e-9)
        assertEquals(-2.0, adaptiveTarget(doubleArrayOf(-2.0))[0], 1e-9)
        val two = adaptiveTarget(doubleArrayOf(-2.0, -1.0))
        assertTrue(two.all { it.isFinite() && it in -2.5..-0.5 }, two.toList().toString())
        val ten = DoubleArray(10) { -3.0 + 0.1 * it }
        val tenTarget = adaptiveTarget(ten)
        for (i in ten.indices) assertEquals(ten[i], tenTarget[i], 1e-6)
        // Only a far-away frame has data: every frame still gets a finite value.
        val far = DoubleArray(400) { Double.NaN }.also { it[399] = -1.0 }
        assertTrue(adaptiveTarget(far).all { it == -1.0 })
    }
}
