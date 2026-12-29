package io.github.brianm998.keylapse.app.ui.grid

import androidx.compose.runtime.Composable
import androidx.compose.foundation.layout.RowScope
import io.github.brianm998.keylapse.app.theme.KeylapseColors
import io.github.brianm998.keylapse.app.thumbs.Mark
import io.github.brianm998.keylapse.app.ui.right.ControlsModel
import io.github.brianm998.keylapse.app.ui.right.format
import io.github.brianm998.keylapse.app.ui.shell.Label
import io.github.brianm998.keylapse.core.SettingValue
import io.github.brianm998.keylapse.core.SettingsLayers
import io.github.brianm998.keylapse.core.resolveFrame
import io.github.brianm998.keylapse.engine.ControlSpec
import io.github.brianm998.keylapse.engine.SharedControl
import io.github.brianm998.keylapse.project.Project
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.min

/** Narrowest a photo gets, in dp. Below this the view scrolls instead. */
internal const val MIN_PHOTO_WIDTH = 220f

/** How the photos sit in the window: [columns] across, each [width] by [height] (same units as the input). */
internal data class KeyframesLayout(val columns: Int, val width: Float, val height: Float, val scrolls: Boolean) {
    fun rows(count: Int) = if (count == 0) 0 else (count + columns - 1) / columns
}

/**
 * Photos of aspect ratio [aspect] (width / height), [count] of them in an area of [width] by [height]: the
 * largest size at which all fit without scrolling. If that is narrower than [minWidth], photos are at least
 * [minWidth] wide and [scrolls] is set when the rows are taller than the area.
 */
internal fun keyframesLayout(count: Int, aspect: Float, width: Float, height: Float, minWidth: Float): KeyframesLayout {
    val ratio = if (aspect.isFinite() && aspect > 0f) aspect else 1.5f
    if (count <= 0 || width <= 0f || height <= 0f) {
        val w = maxOf(minWidth, 1f)
        return KeyframesLayout(1, w, w / ratio, false)
    }
    var best = 1
    var bestWidth = 0f
    for (columns in 1..count) {
        val rows = ceil(count / columns.toDouble()).toInt()
        val w = min(width / columns, height / rows * ratio)
        if (w > bestWidth + 1e-4f) { best = columns; bestWidth = w }
    }
    if (bestWidth >= minWidth) return KeyframesLayout(best, bestWidth, bestWidth / ratio, false)
    val columns = maxOf(1, floor(width / minWidth).toInt())
    val w = min(width / columns, width)
    val rows = ceil(count / columns.toDouble()).toInt()
    return KeyframesLayout(columns, w, w / ratio, rows * (w / ratio) > height + 0.5f)
}

/** Temperature and tint at one frame as the resolver gives them, and whether a keyframe sits on this frame. */
internal data class WhiteBalance(
    val temperature: Double?,
    val tint: Double?,
    val temperatureKeyframe: Boolean,
    val tintKeyframe: Boolean,
)

internal fun whiteBalanceAt(project: Project, controls: List<ControlSpec>, frame: Int): WhiteBalance {
    val temperature = controls.firstOrNull { it.shared == SharedControl.TEMPERATURE }
    val tint = controls.firstOrNull { it.shared == SharedControl.TINT }
    val specs = listOfNotNull(temperature, tint)
    val resolved = resolveFrame(
        SettingsLayers(project.base, project.keyframes, deflicker = project.deflicker),
        frame,
        specs.map { ControlsModel.key(it) },
        specs.associate { it.cliName to (it.min..it.max) },
    )
    fun value(spec: ControlSpec?) = spec?.let { (resolved.values[it.cliName] as? SettingValue.Numeric)?.value }
    fun keyed(spec: ControlSpec?) = spec != null &&
        project.keyframes.byControl[spec.cliName]?.frames.orEmpty().any { it.frame == frame }
    return WhiteBalance(value(temperature), value(tint), keyed(temperature), keyed(tint))
}

@Composable
internal fun RowScope.WhiteBalanceCaption(wb: WhiteBalance) {
    TemperatureCaption(wb)
    TintCaption(wb, "  ")
}

@Composable
internal fun RowScope.TemperatureCaption(wb: WhiteBalance) {
    wb.temperature?.let {
        Label("T ${format(it)}", dim = false)
        if (wb.temperatureKeyframe) Mark("◆", KeylapseColors.Keyframe)
    }
}

@Composable
internal fun RowScope.TintCaption(wb: WhiteBalance, gap: String = "") {
    wb.tint?.let {
        Label("${gap}Tint ${format(it)}", dim = false)
        if (wb.tintKeyframe) Mark("◆", KeylapseColors.Keyframe)
    }
}
