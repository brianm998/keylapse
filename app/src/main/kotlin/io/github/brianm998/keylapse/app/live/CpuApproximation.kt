package io.github.brianm998.keylapse.app.live

import io.github.brianm998.keylapse.engine.BoostModel
import java.util.stream.IntStream

/** An 8-bit sRGB picture as packed ARGB. Only for approximate display, never for finals. */
internal class Argb(val width: Int, val height: Int, val pixels: IntArray) {
    init { require(pixels.size == width * height) { "pixel count does not match size" } }
}

/** The shader's CPU twin, for offscreen tests and machines without a usable GPU. */
internal object CpuApproximation {
    private val toLinear = FloatArray(256) { i ->
        val c = i / 255.0
        (if (c <= 0.04045) c / 12.92 else Math.pow((c + 0.055) / 1.055, 2.4)).toFloat()
    }
    private const val STEPS = 4096
    private val toSrgb = IntArray(STEPS + 1) { i ->
        val c = i / STEPS.toDouble()
        val v = if (c <= 0.0031308) c * 12.92 else 1.055 * Math.pow(c, 1 / 2.4) - 0.055
        Math.round(v * 255).toInt().coerceIn(0, 255)
    }

    /**
     * A new picture; [source] is never changed. Without [boost] the result is the plain gains, clipped per channel.
     * With it the gains are applied in linear light without clipping, then the boost, and only then the result is
     * clipped and encoded, so colours that the gains push past white are still boosted from their real value.
     */
    fun apply(source: Argb, gains: FloatArray, boost: BoostModel? = null): Argb {
        require(gains.size == 3) { "three gains expected" }
        if (boost != null) return applyBoosted(source, gains, boost)
        val out = IntArray(source.pixels.size)
        val rows = source.height
        val w = source.width
        IntStream.range(0, rows).parallel().forEach { y ->
            for (x in y * w until (y + 1) * w) {
                val p = source.pixels[x]
                val r = toSrgb[((toLinear[(p shr 16) and 255] * gains[0]).coerceIn(0f, 1f) * STEPS + 0.5f).toInt()]
                val g = toSrgb[((toLinear[(p shr 8) and 255] * gains[1]).coerceIn(0f, 1f) * STEPS + 0.5f).toInt()]
                val b = toSrgb[((toLinear[p and 255] * gains[2]).coerceIn(0f, 1f) * STEPS + 0.5f).toInt()]
                out[x] = (p and (0xFF shl 24)) or (r shl 16) or (g shl 8) or b
            }
        }
        return Argb(w, source.height, out)
    }

    private fun applyBoosted(source: Argb, gains: FloatArray, boost: BoostModel): Argb {
        val sat = boost.saturation.toFloat()
        val vib = boost.vibrance.toFloat()
        val out = IntArray(source.pixels.size)
        val w = source.width
        IntStream.range(0, source.height).parallel().forEach { y ->
            for (x in y * w until (y + 1) * w) {
                val p = source.pixels[x]
                val r = toLinear[(p shr 16) and 255] * gains[0]
                val g = toLinear[(p shr 8) and 255] * gains[1]
                val b = toLinear[p and 255] * gains[2]
                val k = boostFactor(r, g, b, sat, vib)
                val l = LUMA_R * r + LUMA_G * g + LUMA_B * b
                out[x] = (p and (0xFF shl 24)) or (encode(l + (r - l) * k) shl 16) or
                    (encode(l + (g - l) * k) shl 8) or encode(l + (b - l) * k)
            }
        }
        return Argb(w, source.height, out)
    }

    /** The chroma factor of one linear colour: saturation for all, vibrance more for weakly coloured ones. */
    internal fun boostFactor(r: Float, g: Float, b: Float, sat: Float, vib: Float): Float {
        val hi = maxOf(r, g, b)
        val lo = minOf(r, g, b)
        val chroma = if (hi > 0f) ((hi - lo) / hi).coerceIn(0f, 1f) else 0f
        return (1f + sat) * (1f + vib * (1f - chroma))
    }

    private fun encode(linear: Float): Int = toSrgb[(linear.coerceIn(0f, 1f) * STEPS + 0.5f).toInt()]

    internal const val LUMA_R = 0.2126f
    internal const val LUMA_G = 0.7152f
    internal const val LUMA_B = 0.0722f
}
