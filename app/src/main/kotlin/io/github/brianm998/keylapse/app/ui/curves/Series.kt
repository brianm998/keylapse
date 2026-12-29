package io.github.brianm998.keylapse.app.ui.curves

import io.github.brianm998.keylapse.app.ui.strip.FrameAxis
import io.github.brianm998.keylapse.core.FrameInfo
import io.github.brianm998.keylapse.core.ResolvedFrame
import io.github.brianm998.keylapse.core.SettingValue
import io.github.brianm998.keylapse.core.deflicker.DeflickerAnalysis
import io.github.brianm998.keylapse.core.deflicker.smoothTarget
import kotlin.math.log2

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

    private fun format(v: Double) = "%.1f".format(java.util.Locale.ROOT, v)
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

/** Exposure value at ISO 100 from metadata: log2(N^2 / t) - log2(ISO / 100). NaN when a field is missing. */
internal fun cameraExposure(info: FrameInfo?): Double {
    val t = info?.shutterSeconds?.takeIf { it > 0 }
    val n = info?.aperture?.takeIf { it > 0 }
    val iso = info?.iso?.takeIf { it > 0 }
    return if (t == null || n == null || iso == null) Double.NaN else log2(n * n / t) - log2(iso / 100.0)
}

/** All three lines use the same EV scale. Only the target changes with the draft window. */
internal fun lightCurves(count: Int, previews: Map<Int, Double>, result: DeflickerAnalysis?, window: Int): List<Series> {
    fun samples(map: Map<Int, Double>) = DoubleArray(count) { map[it + 1] ?: Double.NaN }
    val before = samples(result?.before ?: previews)
    val target = if (result?.window == window) samples(result.target) else smoothTarget(before, window)
    val after = samples(result?.after.orEmpty())
    for (i in target.indices) {
        if (before[i].isNaN() && result?.target?.containsKey(i + 1) != true) target[i] = Double.NaN
    }
    val values = sequenceOf(before, target, after).flatMap { it.asSequence() }.filter { it.isFinite() }
    val range = values.minOrNull()?.let { it..values.maxOrNull()!! }
    return listOf(
        Series(LUMINANCE, "Before", " EV", before, scale = range),
        Series("target", "Target", " EV", target, scale = range),
        Series("after", "After", " EV", after, scale = range),
    )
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
    window: Int = 15,
): List<Series> {
    val out = mutableListOf<Series>()
    out += Series(EXPOSURE, "Camera exposure", " EV", DoubleArray(frameCount) { cameraExposure(infos.getOrNull(it)) })
    out += lightCurves(frameCount, luminance, analysis, window)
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
