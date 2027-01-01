package io.github.brianm998.keylapse.core.deflicker

import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * NaN marks a missing observation. Ignore it without closing the gap in time.
 * Smooth target curve from the first measurement (EV per frame).
 *
 * Chosen smoother: Gaussian-weighted local linear regression. A plain Gaussian average
 * flattens a slow ramp and drifts at the ends (it is pulled toward the interior); fitting a
 * line locally keeps ramps and is unbiased at both ends for linear trends. The window is in
 * frames: sigma = window / 4, and weights are cut off at 2 sigma (window / 2 each side).
 * A window of 1 or less returns the input unchanged.
 */
fun smoothTarget(measured: DoubleArray, window: Int): DoubleArray {
    val n = measured.size
    if (n == 0 || window <= 1) return measured.copyOf()
    return DoubleArray(n) { fitAt(measured, it, window.toDouble()) }
}

/** Local linear fit at frame [i] with a Gaussian of sigma = [window] / 4 cut off at [window] / 2 frames each side. */
private fun fitAt(measured: DoubleArray, i: Int, window: Double): Double {
    val n = measured.size
    val sigma = window / 4.0
    val reach = (window / 2).toInt()
    var sw = 0.0
    var sx = 0.0
    var sy = 0.0
    var sxx = 0.0
    var sxy = 0.0
    for (j in maxOf(0, i - reach)..minOf(n - 1, i + reach)) {
        if (measured[j].isNaN()) continue
        val d = (j - i).toDouble()
        val w = exp(-d * d / (2 * sigma * sigma))
        sw += w
        sx += w * d
        sy += w * measured[j]
        sxx += w * d * d
        sxy += w * d * measured[j]
    }
    val det = sw * sxx - sx * sx
    // Intercept at d = 0 is the fitted value at frame i.
    return if (det < 1e-12) sy / sw else (sxx * sy - sx * sxy) / det
}

/** [DESIGN] Constants of [adaptiveTarget]; see docs/decisions for the measurements behind them. */
internal object AdaptiveDesign {
    /** Candidate windows in frames, narrowest first. */
    val WINDOWS = intArrayOf(15, 21, 31, 45, 61, 91, 121)
    /** Frames each side of a frame whose neighbour differences estimate the local noise. */
    const val NOISE_REACH = 30
    /** Width of the confidence interval in standard errors. */
    const val INTERVAL = 2.0
    /** Window, in frames, over which the logarithm of the chosen windows is smoothed. */
    const val CHOICE_SMOOTHING = 31
    /** Turns a median absolute deviation into a standard deviation for normal noise. */
    const val MAD_TO_SIGMA = 1.4826
}

/**
 * Target whose smoothing adapts to the sequence: wide where frames are steady (night), narrow where the
 * level really moves (sunset and sunrise ramps). There is nothing to tune.
 *
 * 1. Local noise per frame from differences of neighbours within [AdaptiveDesign.NOISE_REACH] frames.
 * 2. Smooth with each window of [AdaptiveDesign.WINDOWS] (the [smoothTarget] fit); the standard error of a
 *    window is the noise times sqrt(1 / effective sample count of its Gaussian).
 * 3. Take the widest window whose +/- 2 standard error interval still intersects those of all narrower ones.
 * 4. Smooth the logarithm of the chosen windows, then fit once more with each frame's own window.
 *
 * NaN (missing) frames are ignored without closing the gap in time. The result is always finite: an empty
 * or all-NaN input gives zeros, and frames out of reach of any measurement take the nearest fitted value.
 */
fun adaptiveTarget(measured: DoubleArray): DoubleArray {
    val n = measured.size
    if (n == 0) return DoubleArray(0)
    if (measured.all { it.isNaN() }) return DoubleArray(n)
    val noise = localNoise(measured)
    val windows = AdaptiveDesign.WINDOWS
    val smooth = windows.map { smoothTarget(measured, it) }
    val logs = DoubleArray(n) { i ->
        var lo = Double.NEGATIVE_INFINITY
        var hi = Double.POSITIVE_INFINITY
        var chosen = -1
        for ((k, w) in windows.withIndex()) {
            val value = smooth[k][i]
            // A window with no data in reach (inside a gap) says nothing; wider ones decide.
            if (!value.isFinite()) continue
            val error = noise[i] * sqrt(1.0 / (2 * sqrt(Math.PI) * w / 4.0))
            lo = max(lo, value - AdaptiveDesign.INTERVAL * error)
            hi = min(hi, value + AdaptiveDesign.INTERVAL * error)
            if (lo > hi) break
            chosen = k
        }
        if (chosen < 0) chosen = windows.lastIndex
        ln(windows[chosen].toDouble())
    }
    val own = smoothTarget(logs, AdaptiveDesign.CHOICE_SMOOTHING)
    val out = DoubleArray(n) { i ->
        val w = exp(own[i].coerceIn(ln(windows.first().toDouble()), ln(windows.last().toDouble())))
        // A frame far from any measurement widens its window until something is in reach.
        var fit = fitAt(measured, i, w)
        var wider = w
        while (!fit.isFinite() && wider < 4.0 * n + 4.0 * windows.last()) {
            wider *= 1.5
            fit = fitAt(measured, i, wider)
        }
        fit
    }
    return fillGaps(out)
}

/** 1.4826 x the median absolute difference of neighbours within reach, over sqrt(2), per frame. */
private fun localNoise(measured: DoubleArray): DoubleArray {
    val n = measured.size
    val scale = AdaptiveDesign.MAD_TO_SIGMA / sqrt(2.0)
    // Only frames that are next to each other in time give a difference; a gap gives none.
    val steps = DoubleArray(n - 1) { if (measured[it].isNaN() || measured[it + 1].isNaN()) Double.NaN else Math.abs(measured[it + 1] - measured[it]) }
    val whole = median(steps.filter { !it.isNaN() }) * scale
    return DoubleArray(n) { i ->
        val reach = AdaptiveDesign.NOISE_REACH
        val near = (maxOf(0, i - reach) until minOf(n - 1, i + reach)).map { steps[it] }.filter { !it.isNaN() }
        if (near.isEmpty()) whole else median(near) * scale
    }
}

private fun median(values: List<Double>): Double {
    if (values.isEmpty()) return 0.0
    val sorted = values.sorted()
    val mid = sorted.size / 2
    return if (sorted.size % 2 == 1) sorted[mid] else (sorted[mid - 1] + sorted[mid]) / 2
}

private fun fillGaps(values: DoubleArray): DoubleArray {
    val good = values.indices.filter { values[it].isFinite() }
    if (good.isEmpty()) return DoubleArray(values.size)
    return DoubleArray(values.size) { i ->
        if (values[i].isFinite()) values[i] else values[good.minByOrNull { Math.abs(it - i) }!!]
    }
}

/** How much the target is smoothed: [Auto] adapts to the sequence, [Fixed] is a window of that many frames. */
sealed interface Smoothing {
    data object Auto : Smoothing

    data class Fixed(val frames: Int) : Smoothing {
        init {
            require(frames > 0)
        }
    }

    /** The target curve for [measured] frames (NaN for missing ones). */
    fun target(measured: DoubleArray): DoubleArray = when (this) {
        Auto -> adaptiveTarget(measured)
        is Fixed -> smoothTarget(measured, frames)
    }

    companion object {
        /** The default for new projects and runs. */
        val DEFAULT: Smoothing = Auto
    }
}
