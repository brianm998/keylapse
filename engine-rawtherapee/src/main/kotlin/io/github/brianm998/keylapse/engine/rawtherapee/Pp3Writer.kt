package io.github.brianm998.keylapse.engine.rawtherapee

import io.github.brianm998.keylapse.core.InterpolationKind
import io.github.brianm998.keylapse.core.SettingValue
import io.github.brianm998.keylapse.engine.ControlSpec
import io.github.brianm998.keylapse.engine.SharedControl
import kotlin.math.roundToInt

internal object Pp3Writer {
    private val exposure = ControlSpec("Compensation", SharedControl.EXPOSURE, "Exposure", -5.0, 5.0, 0.0, 0.01, InterpolationKind.LINEAR)
    private val temperature = ControlSpec("Temperature", SharedControl.TEMPERATURE, "Temperature", 1500.0, 60000.0, 5500.0, 10.0, InterpolationKind.MIRED)
    private val tint = ControlSpec("Green", SharedControl.TINT, "Tint", 0.02, 10.0, 1.0, 0.01, InterpolationKind.LINEAR)
    val controls = listOf(exposure, temperature, tint)

    fun write(version: String, settings: Map<String, SettingValue>, longEdge: Int?): String = buildString {
        fun value(control: ControlSpec): Double? {
            val setting = settings[control.key] ?: return null
            require(setting is SettingValue.Numeric && setting.value in control.min..control.max) {
                "Invalid ${control.key}: $setting"
            }
            return setting.value
        }

        // RT-1 measured 353 for 5.13. Keep the 5.10 compatibility floor for unknown releases.
        val schema = if (version == "5.13" || version.startsWith("5.13.")) 353 else 349
        appendLine("[Version]")
        appendLine("AppVersion=$version")
        appendLine("Version=$schema")
        appendLine("[Exposure]")
        appendLine("Auto=false")
        appendLine("Compensation=${value(exposure) ?: exposure.default}")
        appendLine("[White Balance]")
        appendLine("Enabled=true")
        val kelvin = value(temperature)
        if (kelvin == null) {
            appendLine("Setting=Camera")
        } else {
            appendLine("Setting=Custom")
            appendLine("Temperature=${kelvin.roundToInt()}")
        }
        appendLine("Green=${value(tint) ?: tint.default}")
        appendLine("[Color Management]")
        appendLine("OutputProfile=RTv4_sRGB")
        if (longEdge != null) {
            appendLine("[Resize]")
            appendLine("Enabled=true")
            appendLine("Scale=1")
            appendLine("AppliesTo=Cropped area")
            appendLine("Method=Lanczos")
            // Fit a square bounding box so portrait and landscape have the same limit.
            appendLine("DataSpecified=3")
            appendLine("Width=$longEdge")
            appendLine("Height=$longEdge")
            appendLine("AllowUpscaling=false")
        }
    }
}
