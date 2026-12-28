package io.github.brianm998.keylapse.engine

import io.github.brianm998.keylapse.core.InterpolationKind

/** The only controls every engine must map: the ones a time-lapse ramps most. */
enum class SharedControl { EXPOSURE, TEMPERATURE, TINT }

/** One slider an engine offers for a given engine version. */
data class ControlSpec(
    /** Engine-native key, e.g. "Exposure2012". */
    val key: String,
    /** The shared control this one implements, or null for an engine-specific one. */
    val shared: SharedControl?,
    val label: String,
    val min: Double,
    val max: Double,
    val default: Double,
    val step: Double,
    val interpolation: InterpolationKind,
) {
    init {
        require(key.isNotBlank()) { "control key must not be blank" }
        require(min < max) { "control '$key' needs min < max" }
        require(default in min..max) { "control '$key' default $default is outside $min..$max" }
        require(step > 0.0) { "control '$key' needs a positive step" }
    }
}
