package io.github.brianm998.keylapse.core.deflicker

import kotlin.math.exp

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
    val sigma = window / 4.0
    val reach = window / 2
    val out = DoubleArray(n)
    for (i in 0 until n) {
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
        out[i] = if (det < 1e-12) sy / sw else (sxx * sy - sx * sxy) / det
    }
    return out
}
