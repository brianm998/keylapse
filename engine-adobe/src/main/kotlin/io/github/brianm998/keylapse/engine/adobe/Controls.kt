package io.github.brianm998.keylapse.engine.adobe

import io.github.brianm998.keylapse.core.InterpolationKind
import io.github.brianm998.keylapse.engine.ControlEntry
import io.github.brianm998.keylapse.engine.ControlProof
import io.github.brianm998.keylapse.engine.ControlSpec
import io.github.brianm998.keylapse.engine.SharedControl
import io.github.brianm998.keylapse.engine.VersionRange

/**
 * Adobe's controls as data. The key is the Camera Raw settings name written to the sidecar (`crs:<key>`).
 * Only entries marked [ControlProof.PASSED] are exposed; the rest are candidates for the slider check
 * and stay hidden until docs/results/controls.md records a pass for the engine version and machine.
 * Values are never taken from another engine.
 */
object AdobeControls {
    private const val COLOR = "Color"

    private fun scalar(key: String, label: String, cli: String, min: Double = -100.0, max: Double = 100.0, group: String? = null, proof: ControlProof = ControlProof.UNTESTED) =
        ControlEntry(ControlSpec(key, null, label, min, max, 0.0, 1.0, InterpolationKind.LINEAR, cli, group), VersionRange(), proof)

    val entries: List<ControlEntry> = listOf(
        ControlEntry(ControlSpec("Exposure2012", SharedControl.EXPOSURE, "Exposure", -5.0, 5.0, 0.0, 0.01, InterpolationKind.LINEAR), proof = ControlProof.PASSED),
        ControlEntry(ControlSpec("Temperature", SharedControl.TEMPERATURE, "Temperature", 2000.0, 50000.0, 5500.0, 50.0, InterpolationKind.MIRED, group = COLOR), proof = ControlProof.PASSED),
        ControlEntry(ControlSpec("Tint", SharedControl.TINT, "Tint", -150.0, 150.0, 0.0, 1.0, InterpolationKind.LINEAR, group = COLOR), proof = ControlProof.PASSED),
        scalar("Contrast2012", "Contrast", "contrast"),
        scalar("Highlights2012", "Highlights", "highlights"),
        scalar("Shadows2012", "Shadows", "shadows"),
        scalar("Whites2012", "Whites", "whites"),
        scalar("Blacks2012", "Blacks", "blacks"),
        scalar("Clarity2012", "Clarity", "clarity"),
        scalar("Dehaze", "Dehaze", "dehaze"),
        scalar("Vibrance", "Vibrance", "vibrance", group = COLOR, proof = ControlProof.PASSED),
        scalar("Saturation", "Saturation", "saturation", group = COLOR, proof = ControlProof.PASSED),
    )

    /** Keys written as plain whole numbers by the generic path; the shared three have their own formats. */
    val scalarKeys: Set<String> = entries.filter { it.spec.shared == null }.map { it.spec.key }.toSet()

    fun spec(key: String): ControlSpec? = entries.firstOrNull { it.spec.key == key }?.spec
}
