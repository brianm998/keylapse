package io.github.brianm998.keylapse.engine

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.pow

/**
 * The arithmetic behind fitting [LinearGainApproximation] to real renders (`scripts/real-checks.sh --gain-fit`).
 * Pictures are linear RGB triples in 0..1; no I/O here.
 */
object GainFitter {
    /** Samples at or below this (linear) are too dark to give a trustworthy ratio. */
    const val NEAR_BLACK = 0.004f

    /** Samples at or above this (linear) are clipped, in either picture. */
    const val CLIPPED = 0.98f

    fun srgbToLinear(v: Double): Double = if (v <= 0.04045) v / 12.92 else ((v + 0.055) / 1.055).pow(2.4)

    fun linearToSrgb(v: Double): Double {
        val c = v.coerceIn(0.0, 1.0)
        return if (c <= 0.0031308) c * 12.92 else 1.055 * c.pow(1 / 2.4) - 0.055
    }

    /**
     * The median natural-log ratio after / before of each channel, over pixels where every channel of both pictures is
     * neither clipped nor near black. Null when fewer than [minPixels] pixels qualify.
     */
    fun logGains(before: FloatArray, after: FloatArray, minPixels: Int = 1000): DoubleArray? {
        require(before.size == after.size && before.size % 3 == 0) { "The pictures differ in size." }
        val ratios = Array(3) { DoubleArray(before.size / 3) }
        var n = 0
        for (p in 0 until before.size / 3) {
            var usable = true
            for (c in 0..2) {
                val a = before[p * 3 + c]
                val b = after[p * 3 + c]
                if (a <= NEAR_BLACK || b <= NEAR_BLACK || a >= CLIPPED || b >= CLIPPED) { usable = false; break }
            }
            if (!usable) continue
            for (c in 0..2) ratios[c][n] = ln(after[p * 3 + c].toDouble() / before[p * 3 + c])
            n++
        }
        if (n < minPixels) return null
        return DoubleArray(3) { c -> ratios[c].copyOf(n).also { it.sort() }.let { if (n % 2 == 1) it[n / 2] else (it[n / 2 - 1] + it[n / 2]) / 2 } }
    }

    /** The least-squares slope of y through the origin: the k of y = k x. Zero when every x is zero. */
    fun slopeThroughOrigin(x: DoubleArray, y: DoubleArray): Double {
        require(x.size == y.size) { "x and y differ in length." }
        var xy = 0.0
        var xx = 0.0
        for (i in x.indices) { xy += x[i] * y[i]; xx += x[i] * x[i] }
        return if (xx == 0.0) 0.0 else xy / xx
    }

    /**
     * Mean absolute difference, on a scale of 255 after the sRGB curve, between [target] and [source] with [gains] applied
     * (null: left unchanged). All samples count, including clipped and dark ones.
     */
    fun meanError(source: FloatArray, target: FloatArray, gains: FloatArray? = null): Double {
        require(source.size == target.size && source.size % 3 == 0) { "The pictures differ in size." }
        if (source.isEmpty()) return 0.0
        var sum = 0.0
        for (i in source.indices) {
            val g = gains?.get(i % 3) ?: 1f
            val estimate = linearToSrgb((source[i] * g).toDouble())
            sum += abs(estimate - linearToSrgb(target[i].toDouble()))
        }
        return sum / source.size * 255.0
    }

    /** exp of each [logGains] entry. */
    fun toGains(logGains: DoubleArray): FloatArray = FloatArray(logGains.size) { exp(logGains[it]).toFloat() }
}
