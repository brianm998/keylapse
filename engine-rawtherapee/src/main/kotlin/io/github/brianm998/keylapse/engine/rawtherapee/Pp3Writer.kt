package io.github.brianm998.keylapse.engine.rawtherapee

import io.github.brianm998.keylapse.core.SettingValue
import io.github.brianm998.keylapse.engine.ControlSpec
import kotlin.math.roundToInt

internal object Pp3Writer {
    private val exposure = RawTherapeeControls.shared[0].spec
    private val temperature = RawTherapeeControls.shared[1].spec
    private val tint = RawTherapeeControls.shared[2].spec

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
        // Every other control goes in from the data, section by section, in the order of the list.
        val bySection = RawTherapeeControls.entries.map { it.spec }
            .filter { it.key in RawTherapeeControls.fields && settings.containsKey(it.key) }
            .groupBy { RawTherapeeControls.fields.getValue(it.key).section }
            .toList().sortedBy { it.first != "Exposure" }.toMap() // its fields belong right under [Exposure], whatever the list order
        for ((section, specs) in bySection) {
            if (section != "Exposure") {
                appendLine("[$section]")
                if (specs.any { RawTherapeeControls.fields.getValue(it.key).enabler }) appendLine("Enabled=true")
            }
            for (spec in specs) {
                appendLine("${RawTherapeeControls.fields.getValue(spec.key).field}=${value(spec)!!.roundToInt()}")
            }
        }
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
