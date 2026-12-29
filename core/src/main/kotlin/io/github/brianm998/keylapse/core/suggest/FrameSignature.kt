package io.github.brianm998.keylapse.core.suggest

import io.github.brianm998.keylapse.core.deflicker.srgbToLinear
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.ln

/** How far apart two frames look, in stops. */
data class SignatureDifference(
    val brightness: Double,
    /** The larger of the log2(R/G) and log2(B/G) distances; 0 when either frame has no colour evidence. */
    val colour: Double,
)

/**
 * Normalised histograms of one frame, used to compare frames. Pure; built by [measure] from the
 * same input layout as `measureLuminance`.
 *
 * - [luminance]: log2 linear luminance. Bin 0 holds near-black pixels and the last bin holds
 *   clipped pixels, because clipping is a visible change.
 * - [redGreen] and [blueGreen]: log2(R/G) and log2(B/G) without clipped and near-black pixels.
 *   They are null when too few pixels remain: no colour evidence, not a zero difference.
 */
class FrameSignature(
    val luminance: DoubleArray,
    val redGreen: DoubleArray?,
    val blueGreen: DoubleArray?,
) {
    fun differenceTo(other: FrameSignature): SignatureDifference {
        val brightness = emd(luminance, other.luminance, LUM_BIN)
        val rg = if (redGreen != null && other.redGreen != null) emd(redGreen, other.redGreen, COLOUR_BIN) else 0.0
        val bg = if (blueGreen != null && other.blueGreen != null) emd(blueGreen, other.blueGreen, COLOUR_BIN) else 0.0
        return SignatureDifference(brightness, maxOf(rg, bg))
    }

    companion object {
        /** Bin width in stops. */
        const val LUM_BIN = 0.125
        const val COLOUR_BIN = 0.125
        private const val LUM_LO = -13.5
        private const val LUM_INTERIOR = 108
        private const val LUM_BINS = LUM_INTERIOR + 2
        private const val COLOUR_RANGE = 4.0
        private const val COLOUR_BINS = (2 * COLOUR_RANGE / COLOUR_BIN).toInt()
        private val LN2 = ln(2.0)

        /** Pixels at or below this linear luminance are near-black. */
        const val BLACK_LEVEL = 1e-4
        /** A pixel with any sRGB channel at or above this is clipped. */
        const val CLIP_LEVEL = 0.995
        /** Fraction of the frame that must remain for colour evidence. */
        const val MIN_COLOUR_FRACTION = 0.05

        fun measure(rgb: FloatArray, width: Int, height: Int): FrameSignature {
            require(width > 0 && height > 0 && rgb.size >= width * height * 3) { "image size mismatch" }
            val total = width * height
            val lum = DoubleArray(LUM_BINS)
            val rg = DoubleArray(COLOUR_BINS)
            val bg = DoubleArray(COLOUR_BINS)
            var colourPixels = 0
            for (p in 0 until total) {
                val i = p * 3
                val r = rgb[i].toDouble()
                val g = rgb[i + 1].toDouble()
                val b = rgb[i + 2].toDouble()
                if (r >= CLIP_LEVEL || g >= CLIP_LEVEL || b >= CLIP_LEVEL) {
                    lum[LUM_BINS - 1] += 1.0
                    continue
                }
                val lr = srgbToLinear(r)
                val lg = srgbToLinear(g)
                val lb = srgbToLinear(b)
                val y = 0.2126 * lr + 0.7152 * lg + 0.0722 * lb
                if (y <= BLACK_LEVEL) {
                    lum[0] += 1.0
                    continue
                }
                val ev = ln(y) / LN2
                lum[1 + ((ev - LUM_LO) / LUM_BIN).toInt().coerceIn(0, LUM_INTERIOR - 1)] += 1.0
                val gg = lg.coerceAtLeast(1e-6)
                rg[colourBin(ln(lr.coerceAtLeast(1e-6) / gg) / LN2)] += 1.0
                bg[colourBin(ln(lb.coerceAtLeast(1e-6) / gg) / LN2)] += 1.0
                colourPixels++
            }
            val needed = maxOf(1, ceil(total * MIN_COLOUR_FRACTION).toInt())
            val hasColour = colourPixels >= needed
            return FrameSignature(
                normalised(lum, total),
                if (hasColour) normalised(rg, colourPixels) else null,
                if (hasColour) normalised(bg, colourPixels) else null,
            )
        }

        private fun colourBin(v: Double): Int = ((v + COLOUR_RANGE) / COLOUR_BIN).toInt().coerceIn(0, COLOUR_BINS - 1)

        private fun normalised(h: DoubleArray, n: Int): DoubleArray = DoubleArray(h.size) { h[it] / n }

        /** 1-D earth mover's distance between two normalised histograms of equal length. */
        internal fun emd(a: DoubleArray, b: DoubleArray, binWidth: Double): Double {
            var cum = 0.0
            var sum = 0.0
            for (k in a.indices) {
                cum += a[k] - b[k]
                sum += abs(cum)
            }
            return sum * binWidth
        }
    }
}
