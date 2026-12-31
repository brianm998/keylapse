package io.github.brianm998.keylapse.engine

import io.github.brianm998.keylapse.core.InterpolationKind

/** The only controls every engine must map: the ones a time-lapse ramps most. */
enum class SharedControl { EXPOSURE, TEMPERATURE, TINT }

/** The colours a slider track is drawn in. The names say colours, never which control uses them. */
enum class TrackColour { NEUTRAL, BLUE_YELLOW, GREEN_MAGENTA, MAGENTA_GREEN, GREY_MULTICOLOUR }

/** How a slider track maps values to positions. Only where the thumb sits; never the stored value or the interpolation. */
enum class SliderScale {
    /** Even steps of the value. */
    LINEAR,
    /** Even steps of 1,000,000 / value, with higher values to the right. For colour temperature in kelvin. */
    MIRED,
    /** Even steps of the logarithm of the value. */
    LOGARITHMIC,
}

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
    /** The name used on the command line. Defaults to the shared control's name, else the label in lower case. */
    val cliName: String = shared?.name?.lowercase() ?: label.lowercase().replace(' ', '-'),
    /** The panel group this slider belongs to; controls with the same name share a collapsible group. Null means the default group. */
    val group: String? = null,
    /** The colours of the slider track, from the low end to the high end. */
    val trackColour: TrackColour = TrackColour.NEUTRAL,
    /** How the track spaces values. */
    val scale: SliderScale = SliderScale.LINEAR,
) {
    init {
        require(key.isNotBlank()) { "control key must not be blank" }
        require(min < max) { "control '$key' needs min < max" }
        require(default in min..max) { "control '$key' default $default is outside $min..$max" }
        require(step > 0.0) { "control '$key' needs a positive step" }
        require(scale == SliderScale.LINEAR || min > 0.0) { "control '$key' needs min > 0 for a $scale scale" }
    }
}

/** Engine versions a control is listed for: [from] up to but not including [until]; null means open. Dotted numbers compare by part. */
data class VersionRange(val from: String? = null, val until: String? = null) {
    operator fun contains(version: String): Boolean =
        (from == null || compare(version, from) >= 0) && (until == null || compare(version, until) < 0)

    companion object {
        fun compare(a: String, b: String): Int {
            val x = a.split('.').map { it.takeWhile(Char::isDigit).toIntOrNull() ?: 0 }
            val y = b.split('.').map { it.takeWhile(Char::isDigit).toIntOrNull() ?: 0 }
            for (i in 0 until maxOf(x.size, y.size)) {
                val c = (x.getOrElse(i) { 0 }).compareTo(y.getOrElse(i) { 0 })
                if (c != 0) return c
            }
            return 0
        }
    }
}

/** Whether a control has been shown to change the render (docs/results/controls.md). */
enum class ControlProof { PASSED, UNTESTED }

/** A control as data: the spec, the engine versions it is listed for, and its proof. Only [ControlProof.PASSED] ones are exposed. */
data class ControlEntry(
    val spec: ControlSpec,
    val versions: VersionRange = VersionRange(),
    val proof: ControlProof = ControlProof.UNTESTED,
)

/** Picks entries for one engine version. */
fun List<ControlEntry>.forVersion(version: String, includeUntested: Boolean = false): List<ControlSpec> =
    filter { version in it.versions && (includeUntested || it.proof == ControlProof.PASSED) }.map { it.spec }
