package io.github.brianm998.keylapse.cli

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.sin
import kotlin.math.sqrt

/** Measures of a per-frame brightness curve (EV by frame number) for the night-sequence results. Pure maths, no I/O. */
internal object DeflickerNightMetrics {
    /** RMS of the change between frame f and f+1, over the pairs that are both inside [range] and both measured. NaN if none. */
    fun neighbourRms(ev: Map<Int, Double>, range: IntRange): Double {
        var sum = 0.0
        var n = 0
        for (f in range.first until range.last) {
            val a = ev[f] ?: continue
            val b = ev[f + 1] ?: continue
            sum += (b - a) * (b - a)
            n++
        }
        return if (n == 0) Double.NaN else sqrt(sum / n)
    }

    /** The largest change between neighbours inside [range], as the later frame and the change (signed). Null if none. */
    fun largestStep(ev: Map<Int, Double>, range: IntRange): Pair<Int, Double>? {
        var best: Pair<Int, Double>? = null
        for (f in range.first until range.last) {
            val a = ev[f] ?: continue
            val b = ev[f + 1] ?: continue
            if (best == null || abs(b - a) > abs(best.second)) best = (f + 1) to (b - a)
        }
        return best
    }

    /**
     * RMS, in EV, of the part of the curve over [range] whose period is [minPeriod] to [maxPeriod] frames.
     * Missing frames are filled by straight lines between measured ones, a straight line is removed, a Hann window
     * limits leakage from slow drifts, and the power of the discrete Fourier bins with those periods is added up
     * (Parseval; a sine of amplitude A gives A / sqrt 2). NaN when fewer than two frames are measured.
     */
    fun pulseRms(ev: Map<Int, Double>, range: IntRange, minPeriod: Int = 12, maxPeriod: Int = 50): Double {
        val n = range.count()
        val known = range.filter { it in ev }
        if (known.size < 2 || n < maxPeriod) return Double.NaN
        val x = DoubleArray(n) { i ->
            val f = range.first + i
            ev[f] ?: run {
                val lo = known.lastOrNull { it < f }
                val hi = known.firstOrNull { it > f }
                when {
                    lo == null -> ev.getValue(hi!!)
                    hi == null -> ev.getValue(lo)
                    else -> ev.getValue(lo) + (ev.getValue(hi) - ev.getValue(lo)) * (f - lo) / (hi - lo)
                }
            }
        }
        // Remove the least-squares line.
        val mx = (n - 1) / 2.0
        val my = x.average()
        var sxy = 0.0
        var sxx = 0.0
        for (i in 0 until n) { sxy += (i - mx) * (x[i] - my); sxx += (i - mx) * (i - mx) }
        val slope = sxy / sxx
        val w = DoubleArray(n) { 0.5 - 0.5 * cos(2 * PI * it / n) }
        val y = DoubleArray(n) { (x[it] - my - slope * (it - mx)) * w[it] }
        val windowPower = w.sumOf { it * it } / n
        val kLow = ceil(n.toDouble() / maxPeriod).toInt()
        val kHigh = floor(n.toDouble() / minPeriod).toInt()
        var power = 0.0
        for (k in kLow..kHigh) {
            var re = 0.0
            var im = 0.0
            for (i in 0 until n) {
                val angle = 2 * PI * k * i / n
                re += y[i] * cos(angle)
                im -= y[i] * sin(angle)
            }
            power += re * re + im * im
        }
        return sqrt(2 * power / (n.toDouble() * n * windowPower))
    }
}
