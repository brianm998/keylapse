package io.github.brianm998.keylapse.core

/** A control whose combined value fell outside the engine's range. */
data class Clamp(val control: String, val frame: Int, val requested: Double, val used: Double)

/** Settings for one frame, plus every clamp that was applied. */
data class ResolvedFrame(
    val frame: Int,
    val values: Map<String, SettingValue>,
    val clamps: List<Clamp>,
)

/**
 * Combines the layers for one frame. [ranges] maps control id to the engine's allowed range;
 * controls without an entry are not clamped. Never changes [layers].
 *
 * exposure = interpolate(keyframes, frame) + holyGrail(frame) + deflicker(frame);
 * controls without keyframes use the base value.
 */
fun resolveFrame(
    layers: SettingsLayers,
    frame: Int,
    controls: List<ControlKey>,
    ranges: Map<String, ClosedFloatingPointRange<Double>> = emptyMap(),
    curve: Curve = Curve.MONOTONE_CUBIC,
): ResolvedFrame {
    require(frame >= 1) { "frame numbers start at 1: $frame" }
    val values = LinkedHashMap<String, SettingValue>()
    val clamps = mutableListOf<Clamp>()
    for (control in controls) {
        val kf = layers.keyframes.byControl[control.id]
        var value: SettingValue =
            if (kf != null && kf.frames.isNotEmpty()) kf.valueAt(frame, curve) else layers.base.valueOf(control)
        if (value is SettingValue.Numeric) {
            var sum = value.value
            if (control.id == EXPOSURE_ID) {
                sum += layers.holyGrail.exposureOffset(frame) + layers.deflicker.exposureOffset(frame)
            }
            val range = ranges[control.id]
            val used = if (range != null) sum.coerceIn(range.start, range.endInclusive) else sum
            if (used != sum) clamps += Clamp(control.id, frame, sum, used)
            value = SettingValue.Numeric(used)
        }
        values[control.id] = value
    }
    return ResolvedFrame(frame, values, clamps)
}

/** Resolves frames 1..[frameCount]. */
fun resolveAll(
    layers: SettingsLayers,
    frameCount: Int,
    controls: List<ControlKey>,
    ranges: Map<String, ClosedFloatingPointRange<Double>> = emptyMap(),
    curve: Curve = Curve.MONOTONE_CUBIC,
): List<ResolvedFrame> = (1..frameCount).map { resolveFrame(layers, it, controls, ranges, curve) }
