package io.github.brianm998.keylapse.app.ui.curves

import io.github.brianm998.keylapse.app.ui.strip.FrameAxis
import io.github.brianm998.keylapse.core.DeflickerLayer
import io.github.brianm998.keylapse.core.FrameInfo
import io.github.brianm998.keylapse.core.ResolvedFrame
import io.github.brianm998.keylapse.core.SettingValue
import io.github.brianm998.keylapse.core.deflicker.DeflickerAnalysis
import io.github.brianm998.keylapse.core.deflicker.Smoothing
import io.github.brianm998.keylapse.core.suggest.cameraExposure

/** How a line is drawn besides its colour, so lines stay apart without colour. */
internal enum class Dash { SOLID, DASHED, DOTTED, DASH_DOT }

/** One curve over frames 1..n. [values] holds NaN where nothing is known: those frames leave a gap. */
internal class Series(
    val id: String,
    val label: String,
    val unit: String,
    val values: DoubleArray,
    val keyframes: Set<Int> = emptySet(),
    scale: ClosedFloatingPointRange<Double>? = null,
    private val decimals: Int = 1,
) {
    val min: Double = scale?.start ?: values.filter { !it.isNaN() }.minOrNull() ?: Double.NaN
    val max: Double = scale?.endInclusive ?: values.filter { !it.isNaN() }.maxOrNull() ?: Double.NaN
    val hasData = values.any { it.isFinite() }

    /** 0 at the bottom, 1 at the top; a flat series sits in the middle. NaN for gaps. */
    fun unit(frame: Int): Double {
        val v = values[frame - 1]
        if (v.isNaN()) return Double.NaN
        return if (max > min) (v - min) / (max - min) else 0.5
    }

    fun scaleText(): String = if (!hasData) "no data" else "${format(min)} to ${format(max)}$unit"

    /** Like [unit] for any value, for a reference line such as 0 EV. */
    fun unitOf(v: Double): Double = if (max > min) (v - min) / (max - min) else 0.5

    private fun format(v: Double) = "%.${decimals}f".format(java.util.Locale.ROOT, v)
}

/** A point of a curve: [x] in pixels from the strip's left edge, [y] from 0 (bottom) to 1 (top). */
internal data class CurvePoint(val frame: Int, val x: Float, val y: Float)

/** The visible runs of [series]. A run ends at every gap, so no line is drawn across frames without a value. */
internal fun Series.runs(axis: FrameAxis, widthPx: Float): List<List<CurvePoint>> {
    val last = axis.positionAt(widthPx + axis.pitchPx)
    val first = (axis.first - 2).coerceAtLeast(0)
    val out = mutableListOf<List<CurvePoint>>()
    var run = mutableListOf<CurvePoint>()
    for (position in first..minOf(last + 1, axis.shown.size - 1)) {
        val frame = axis.shown.frameAt(position)
        val y = if (frame <= values.size) unit(frame) else Double.NaN
        if (y.isNaN()) {
            if (run.isNotEmpty()) out += run
            run = mutableListOf()
        } else run += CurvePoint(frame, axis.centerOfPosition(position), y.toFloat())
    }
    if (run.isNotEmpty()) out += run
    return out
}

/** All three lines use the same EV scale. Only the target changes with the draft smoothing, computed by the same function as the run. */
internal fun lightCurves(
    count: Int,
    previews: Map<Int, Double>,
    result: DeflickerAnalysis?,
    smoothing: Smoothing,
    hasOffsets: Boolean = false,
): List<Series> {
    fun samples(map: Map<Int, Double>) = DoubleArray(count) { map[it + 1] ?: Double.NaN }
    // Without an analysis there is nothing measured to aim at: one brightness line, no Target and no After.
    if (result == null) {
        val brightness = samples(previews)
        return listOf(Series(LUMINANCE, "Brightness", " EV", brightness))
    }
    val before = samples(result.before)
    val target = if (result.smoothing == smoothing) samples(result.target) else smoothing.target(before)
    val after = samples(result.after)
    for (i in target.indices) {
        if (before[i].isNaN() && !result.target.containsKey(i + 1)) target[i] = Double.NaN
    }
    val values = sequenceOf(before, target, after).flatMap { it.asSequence() }.filter { it.isFinite() }
    val range = values.minOrNull()?.let { it..values.maxOrNull()!! }
    return listOf(
        Series(LUMINANCE, "Before", " EV", before, scale = range),
        Series("target", "Target", " EV", target, scale = range),
        Series("after", "After", " EV", after, scale = range),
    )
}

/** The legend note for the state of deflicker, or null when an analysis is present. */
internal fun deflickerNote(result: DeflickerAnalysis?, hasOffsets: Boolean): String? = when {
    result != null -> null
    hasOffsets -> "Deflicker applied, no measurements saved"
    else -> "Deflicker not run"
}

/** Series for [frameCount] frames; [luminance] maps the frames that have a measured preview. */
internal fun curveSeries(
    frameCount: Int,
    infos: List<FrameInfo?>,
    luminance: Map<Int, Double>,
    resolved: List<ResolvedFrame>,
    labels: Map<String, String>,
    keyframes: Map<String, Set<Int>>,
    analysis: DeflickerAnalysis? = null,
    smoothing: Smoothing = Smoothing.DEFAULT,
    deflicker: DeflickerLayer = DeflickerLayer(),
): List<Series> {
    val out = mutableListOf<Series>()
    out += Series(EXPOSURE, "Camera exposure", " EV", DoubleArray(frameCount) { cameraExposure(infos.getOrNull(it)) })
    out += lightCurves(frameCount, luminance, analysis, smoothing, deflicker.offsets.isNotEmpty())
    for ((id, label) in labels) {
        val values = DoubleArray(frameCount) { i ->
            (resolved.getOrNull(i)?.values?.get(id) as? SettingValue.Numeric)?.value ?: Double.NaN
        }
        out += Series("setting:$id", label, "", values, keyframes[id].orEmpty())
    }
    if (deflicker.offsets.isNotEmpty()) out += deflickerAmount(frameCount, deflicker)
    return out
}

/**
 * The saved deflicker offsets in slider EV (what the export uses), 0 for a frame without one. It has its own scale,
 * because it is a difference and not a brightness; the scale always includes 0. Two decimals: corrections are often under 0.1 EV.
 */
internal fun deflickerAmount(frameCount: Int, layer: DeflickerLayer): Series {
    val values = DoubleArray(frameCount) { layer.exposureOffset(it + 1) }
    var lo = minOf(0.0, values.minOrNull() ?: 0.0)
    var hi = maxOf(0.0, values.maxOrNull() ?: 0.0)
    if (hi == lo) { lo = -0.1; hi = 0.1 }
    return Series(DEFLICKER_AMOUNT, "Deflicker amount", " EV", values, scale = lo..hi, decimals = 2)
}

internal const val DEFLICKER_AMOUNT = "deflicker-amount"
internal const val EXPOSURE = "camera-exposure"
internal const val LUMINANCE = "luminance"

/** A keyframe marker of a series: its slider's control id and frame. */
internal data class KeyframeHit(val controlId: String, val frame: Int)

internal const val SETTING_PREFIX = "setting:"
internal const val KEYFRAME_HIT_PX = 8f
private const val CURVE_PAD = 6f

/**
 * The keyframe marker nearest to ([x], [y]) within [tolerance] pixels among [shown] series only
 * (the ones drawn); on equal distance the series drawn last, the topmost, wins.
 */
internal fun hitKeyframe(shown: List<Series>, axis: FrameAxis, heightPx: Float, x: Float, y: Float, tolerance: Float = KEYFRAME_HIT_PX): KeyframeHit? {
    val h = heightPx - 2 * CURVE_PAD
    var best: KeyframeHit? = null
    var bestDistance = Float.MAX_VALUE
    for (s in shown) {
        if (!s.id.startsWith(SETTING_PREFIX)) continue
        for (frame in s.keyframes) {
            val v = s.unit(frame)
            if (v.isNaN()) continue
            val dx = axis.center(frame) - x
            val dy = CURVE_PAD + h * (1f - v.toFloat()) - y
            val d = kotlin.math.sqrt(dx * dx + dy * dy)
            if (d <= tolerance && d <= bestDistance) {
                best = KeyframeHit(s.id.removePrefix(SETTING_PREFIX), frame)
                bestDistance = d
            }
        }
    }
    return best
}
