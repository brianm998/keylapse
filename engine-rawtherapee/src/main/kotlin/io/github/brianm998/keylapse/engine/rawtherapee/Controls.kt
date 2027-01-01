package io.github.brianm998.keylapse.engine.rawtherapee

import io.github.brianm998.keylapse.core.InterpolationKind
import io.github.brianm998.keylapse.engine.ControlEntry
import io.github.brianm998.keylapse.engine.ControlProof
import io.github.brianm998.keylapse.engine.ControlSpec
import io.github.brianm998.keylapse.engine.SharedControl
import io.github.brianm998.keylapse.engine.SliderScale
import io.github.brianm998.keylapse.engine.TrackColour
import io.github.brianm998.keylapse.engine.VersionRange

/** Where a control goes in the PP3 file: `[section]` and `field`. [enabler] is the section's `Enabled` switch, if it has one. */
internal data class Pp3Field(val section: String, val field: String, val enabler: Boolean)

/**
 * RawTherapee's controls as data, with their own PP3 keys. Only [ControlProof.PASSED] entries are exposed;
 * the others are candidates for the slider check until docs/results/controls.md records a pass.
 * Command-line names start with `rt-` so a name of the Adobe engine is never read as a RawTherapee one.
 */
internal object RawTherapeeControls {
    private const val WHITE_BALANCE = "White Balance"
    private const val COLOR = "Color"
    private const val TONE = "Tone"

    val shared = listOf(
        ControlEntry(ControlSpec("Compensation", SharedControl.EXPOSURE, "Exposure", -5.0, 5.0, 0.0, 0.01, InterpolationKind.LINEAR), proof = ControlProof.PASSED),
        ControlEntry(ControlSpec("Temperature", SharedControl.TEMPERATURE, "Temperature", 1500.0, 60000.0, 5500.0, 10.0, InterpolationKind.MIRED, group = WHITE_BALANCE, trackColour = TrackColour.BLUE_YELLOW, scale = SliderScale.MIRED), proof = ControlProof.PASSED),
        ControlEntry(ControlSpec("Green", SharedControl.TINT, "Tint", 0.02, 10.0, 1.0, 0.01, InterpolationKind.LINEAR, group = WHITE_BALANCE, trackColour = TrackColour.MAGENTA_GREEN, scale = SliderScale.LOGARITHMIC), proof = ControlProof.PASSED),
    )

    /** Spec key (unique, "Section/Field") to its PP3 place. */
    val fields: Map<String, Pp3Field> = linkedMapOf(
        "Exposure/Brightness" to Pp3Field("Exposure", "Brightness", false),
        "Exposure/Contrast" to Pp3Field("Exposure", "Contrast", false),
        "Exposure/Saturation" to Pp3Field("Exposure", "Saturation", false),
        "Exposure/Black" to Pp3Field("Exposure", "Black", false),
        "Shadows & Highlights/Highlights" to Pp3Field("Shadows & Highlights", "Highlights", true),
        "Shadows & Highlights/Shadows" to Pp3Field("Shadows & Highlights", "Shadows", true),
        "Vibrance/Pastels" to Pp3Field("Vibrance", "Pastels", true),
    )

    private fun scalar(key: String, label: String, cli: String, min: Double, max: Double, group: String? = null, proof: ControlProof = ControlProof.UNTESTED, track: TrackColour = TrackColour.NEUTRAL) =
        ControlEntry(ControlSpec(key, null, label, min, max, 0.0, 1.0, InterpolationKind.LINEAR, cli, group, track), VersionRange(), proof)

    val entries: List<ControlEntry> = shared + listOf(
        scalar("Exposure/Brightness", "Brightness", "rt-brightness", -100.0, 100.0, TONE, ControlProof.PASSED),
        scalar("Exposure/Contrast", "Contrast", "rt-contrast", -100.0, 100.0, TONE, ControlProof.PASSED),
        scalar("Vibrance/Pastels", "Vibrance", "rt-vibrance", -100.0, 100.0, COLOR, ControlProof.PASSED, TrackColour.GREY_MULTICOLOUR),
        scalar("Exposure/Saturation", "Saturation", "rt-saturation", -100.0, 100.0, COLOR, ControlProof.PASSED, TrackColour.GREY_MULTICOLOUR),
        scalar("Exposure/Black", "Black point", "rt-black", 0.0, 2000.0, TONE, ControlProof.PASSED),
        scalar("Shadows & Highlights/Highlights", "Shadows/Highlights: highlights", "rt-highlights", 0.0, 100.0, TONE, ControlProof.PASSED),
        scalar("Shadows & Highlights/Shadows", "Shadows/Highlights: shadows", "rt-shadows", 0.0, 100.0, TONE, ControlProof.PASSED),
    )
}
