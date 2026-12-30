package io.github.brianm998.keylapse.core

/** Id of the control that holy grail and deflicker offsets apply to. */
const val EXPOSURE_ID = "exposure"

/** The user's own values for controls, used where a control has no keyframes. */
class BaseLayer(values: Map<String, SettingValue> = emptyMap()) {
    val values: Map<String, SettingValue> = values.toMap()

    fun valueOf(control: ControlKey): SettingValue = values[control.id] ?: control.default

    override fun equals(other: Any?) = other is BaseLayer && values == other.values
    override fun hashCode() = values.hashCode()
}

/** The user's keyframes, one list per control id. */
class KeyframeLayer(keyframes: List<Keyframes> = emptyList()) {
    val byControl: Map<String, Keyframes>

    init {
        val ids = keyframes.map { it.control.id }
        require(ids.size == ids.toSet().size) { "two keyframe lists for one control" }
        byControl = keyframes.associateBy { it.control.id }
    }

    override fun equals(other: Any?) = other is KeyframeLayer && byControl == other.byControl
    override fun hashCode() = byControl.hashCode()
}

/** Exposure offset from the holy grail correction. Always zero for now. */
class HolyGrailLayer {
    fun exposureOffset(frame: Int): Double = 0.0
}

/** Exposure offsets measured by deflicker, per 1-based frame. Missing frames are zero. */
class DeflickerLayer(offsets: Map<Int, Double> = emptyMap()) {
    val offsets: Map<Int, Double> = offsets.toMap()

    init {
        for ((frame, v) in this.offsets) {
            require(frame >= 1) { "frame numbers start at 1: $frame" }
            require(v.isFinite()) { "deflicker offset must be finite: $v at frame $frame" }
        }
    }

    fun exposureOffset(frame: Int): Double = offsets[frame] ?: 0.0

    override fun equals(other: Any?) = other is DeflickerLayer && offsets == other.offsets
    override fun hashCode() = offsets.hashCode()
}

/** The four settings layers. They are only combined by [resolveFrame]. */
class SettingsLayers(
    val base: BaseLayer = BaseLayer(),
    val keyframes: KeyframeLayer = KeyframeLayer(),
    val holyGrail: HolyGrailLayer = HolyGrailLayer(),
    val deflicker: DeflickerLayer = DeflickerLayer(),
)
