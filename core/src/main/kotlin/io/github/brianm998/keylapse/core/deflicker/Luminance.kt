package io.github.brianm998.keylapse.core.deflicker

import kotlin.math.ln
import kotlin.math.pow

/** A rectangle in pixels: [x, x+width) by [y, y+height). */
data class Area(val x: Int, val y: Int, val width: Int, val height: Int)

/** Result of a luminance measurement: a number, or the reason there is none. */
sealed interface Luminance {
    /** Log2 of linear relative luminance, in EV. */
    data class Value(val ev: Double, val usablePixels: Int) : Luminance

    /** Too few usable pixels; no number is given. */
    data class Insufficient(val usablePixels: Int, val required: Int) : Luminance
}

/** Tunable limits for [measureLuminance]. */
data class LuminanceOptions(
    /** A pixel with any sRGB channel at or above this is clipped and dropped. */
    val clipLevel: Double = 0.995,
    /** A pixel with linear luminance at or below this is near-black and dropped. */
    val blackLevel: Double = 1e-4,
    /** Fraction cut from each end of the sorted values; 0.5 or more gives the median. */
    val trim: Double = 0.1,
    /** Minimum usable pixels, as a fraction of the area. */
    val minFraction: Double = 0.05,
    /** Minimum usable pixels, absolute. */
    val minPixels: Int = 1,
)

fun srgbToLinear(v: Double): Double =
    if (v <= 0.04045) v / 12.92 else ((v + 0.055) / 1.055).pow(2.4)

/**
 * Measures log2 luminance of an interleaved sRGB image (values 0..1, 3 floats per pixel,
 * row-major) inside [area] (default the whole frame). Pure; the input is not changed.
 */
fun measureLuminance(
    rgb: FloatArray,
    width: Int,
    height: Int,
    area: Area? = null,
    options: LuminanceOptions = LuminanceOptions(),
): Luminance {
    require(width > 0 && height > 0 && rgb.size >= width * height * 3) { "image size mismatch" }
    val a = area ?: Area(0, 0, width, height)
    val x0 = a.x.coerceIn(0, width)
    val y0 = a.y.coerceIn(0, height)
    val x1 = (a.x + a.width).coerceIn(x0, width)
    val y1 = (a.y + a.height).coerceIn(y0, height)
    val total = (x1 - x0) * (y1 - y0)
    val values = DoubleArray(total)
    var n = 0
    for (y in y0 until y1) {
        for (x in x0 until x1) {
            val i = (y * width + x) * 3
            val r = rgb[i].toDouble()
            val g = rgb[i + 1].toDouble()
            val b = rgb[i + 2].toDouble()
            if (r >= options.clipLevel || g >= options.clipLevel || b >= options.clipLevel) continue
            val lum = 0.2126 * srgbToLinear(r) + 0.7152 * srgbToLinear(g) + 0.0722 * srgbToLinear(b)
            if (lum <= options.blackLevel) continue
            values[n++] = lum
        }
    }
    val required = maxOf(options.minPixels, 1, kotlin.math.ceil(total * options.minFraction).toInt())
    if (n < required) return Luminance.Insufficient(n, required)
    values.sort(0, n)
    val mean = if (options.trim >= 0.5) {
        if (n % 2 == 1) values[n / 2] else (values[n / 2 - 1] + values[n / 2]) / 2
    } else {
        val cut = (n * options.trim.coerceAtLeast(0.0)).toInt()
        var s = 0.0
        for (k in cut until n - cut) s += values[k]
        s / (n - 2 * cut)
    }
    return Luminance.Value(ln(mean) / ln(2.0), n)
}
