package io.github.brianm998.keylapse.verify

import io.github.brianm998.keylapse.engine.AdobeProgram
import io.github.brianm998.keylapse.engine.AdobeSupport
import io.github.brianm998.keylapse.engine.HostSystem

/** The engines a user can pick between with `--engine`. */
enum class EngineKind(val id: String) {
    ADOBE("adobe"),
    RAWTHERAPEE("rawtherapee"),
    ;

    companion object {
        fun parse(text: String): EngineKind? = entries.firstOrNull { it.id.equals(text.trim(), ignoreCase = true) }
    }
}

/**
 * What the machine offers, as found by detection and by stored verification results. The CLI fills this in;
 * [EngineChoice] only reads it.
 */
data class EngineFacts(
    val host: HostSystem,
    val rawTherapeeInstalled: Boolean,
    val dngConverterInstalled: Boolean,
    val photoshopInstalled: Boolean,
    /** True only when a stored check passed for this Photoshop version on this machine. */
    val photoshopWorking: Boolean,
)

/** One engine that can be used, with how it is used. */
data class EngineOption(
    val engine: EngineKind,
    val previews: String,
    val finals: String,
    /** The depth of the finals this option is meant to give. 16 still needs the stored bit-depth check to pass. */
    val finalBits: Int,
    /** Shown wherever the engine's output is named; null when there is nothing to qualify. */
    val label: String?,
) {
    val isEightBitFinal: Boolean get() = finalBits == 8
}

sealed interface EngineSelection {
    data class Chosen(val option: EngineOption, val overridden: Boolean) : EngineSelection
    data class Refused(val reason: String) : EngineSelection
}

/** What may be offered and which one is the default. [default] is null when nothing is offered. */
data class EngineDecision(val options: List<EngineOption>, val default: EngineOption?)

/** The default-engine table of docs/technical-guide.md section 1, as a pure function. */
object EngineChoice {
    const val EIGHT_BIT_LABEL = "8-bit final"

    fun decide(facts: EngineFacts): EngineDecision {
        val dng = facts.dngConverterInstalled && AdobeSupport.offered(AdobeProgram.DNG_CONVERTER, facts.host)
        val photoshop = facts.photoshopInstalled && facts.photoshopWorking &&
            AdobeSupport.offered(AdobeProgram.PHOTOSHOP, facts.host)
        val rawTherapee = facts.rawTherapeeInstalled

        val adobe = when {
            photoshop -> EngineOption(
                EngineKind.ADOBE,
                previews = if (dng) "DNG Converter, 8-bit" else "none (DNG Converter is not installed)",
                finals = "Photoshop, 16-bit",
                finalBits = 16,
                label = null,
            )
            dng -> EngineOption(
                EngineKind.ADOBE,
                previews = "DNG Converter, 8-bit",
                finals = "DNG Converter, $EIGHT_BIT_LABEL",
                finalBits = 8,
                label = EIGHT_BIT_LABEL,
            )
            else -> null
        }
        val rt = if (rawTherapee) {
            EngineOption(EngineKind.RAWTHERAPEE, "RawTherapee, 8-bit", "RawTherapee, 16-bit", 16, null)
        } else {
            null
        }
        val options = listOfNotNull(adobe, rt)
        val default = when {
            // Linux never defaults to Adobe, whatever else is found.
            facts.host == HostSystem.LINUX -> rt
            // Adobe is the default only with DNG Converter and a working Photoshop.
            adobe != null && photoshop && dng -> adobe
            // Otherwise RawTherapee wins; an Adobe route (8-bit, or Photoshop alone) is the default only without it.
            else -> rt ?: adobe
        }
        return EngineDecision(options, default)
    }

    /** The engine to use: [requested] if it is offered, else the default. */
    fun select(facts: EngineFacts, requested: EngineKind?): EngineSelection {
        val decision = decide(facts)
        if (requested == null) {
            val d = decision.default
                ?: return EngineSelection.Refused("No engine is available. Install RawTherapee, or run 'keylapse doctor' for what is missing.")
            return EngineSelection.Chosen(d, overridden = false)
        }
        val match = decision.options.firstOrNull { it.engine == requested }
            ?: return EngineSelection.Refused(unavailable(requested, facts))
        return EngineSelection.Chosen(match, overridden = match != decision.default)
    }

    private fun unavailable(engine: EngineKind, facts: EngineFacts): String = when (engine) {
        EngineKind.RAWTHERAPEE -> "RawTherapee is not installed. Run 'keylapse doctor' for what to install."
        EngineKind.ADOBE -> when {
            !AdobeSupport.offered(AdobeProgram.DNG_CONVERTER, facts.host) && !AdobeSupport.offered(AdobeProgram.PHOTOSHOP, facts.host) ->
                "The Adobe engine is not offered on ${facts.host.name.lowercase()}: it is not proven there."
            else -> "The Adobe engine needs Adobe DNG Converter, or Photoshop with a passing check on this machine; neither was found."
        }
    }
}
