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
import io.github.brianm998.keylapse.core.valueAt
import io.github.brianm998.keylapse.engine.ControlSpec
import io.github.brianm998.keylapse.engine.SharedControl
import io.github.brianm998.keylapse.engine.WhiteBalanceScale
import io.github.brianm998.keylapse.core.whitebalance.CameraColour
import io.github.brianm998.keylapse.core.whitebalance.WhiteBalanceSetting
import kotlin.math.roundToLong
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
        override fun apply(project: Project) = project.withDeflicker(layer, analysis)
    }

    data object ClearDeflicker : EditCommand {
        override val name = "Clear deflicker"
        override fun apply(project: Project) =
            if (project.analysis == null && project.deflicker.offsets.isEmpty()) project
            else project.withDeflicker(DeflickerLayer(), null)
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

    /** Gives frame [to] a keyframe on every keyed slider, with the value the slider has at frame [from]. */
    data class CopySettings(val from: Int, val to: Int) : EditCommand {
        override val name get() = "Copy settings from frame $from to $to"

        override fun apply(project: Project): Project {
            requireFrame(project, from)
            requireFrame(project, to)
            require(from != to) { "cannot copy settings from frame $from to itself" }
            var changed = false
            val tracks = project.keyframes.byControl.values.map { track ->
                if (track.frames.isEmpty()) return@map track
                val value = track.valueAt(from)
                if (track.frames.any { it.frame == to && it.value == value }) return@map track
                changed = true
                Keyframes(track.control, track.frames.filter { it.frame != to } + Keyframe(to, value))
            }
            return if (changed) project.withKeyframes(KeyframeLayer(tracks)) else project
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
            return project.withBase(BaseLayer(project.base.values + (control.id to value)))
                .withAnalysis(project.analysis?.copy(state = DeflickerState.STALE))
        }
    }

    enum class SuggestMode { ADD, REPLACE }

    /**
     * Applies suggested keyframe frames to the chosen controls as one undo step. Values come from the
     * project before the edit (the curve, or the base value without keyframes; no deflicker offsets).
     * ADD keeps all existing keyframes; REPLACE drops them and samples the old curve at [frames].
     */
    data class ApplySuggestedKeyframes(
        val controls: List<ControlKey>,
        val frames: List<Int>,
        val mode: SuggestMode,
    ) : EditCommand {
        private val count get() = frames.distinct().size
        override val name
            get() = when (mode) {
                SuggestMode.ADD -> "Add $count suggested keyframes"
                SuggestMode.REPLACE -> "Replace keyframes with $count suggested"
            }

        override fun apply(project: Project): Project {
            require(controls.isNotEmpty()) { "no controls were chosen for the suggested keyframes" }
            require(frames.isNotEmpty()) { "there are no suggested frames" }
            frames.forEach { requireFrame(project, it) }
            val wanted = frames.distinct()
            val chosen = controls.distinctBy { it.id }

            val before = project.keyframes
            val updated = LinkedHashMap<String, Keyframes>()
            before.byControl.forEach { (id, kf) -> updated[id] = kf }
            var changed = false
            for (control in chosen) {
                val old = before.byControl[control.id]
                val hasCurve = old != null && old.frames.isNotEmpty()
                fun valueAt(frame: Int): SettingValue =
                    if (hasCurve) old!!.valueAt(frame) else project.base.valueOf(control)
                when (mode) {
                    SuggestMode.ADD -> {
                        val have = old?.frames?.map { it.frame }?.toSet() ?: emptySet()
                        val fresh = wanted.filter { it !in have }
                        if (fresh.isEmpty()) continue
                        updated[control.id] =
                            Keyframes(old?.control ?: control, (old?.frames ?: emptyList()) + fresh.map { Keyframe(it, valueAt(it)) })
                        changed = true
                    }
                    SuggestMode.REPLACE -> {
                        updated[control.id] = Keyframes(old?.control ?: control, wanted.map { Keyframe(it, valueAt(it)) })
                        changed = true
                    }
                }
            }
            if (!changed) return project
            return project.withKeyframes(KeyframeLayer(updated.values.toList()))
        }
    }

    /**
     * Switches to [engine] and gives it keyframes on every frame that has one on any slider of the active engine,
     * as one undo step. [from] and [to] are the controls both engines publish; the shared ones are found through
     * [ControlSpec.shared]. Exposure takes the old engine's value at the frame (its curve, or its base value; no
     * deflicker offsets), limited to the new range.
     *
     * Temperature and tint are converted as a pair when a [conversion] is given: at each frame the old engine's
     * temperature and tint as they are used there (curve, else base value, else default) become the new engine's
     * pair that gives the raw neutral, so the colour looks similar. The result is a starting point and is limited to
     * the new range and rounded to what the engine's file holds (whole kelvin; whole tint where its step is 1 or more).
     * Without a conversion (an engine with no scale) temperature is copied and tint takes the new engine's default.
     * Engine-specific sliders get nothing. The old engine's keyframes are not touched, and every new frame is not reviewed.
     */
    data class RecreateKeyframes(
        val engine: EngineRef,
        val from: List<ControlSpec>,
        val to: List<ControlSpec>,
        val conversion: WhiteBalanceConversion? = null,
    ) : EditCommand {
        override val name get() = "Re-create keyframes for ${engine.id}"

        override fun apply(project: Project): Project {
            require(project.engine.id != engine.id) { "the ${engine.id} engine is already the active one" }
            val frames = keyframeFrames(project.keyframes)
            require(frames.isNotEmpty()) { "the active engine has no keyframes to re-create" }

            fun sourceKey(spec: ControlSpec) = ControlKey(spec.cliName, spec.interpolation, SettingValue.Numeric(spec.default))
            fun oldValue(source: ControlSpec, frame: Int): Double {
                val key = sourceKey(source)
                val curve = project.keyframes.byControl[key.id]?.takeIf { it.frames.isNotEmpty() }
                val value = if (curve != null) curve.valueAt(frame) else project.base.valueOf(key)
                return (value as? SettingValue.Numeric)?.value ?: source.default
            }

            val oldTemperature = from.firstOrNull { it.shared == SharedControl.TEMPERATURE }
            val oldTint = from.firstOrNull { it.shared == SharedControl.TINT }
            val newTemperature = to.firstOrNull { it.shared == SharedControl.TEMPERATURE }
            val newTint = to.firstOrNull { it.shared == SharedControl.TINT }
            val convert = conversion != null && oldTemperature != null && oldTint != null && newTemperature != null && newTint != null
            // The converted pair of each frame, computed once for both sliders.
            val pairs: Map<Int, WhiteBalanceSetting> = if (!convert) emptyMap() else frames.associateWith { frame ->
                val setting = conversion!!.convert(oldValue(oldTemperature!!, frame), oldValue(oldTint!!, frame))
                WhiteBalanceSetting(
                    setting.temperature.roundToLong().toDouble().coerceIn(newTemperature!!.min, newTemperature.max),
                    roundTint(setting.tint, newTint!!).coerceIn(newTint.min, newTint.max),
                )
            }

            val made = SharedControl.entries.mapNotNull { shared ->
                val target = to.firstOrNull { it.shared == shared } ?: return@mapNotNull null
                val key = ControlKey(target.cliName, target.interpolation, SettingValue.Numeric(target.default))
                val source = from.firstOrNull { it.shared == shared }
                Keyframes(
                    key,
                    frames.map { frame ->
                        val value = when {
                            convert && shared == SharedControl.TEMPERATURE -> pairs.getValue(frame).temperature
                            convert && shared == SharedControl.TINT -> pairs.getValue(frame).tint
                            shared == SharedControl.TINT || source == null -> target.default
                            else -> oldValue(source, frame)
                        }
                        Keyframe(frame, SettingValue.Numeric(value.coerceIn(target.min, target.max)))
                    },
                )
            }
            // Every frame of the new engine is "not reviewed yet" until the user looks at it or edits it.
            val layer = KeyframeLayer(made)
            return project.withEngine(engine).withKeyframes(layer).withUnreviewed(keyframeFrames(layer).toSet())
        }

        private fun roundTint(tint: Double, spec: ControlSpec): Double =
            if (spec.step >= 1.0) tint.roundToLong().toDouble() else Math.round(tint * 1000.0) / 1000.0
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

/** The project after a keyframe edit with the other set-up engines brought along, and how many of them changed. */
data class KeyframeSync(val project: Project, val otherEnginesRemoved: Boolean)

/** True for the edits that can add, move or remove keyframe frames of the active engine. */
fun EditCommand.changesKeyframeFrames(): Boolean = when (this) {
    is EditCommand.AddKeyframe, is EditCommand.MoveKeyframe, is EditCommand.DeleteKeyframe,
    is EditCommand.ApplySuggestedKeyframes, is EditCommand.CopySettings -> true
    else -> false
}

/**
 * Keeps every set-up engine on the same keyframe frames. Compares the active engine's keyframe frames in [before]
 * and [after] and updates the other set-up engines of [after] to match:
 * - A frame that appears gets a keyframe on each slider that already has keyframes there, with the value its
 *   curve had in [before]. Values are taken before anything is removed.
 * - A frame that disappears loses all its keyframes there.
 * - A move of one frame to a new one (with [command] a move) carries the keyframes with their values.
 * Changing a value, or keying another slider on a frame that is already a keyframe frame, changes nothing else.
 */
fun syncKeyframeFrames(before: Project, after: Project, command: EditCommand): KeyframeSync {
    val old = keyframeFrames(before.keyframes).toSet()
    val new = keyframeFrames(after.keyframes).toSet()
    val appeared = new - old
    val gone = old - new
    // An engine that was not set up before is being set up by hand; the others are not changed for it.
    if ((appeared.isEmpty() && gone.isEmpty()) || old.isEmpty()) return KeyframeSync(after, false)
    val move = frameMove(command, appeared, gone)
    val moveFrom = move?.first
    val moveTo = move?.second
    var removed = false
    var engines = after.engines
    for ((id, record) in before.engines) {
        if (id == before.engine.id || !record.isSetUp) continue
        val tracks = record.keyframes.byControl.values.filter { it.frames.isNotEmpty() }.map { track ->
            val keep = track.frames.filter { it.frame !in gone }
            val next = when {
                moveFrom != null && moveTo != null ->
                    track.frames.map { if (it.frame == moveFrom) it.copy(frame = moveTo) else it }
                else -> keep + appeared.filter { f -> track.frames.none { it.frame == f } }
                    .map { Keyframe(it, track.valueAt(it)) }
            }
            if (next.size < track.frames.size) removed = true
            Keyframes(track.control, next)
        }.filter { it.frames.isNotEmpty() }
        val layer = KeyframeLayer(tracks)
        // Marks follow a moved frame and go with a deleted one; a frame added here is new to this engine's user.
        val frames = keyframeFrames(layer).toSet()
        val marks = (if (move != null) record.unreviewed.map { if (it == moveFrom) moveTo!! else it }.toSet()
        else record.unreviewed - gone + appeared).filter { it in frames }.toSet()
        engines = engines + (id to record.copy(
            keyframes = layer,
            unreviewed = marks,
            analysis = record.analysis?.copy(state = DeflickerState.STALE),
        ))
    }
    return KeyframeSync(after.copy(engines = engines), removed)
}

/** The frame a [command] moved and where it went, when it moved exactly one frame to a new one; else null. */
private fun frameMove(command: EditCommand, appeared: Set<Int>, gone: Set<Int>): Pair<Int, Int>? {
    val move = command as? EditCommand.MoveKeyframe ?: return null
    return if (move.from in gone && move.to in appeared && appeared.size == 1 && gone.size == 1) move.from to move.to else null
}

/**
 * Keeps the active engine's "not reviewed yet" frames right after an edit: they follow a moved frame, go with a
 * deleted one, and an edited frame is reviewed. Edits that switch engine are not handled here ([EditCommand.RecreateKeyframes]
 * sets its own marks). The other engines' marks are kept by [syncKeyframeFrames].
 */
fun trackReviews(before: Project, after: Project, command: EditCommand): Project {
    if (before.engine.id != after.engine.id) return after
    val marks = after.unreviewed
    if (marks.isEmpty()) return after
    val old = keyframeFrames(before.keyframes).toSet()
    val new = keyframeFrames(after.keyframes).toSet()
    // The mark goes along when the move takes the last keyframe off a frame (moving one slider at a time ends that way).
    val move = (command as? EditCommand.MoveKeyframe)?.takeIf { it.from in old - new && it.to in new }
    val moved = if (move == null) marks else marks.map { if (it == move.from) move.to else it }.toSet()
    val edited: Set<Int> = when (command) {
        is EditCommand.ChangeKeyframe -> setOf(command.frame)
        is EditCommand.AddKeyframe -> setOf(command.frame)
        is EditCommand.ApplySuggestedKeyframes -> command.frames.toSet()
        is EditCommand.CopySettings -> setOf(command.to)
        else -> emptySet()
    }
    val next = (moved - edited).filter { it in new }.toSet()
    return if (next == marks) after else after.withUnreviewed(next)
}

/**
 * How to express one engine's temperature and tint in another's: through the camera's neutral. Pure; the scales and
 * the camera colour are looked up before the edit is made.
 */
data class WhiteBalanceConversion(val from: WhiteBalanceScale, val to: WhiteBalanceScale, val camera: CameraColour) {
    fun convert(temperature: Double, tint: Double): WhiteBalanceSetting =
        to.fromNeutral(from.toNeutral(temperature, tint, camera), camera)
}
