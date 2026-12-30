package io.github.brianm998.keylapse.core

/** A setting value pinned to a 1-based frame position in the sorted sequence. */
data class Keyframe(val frame: Int, val value: SettingValue) {
    init {
        require(frame >= 1) { "frame numbers start at 1: $frame" }
    }
}

/** The keyframes of one control, sorted by frame and validated against the control. */
class Keyframes(val control: ControlKey, keyframes: List<Keyframe>) {
    val frames: List<Keyframe> = keyframes.sortedBy { it.frame }

    init {
        for (i in 1 until frames.size) {
            require(frames[i].frame != frames[i - 1].frame) {
                "duplicate keyframe at frame ${frames[i].frame} for control '${control.id}'"
            }
        }
        if (control.kind != InterpolationKind.HOLD) {
            for (k in frames) {
                require(k.value is SettingValue.Numeric) {
                    "control '${control.id}' needs numeric values; frame ${k.frame} has ${k.value}"
                }
            }
        }
        if (control.kind == InterpolationKind.MIRED) {
            for (k in frames) {
                require((k.value as SettingValue.Numeric).value > 0.0) {
                    "temperature must be positive: ${k.value.let { (it as SettingValue.Numeric).value }} at frame ${k.frame}"
                }
            }
        }
    }

    override fun equals(other: Any?) = other is Keyframes && control == other.control && frames == other.frames
    override fun hashCode() = 31 * control.hashCode() + frames.hashCode()
}
