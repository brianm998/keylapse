package io.github.brianm998.keylapse.cli

/** A bad command-line value. The message is shown to the user as it is. */
class InputError(message: String) : Exception(message)

/** One `--keyframe` argument: a 1-based frame and the value of each control set there. */
data class KeyframeArgument(val frame: Int, val values: Map<String, Double>)

/** Parses `--keyframe "1:exposure=0,temperature=5200"`. Decimals always use a dot, whatever the locale. */
object KeyframeParser {
    /**
     * Every name a keyframe may set: the shared controls, Adobe's own scalar controls and RawTherapee's
     * (which start with `rt-`). Which of them an engine accepts is decided against that engine's controls,
     * so a name of the other engine is rejected there and never converted.
     */
    val CONTROL_NAMES = listOf("exposure", "temperature", "tint") +
        listOf("contrast", "highlights", "shadows", "whites", "blacks", "clarity", "dehaze", "vibrance", "saturation") +
        listOf("rt-brightness", "rt-contrast", "rt-saturation", "rt-black", "rt-highlights", "rt-shadows", "rt-vibrance")

    private val NUMBER = Regex("""[+-]?(\d+(\.\d*)?|\.\d+)""")

    fun parse(text: String): KeyframeArgument {
        val shown = "--keyframe \"$text\""
        val colon = text.indexOf(':')
        if (colon < 0) throw InputError("$shown: expected FRAME:control=value[,control=value], for example 1:exposure=0,temperature=5200")
        val frameText = text.substring(0, colon).trim()
        if (!frameText.all { it in '0'..'9' } || frameText.isEmpty()) {
            throw InputError("$shown: '$frameText' is not a frame number; frame numbers are whole numbers from 1")
        }
        val frame = frameText.toIntOrNull() ?: throw InputError("$shown: frame number '$frameText' is too large")
        if (frame < 1) throw InputError("$shown: frame numbers start at 1")
        val body = text.substring(colon + 1)
        if (body.isBlank()) throw InputError("$shown: no controls given after the frame number")
        val values = LinkedHashMap<String, Double>()
        for (part in body.split(',')) {
            val pair = part.split('=')
            if (pair.size != 2 || pair[0].isBlank() || pair[1].isBlank()) {
                val hint = if (part.trim().all { it.isDigit() }) " If it is a decimal, use a dot, not a comma." else ""
                throw InputError("$shown: '${part.trim()}' is not control=value.$hint")
            }
            val name = pair[0].trim().lowercase()
            if (name !in CONTROL_NAMES) {
                throw InputError("$shown: unknown control '${pair[0].trim()}'; known controls are ${CONTROL_NAMES.joinToString(", ")}")
            }
            val raw = pair[1].trim()
            if (!NUMBER.matches(raw)) {
                throw InputError("$shown: '$raw' is not a number for $name.${if (raw.any { it.isDigit() }) " Decimals use a dot." else ""}")
            }
            val value = raw.toDouble()
            if (!value.isFinite()) throw InputError("$shown: '$raw' is not a usable number for $name")
            if (values.put(name, value) != null) throw InputError("$shown: $name is set twice")
        }
        return KeyframeArgument(frame, values)
    }

    /**
     * Parses every argument and refuses a frame that is given twice, whichever controls each one sets.
     * A comma between decimals ("5,5") reads as another control and is reported as such.
     */
    fun parseAll(texts: List<String>): List<KeyframeArgument> {
        val all = texts.map(::parse)
        val seen = HashSet<Int>()
        for (k in all) {
            if (!seen.add(k.frame)) throw InputError("Frame ${k.frame} has more than one --keyframe; give each frame once")
        }
        return all
    }
}
