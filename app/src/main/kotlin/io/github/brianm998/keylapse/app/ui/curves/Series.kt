package io.github.brianm998.keylapse.app.ui.curves

import io.github.brianm998.keylapse.app.ui.strip.FrameAxis
import io.github.brianm998.keylapse.core.FrameInfo
import io.github.brianm998.keylapse.core.ResolvedFrame
import io.github.brianm998.keylapse.core.SettingValue
import java.awt.image.BufferedImage
import java.nio.file.Path
import javax.imageio.ImageIO
import kotlin.math.log2
import kotlin.math.pow

/** How a line is drawn besides its colour, so lines stay apart without colour. */
internal enum class Dash { SOLID, DASHED, DOTTED, DASH_DOT }

/** One curve over frames 1..n. [values] holds NaN where nothing is known: those frames leave a gap. */
internal class Series(
    val id: String,
    val label: String,
    val unit: String,
    val values: DoubleArray,
    val keyframes: Set<Int> = emptySet(),
) {
    val min: Double = values.filter { !it.isNaN() }.minOrNull() ?: Double.NaN
    val max: Double = values.filter { !it.isNaN() }.maxOrNull() ?: Double.NaN
    val hasData get() = !min.isNaN()

    /** 0 at the bottom, 1 at the top; a flat series sits in the middle. NaN for gaps. */
    fun unit(frame: Int): Double {
        val v = values[frame - 1]
        if (v.isNaN()) return Double.NaN
        return if (max > min) (v - min) / (max - min) else 0.5
    }

    fun scaleText(): String = if (!hasData) "no data" else "${format(min)} to ${format(max)}$unit"

    private fun format(v: Double) = "%.1f".format(java.util.Locale.ROOT, v)
}

/** A point of a curve: [x] in pixels from the strip's left edge, [y] from 0 (bottom) to 1 (top). */
internal data class CurvePoint(val frame: Int, val x: Float, val y: Float)

/** The visible runs of [series]. A run ends at every gap, so no line is drawn across frames without a value. */
internal fun Series.runs(axis: FrameAxis, widthPx: Float): List<List<CurvePoint>> {
    val last = axis.frameAt(widthPx + axis.pitchPx)
    val first = (axis.first - 1).coerceAtLeast(1)
    val out = mutableListOf<List<CurvePoint>>()
    var run = mutableListOf<CurvePoint>()
    for (frame in first..minOf(last + 1, values.size)) {
        val y = unit(frame)
        if (y.isNaN()) {
            if (run.isNotEmpty()) out += run
            run = mutableListOf()
        } else run += CurvePoint(frame, axis.center(frame), y.toFloat())
    }
    if (run.isNotEmpty()) out += run
    return out
}

/** Exposure value at ISO 100 from metadata: log2(N^2 / t) - log2(ISO / 100). NaN when a field is missing. */
internal fun cameraExposure(info: FrameInfo?): Double {
    val t = info?.shutterSeconds?.takeIf { it > 0 }
    val n = info?.aperture?.takeIf { it > 0 }
    val iso = info?.iso?.takeIf { it > 0 }
    return if (t == null || n == null || iso == null) Double.NaN else log2(n * n / t) - log2(iso / 100.0)
}

/** Replaced in Milestone 4 by the robust measurement. */
internal fun interface LuminanceMeter {
    /** Log2 of the preview's luminance, or null when the file cannot be read. */
    fun measure(preview: Path): Double?
}

/** The mean of linear Rec. 709 luminance of a cached 8-bit preview, in log2. Only for display. */
internal object MeanLuminance : LuminanceMeter {
    private val linear = DoubleArray(256) { v ->
        val c = v / 255.0
        if (c <= 0.04045) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)
    }

    override fun measure(preview: Path): Double? = try {
        ImageIO.read(preview.toFile())?.let(::meanLog2)
    } catch (_: java.io.IOException) {
        null
    }

    fun meanLog2(image: BufferedImage): Double {
        val step = maxOf(1, maxOf(image.width, image.height) / 256)
        var sum = 0.0
        var n = 0
        for (y in 0 until image.height step step) for (x in 0 until image.width step step) {
            val rgb = image.getRGB(x, y)
            sum += 0.2126 * linear[rgb shr 16 and 255] + 0.7152 * linear[rgb shr 8 and 255] + 0.0722 * linear[rgb and 255]
            n++
        }
        return log2(maxOf(sum / maxOf(n, 1), 1e-6))
    }
}

/** Series for [frameCount] frames; [luminance] maps the frames that have a measured preview. */
internal fun curveSeries(
    frameCount: Int,
    infos: List<FrameInfo?>,
    luminance: Map<Int, Double>,
    resolved: List<ResolvedFrame>,
    labels: Map<String, String>,
    keyframes: Map<String, Set<Int>>,
): List<Series> {
    val out = mutableListOf<Series>()
    out += Series(EXPOSURE, "Camera exposure", " EV", DoubleArray(frameCount) { cameraExposure(infos.getOrNull(it)) })
    out += Series(LUMINANCE, "Luminance", " EV", DoubleArray(frameCount) { luminance[it + 1] ?: Double.NaN })
    for ((id, label) in labels) {
        val values = DoubleArray(frameCount) { i ->
            (resolved.getOrNull(i)?.values?.get(id) as? SettingValue.Numeric)?.value ?: Double.NaN
        }
        out += Series("setting:$id", label, "", values, keyframes[id].orEmpty())
    }
    return out
}

internal const val EXPOSURE = "camera-exposure"
internal const val LUMINANCE = "luminance"
