package io.github.brianm998.keylapse.app.ui.right

import io.github.brianm998.keylapse.app.state.EditCommand
import io.github.brianm998.keylapse.core.Clamp
import io.github.brianm998.keylapse.core.ControlKey
import io.github.brianm998.keylapse.core.SettingValue
import io.github.brianm998.keylapse.core.SettingsLayers
import io.github.brianm998.keylapse.core.resolveFrame
import io.github.brianm998.keylapse.core.valueAt
import io.github.brianm998.keylapse.engine.ControlSpec
import io.github.brianm998.keylapse.project.Project
import kotlin.math.abs
import kotlin.math.roundToLong

/** Name of the group for controls whose spec names none. */
const val DEFAULT_GROUP = "Controls"

/** A collapsible group of sliders. */
data class ControlGroup(val name: String, val controls: List<ControlSpec>)

/** Groups [specs] by their group name, in the order the engine lists them. Nothing is dropped. */
fun groupControls(specs: List<ControlSpec>): List<ControlGroup> =
    specs.groupBy { it.group?.takeIf(String::isNotBlank) ?: DEFAULT_GROUP }.map { (name, list) -> ControlGroup(name, list) }

/** What one slider shows for the current frame. */
data class SliderState(
    val spec: ControlSpec,
    /** The value at the frame: the keyframe's own, or interpolated between keyframes, or the base value. */
    val value: Double,
    val isKeyframe: Boolean,
    val hasKeyframes: Boolean,
    val previousKeyframe: Int?,
    val nextKeyframe: Int?,
    /** Set when the combined value went outside the engine's range. */
    val clamp: Clamp?,
) {
    val isDefault: Boolean get() = abs(value - spec.default) < 1e-9

    /** Words for the clamp marker, with both numbers. */
    val clampText: String? get() = clamp?.let { "Clamped: requested ${format(it.requested)}, used ${format(it.used)}" }

    val keyframeText: String get() = when {
        isKeyframe -> "Keyframe at this frame"
        hasKeyframes -> "Interpolated between keyframes"
        else -> "No keyframes"
    }
}

fun format(v: Double): String {
    val r = (v * 1000).roundToLong() / 1000.0
    return if (r == r.toLong().toDouble()) r.toLong().toString() else r.toString()
}

/** The panel's view of a project at one frame, and the edits its controls ask for. Pure: no state, no Compose. */
class ControlsModel(
    private val project: Project,
    specs: List<ControlSpec>,
    val frame: Int,
    val selectedCount: Int = 1,
) {
    val groups: List<ControlGroup> = groupControls(specs)
    private val all = specs
    private val keys = specs.associateWith { key(it) }
    private val resolved = resolveFrame(
        SettingsLayers(project.base, project.keyframes, deflicker = project.deflicker),
        frame,
        keys.values.toList(),
        specs.associate { it.cliName to (it.min..it.max) },
    )

    /** Says which frame the sliders edit. Always the current frame, whatever is selected. */
    val editNote: String = if (selectedCount > 1) {
        "Editing frame $frame only ($selectedCount frames selected)"
    } else {
        "Editing frame $frame"
    }

    fun state(spec: ControlSpec): SliderState {
        val key = keys.getValue(spec)
        val kf = project.keyframes.byControl[key.id]?.frames.orEmpty()
        val base = (project.base.valueOf(key) as? SettingValue.Numeric)?.value ?: spec.default
        val value = if (kf.isEmpty()) base else (project.keyframes.byControl.getValue(key.id).valueAt(frame) as SettingValue.Numeric).value
        return SliderState(
            spec, value,
            isKeyframe = kf.any { it.frame == frame },
            hasKeyframes = kf.isNotEmpty(),
            previousKeyframe = kf.lastOrNull { it.frame < frame }?.frame,
            nextKeyframe = kf.firstOrNull { it.frame > frame }?.frame,
            clamp = resolved.clamps.firstOrNull { it.control == key.id },
        )
    }

    /** Sets the control at the current frame: edits a keyframe that is here, else adds one. */
    fun setValue(spec: ControlSpec, requested: Double): EditCommand {
        val key = keys.getValue(spec)
        val v = if (!requested.isFinite()) spec.default else if (spec.kind() == Kind.POSITIVE && requested <= 0.0) spec.min else requested
        val value = SettingValue.Numeric(v)
        val here = project.keyframes.byControl[key.id]?.frames.orEmpty().any { it.frame == frame }
        return if (here) EditCommand.ChangeKeyframe(key.id, frame, value) else EditCommand.AddKeyframe(key, frame, value)
    }

    fun reset(spec: ControlSpec): EditCommand = setValue(spec, spec.default)

    /** The keyframe indicator: delete the keyframe here, or add one that keeps the value the frame has now. */
    fun toggleKeyframe(spec: ControlSpec): EditCommand {
        val key = keys.getValue(spec)
        val s = state(spec)
        return if (s.isKeyframe) EditCommand.DeleteKeyframe(key.id, frame)
        else EditCommand.AddKeyframe(key, frame, SettingValue.Numeric(s.value))
    }

    /** The slider position for [raw], snapped to the control's step and range. */
    fun snap(spec: ControlSpec, raw: Double): Double {
        val steps = ((raw - spec.min) / spec.step).roundToLong()
        return (spec.min + steps * spec.step).coerceIn(spec.min, spec.max).let { (it * 1e6).roundToLong() / 1e6 }
    }

    private enum class Kind { ANY, POSITIVE }

    private fun ControlSpec.kind() = if (interpolation == io.github.brianm998.keylapse.core.InterpolationKind.MIRED) Kind.POSITIVE else Kind.ANY

    companion object {
        /**
         * The value after [steps] steps of the control from [shown] (negative steps go down), kept inside the range and
         * free of floating-point noise; null when it equals [shown], so nothing is written at a limit. [shown] is not
         * snapped to the grid first, so an interpolated value moves by exactly [steps] steps.
         */
        fun stepped(spec: ControlSpec, shown: Double, steps: Int): Double? {
            val result = (shown + steps * spec.step).coerceIn(spec.min, spec.max).let { (it * 1e6).roundToLong() / 1e6 }
            return result.takeIf { abs(it - shown) >= 1e-9 }
        }

        fun key(spec: ControlSpec) = ControlKey(spec.cliName, spec.interpolation, SettingValue.Numeric(spec.default))
    }
}
