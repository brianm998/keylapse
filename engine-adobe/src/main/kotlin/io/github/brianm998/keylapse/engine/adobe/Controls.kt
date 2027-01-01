package io.github.brianm998.keylapse.engine.adobe

import io.github.brianm998.keylapse.core.InterpolationKind
import io.github.brianm998.keylapse.engine.ControlEntry
import io.github.brianm998.keylapse.engine.ControlProof
import io.github.brianm998.keylapse.engine.ControlSpec
import io.github.brianm998.keylapse.engine.SharedControl
import io.github.brianm998.keylapse.engine.SliderScale
import io.github.brianm998.keylapse.engine.TrackColour
import io.github.brianm998.keylapse.engine.VersionRange

/**
 * Adobe's controls as data. The key is the Camera Raw settings name written to the sidecar (`crs:<key>`).
 * Only entries marked [ControlProof.PASSED] are exposed; the rest are candidates for the slider check
 * and stay hidden until docs/results/controls.md records a pass for the engine version and machine.
 * Values are never taken from another engine.
 */
object AdobeControls {
    private const val WHITE_BALANCE = "White Balance"
    private const val COLOR = "Color"
    private const val TONE = "Tone"
    private const val PRESENCE = "Presence"

    private fun scalar(key: String, label: String, cli: String, min: Double = -100.0, max: Double = 100.0, group: String? = null, proof: ControlProof = ControlProof.UNTESTED, track: TrackColour = TrackColour.NEUTRAL) =
        ControlEntry(ControlSpec(key, null, label, min, max, 0.0, 1.0, InterpolationKind.LINEAR, cli, group, track), VersionRange(), proof)

    val entries: List<ControlEntry> = listOf(
        ControlEntry(ControlSpec("Exposure2012", SharedControl.EXPOSURE, "Exposure", -5.0, 5.0, 0.0, 0.01, InterpolationKind.LINEAR), proof = ControlProof.PASSED),
        ControlEntry(ControlSpec("Temperature", SharedControl.TEMPERATURE, "Temperature", 2000.0, 50000.0, 5500.0, 50.0, InterpolationKind.MIRED, group = WHITE_BALANCE, trackColour = TrackColour.BLUE_YELLOW, scale = SliderScale.MIRED), proof = ControlProof.PASSED),
        ControlEntry(ControlSpec("Tint", SharedControl.TINT, "Tint", -150.0, 150.0, 0.0, 1.0, InterpolationKind.LINEAR, group = WHITE_BALANCE, trackColour = TrackColour.GREEN_MAGENTA), proof = ControlProof.PASSED),
        scalar("Contrast2012", "Contrast", "contrast", group = TONE, proof = ControlProof.PASSED),
        scalar("Highlights2012", "Highlights", "highlights", group = TONE, proof = ControlProof.PASSED),
        scalar("Shadows2012", "Shadows", "shadows", group = TONE, proof = ControlProof.PASSED),
        scalar("Whites2012", "Whites", "whites", group = TONE, proof = ControlProof.PASSED),
        scalar("Blacks2012", "Blacks", "blacks", group = TONE, proof = ControlProof.PASSED),
        scalar("Clarity2012", "Clarity", "clarity", group = PRESENCE, proof = ControlProof.PASSED),
        scalar("Dehaze", "Dehaze", "dehaze", group = PRESENCE, proof = ControlProof.PASSED),
        scalar("Vibrance", "Vibrance", "vibrance", group = COLOR, proof = ControlProof.PASSED, track = TrackColour.GREY_MULTICOLOUR),
        scalar("Saturation", "Saturation", "saturation", group = COLOR, proof = ControlProof.PASSED, track = TrackColour.GREY_MULTICOLOUR),
    )

    /** Keys written as plain whole numbers by the generic path; the shared three have their own formats. */
    val scalarKeys: Set<String> = entries.filter { it.spec.shared == null }.map { it.spec.key }.toSet()

    fun spec(key: String): ControlSpec? = entries.firstOrNull { it.spec.key == key }?.spec
}
