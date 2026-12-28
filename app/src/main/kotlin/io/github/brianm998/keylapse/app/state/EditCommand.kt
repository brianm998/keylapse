package io.github.brianm998.keylapse.app.state

import io.github.brianm998.keylapse.core.BaseLayer
import io.github.brianm998.keylapse.core.DeflickerLayer
import io.github.brianm998.keylapse.core.deflicker.DeflickerAnalysis
import io.github.brianm998.keylapse.core.deflicker.DeflickerState
import io.github.brianm998.keylapse.core.ControlKey
import io.github.brianm998.keylapse.core.InterpolationKind
import io.github.brianm998.keylapse.core.Keyframe
import io.github.brianm998.keylapse.core.KeyframeLayer
import io.github.brianm998.keylapse.core.Keyframes
import io.github.brianm998.keylapse.core.SettingValue
import io.github.brianm998.keylapse.project.EngineRef
import io.github.brianm998.keylapse.project.Project

/**
 * A user edit as a pure function from project to project.
 *
 * [apply] throws [IllegalArgumentException] when the edit is invalid; the state holder reports it.
 */
sealed interface EditCommand {
    /** Readable name for the history list. */
    val name: String

    /** Edits with the same non-null key in quick succession become one undo step. */
    val mergeKey: String? get() = null

    fun apply(project: Project): Project

    data class ApplyDeflicker(val layer: DeflickerLayer, val analysis: DeflickerAnalysis) : EditCommand {
        override val name = "Run deflicker"
        override fun apply(project: Project) = project.copy(deflicker = layer, analysis = analysis)
    }

    data object ClearDeflicker : EditCommand {
        override val name = "Clear deflicker"
        override fun apply(project: Project) =
            if (project.analysis == null && project.deflicker.offsets.isEmpty()) project
            else project.copy(deflicker = DeflickerLayer(), analysis = null)
    }

    data class AddKeyframe(val control: ControlKey, val frame: Int, val value: SettingValue) : EditCommand {
        override val name get() = "Add ${control.id} keyframe at frame $frame"
        // Adding a keyframe and then dragging its value is one undo step.
        override val mergeKey get() = "keyframe:${control.id}:$frame"

        override fun apply(project: Project): Project = project.editKeyframes(control) { list ->
            requireFrame(project, frame)
            require(list.none { it.frame == frame }) { "frame $frame already has a '${control.id}' keyframe" }
            list + Keyframe(frame, value)
        }
    }

    data class MoveKeyframe(val controlId: String, val from: Int, val to: Int) : EditCommand {
        override val name get() = "Move $controlId keyframe from frame $from to $to"

        override fun apply(project: Project): Project = project.editExisting(controlId) { list ->
            requireFrame(project, to)
            val moved = list.firstOrNull { it.frame == from } ?: error("no '$controlId' keyframe at frame $from")
            require(from == to || list.none { it.frame == to }) { "frame $to already has a '$controlId' keyframe" }
            list.filter { it.frame != from } + moved.copy(frame = to)
        }
    }

    data class ChangeKeyframe(val controlId: String, val frame: Int, val value: SettingValue) : EditCommand {
        override val name get() = "Change $controlId at frame $frame"
        override val mergeKey get() = "keyframe:$controlId:$frame"

        override fun apply(project: Project): Project = project.editExisting(controlId) { list ->
            require(list.any { it.frame == frame }) { "no '$controlId' keyframe at frame $frame" }
            list.map { if (it.frame == frame) it.copy(value = value) else it }
        }
    }

    data class DeleteKeyframe(val controlId: String, val frame: Int) : EditCommand {
        override val name get() = "Delete $controlId keyframe at frame $frame"

        override fun apply(project: Project): Project = project.editExisting(controlId) { list ->
            require(list.any { it.frame == frame }) { "no '$controlId' keyframe at frame $frame" }
            list.filter { it.frame != frame }
        }
    }

    data class ChangeBaseValue(val control: ControlKey, val value: SettingValue) : EditCommand {
        override val name get() = "Change ${control.id}"
        override val mergeKey get() = "base:${control.id}"

        override fun apply(project: Project): Project {
            if (control.kind != InterpolationKind.HOLD) {
                require(value is SettingValue.Numeric) { "control '${control.id}' needs a numeric value" }
            }
            if (control.kind == InterpolationKind.MIRED) {
                require((value as SettingValue.Numeric).value > 0.0) { "temperature must be positive" }
            }
            return project.copy(
                base = BaseLayer(project.base.values + (control.id to value)),
                analysis = project.analysis?.copy(state = DeflickerState.STALE),
            )
        }
    }

    /** The old engine's keyframes stay stored; the new engine starts with its own (possibly empty) set. */
    data class ChangeEngine(val engine: EngineRef) : EditCommand {
        override val name get() = "Change engine to ${engine.id} ${engine.version}"

        override fun apply(project: Project): Project = project.withEngine(engine)
    }
}

private fun requireFrame(project: Project, frame: Int) {
    require(frame in 1..project.frames.size) { "frame $frame is outside 1-${project.frames.size}" }
}

private fun Project.editKeyframes(control: ControlKey, change: (List<Keyframe>) -> List<Keyframe>): Project {
    val layer = keyframes
    val existing = layer.byControl[control.id]
    val list = change(existing?.frames ?: emptyList())
    val others = layer.byControl.values.filter { it.control.id != control.id }
    val updated = if (list.isEmpty()) others else others + Keyframes(existing?.control ?: control, list)
    return withKeyframes(KeyframeLayer(updated))
}

private fun Project.editExisting(controlId: String, change: (List<Keyframe>) -> List<Keyframe>): Project {
    val existing = keyframes.byControl[controlId] ?: throw IllegalArgumentException("no keyframes for '$controlId'")
    return editKeyframes(existing.control, change)
}
