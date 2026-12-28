package io.github.brianm998.keylapse.core

/** How a control's numeric values are blended between keyframes. */
enum class InterpolationKind {
    /** Blend the value directly. */
    LINEAR,

    /** Blend in mireds (1,000,000 / kelvin); the value is a temperature in kelvin. */
    MIRED,

    /** Keep the previous keyframe's value until the next keyframe. */
    HOLD,
}

/** The shape of the curve between keyframes for blended controls. */
enum class Curve {
    /** Fritsch-Carlson monotone cubic: smooth and never outside neighbouring keyframe values. */
    MONOTONE_CUBIC,
    LINEAR,
    HOLD,

    /** Smoothstep between each pair of keyframes. */
    EASE,
}

/** A value of a development setting. */
sealed interface SettingValue {
    data class Numeric(val value: Double) : SettingValue {
        init {
            require(value.isFinite()) { "setting value must be finite: $value" }
        }
    }

    data class Text(val value: String) : SettingValue
}

/** Identifies a control, how it interpolates and its default value. */
data class ControlKey(
    val id: String,
    val kind: InterpolationKind,
    val default: SettingValue,
) {
    init {
        require(id.isNotBlank()) { "control id must not be blank" }
        if (kind != InterpolationKind.HOLD) {
            require(default is SettingValue.Numeric) { "control '$id' is $kind and needs a numeric default" }
        }
        if (kind == InterpolationKind.MIRED) {
            require((default as SettingValue.Numeric).value > 0.0) {
                "control '$id' default temperature must be positive: ${default.value}"
            }
        }
    }
}
