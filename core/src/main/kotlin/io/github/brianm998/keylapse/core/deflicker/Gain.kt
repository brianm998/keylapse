package io.github.brianm998.keylapse.core.deflicker

const val GAIN_MIN = 0.5
const val GAIN_MAX = 2.0

/**
 * Gain (EV of picture per EV of slider) from paired measurements: [base] at the current
 * setting and [offset] measured after adding [offsetEv] to the slider, for the same frames.
 * Uses the median of per-frame ratios, clamped to 0.5..2. Pairs that are not finite are skipped;
 * with no usable pair the result is 1.0.
 */
fun estimateGain(base: DoubleArray, offset: DoubleArray, offsetEv: Double): Double {
    require(base.size == offset.size) { "paired measurements differ in length" }
    require(offsetEv != 0.0) { "offset must not be zero" }
    val ratios = base.indices
        .map { (offset[it] - base[it]) / offsetEv }
        .filter { it.isFinite() }
        .sorted()
    if (ratios.isEmpty()) return 1.0
    val m = ratios.size
    val median = if (m % 2 == 1) ratios[m / 2] else (ratios[m / 2 - 1] + ratios[m / 2]) / 2
    return median.coerceIn(GAIN_MIN, GAIN_MAX)
}
