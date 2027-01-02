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

/** The programs that can make the Adobe engine's finals. */
enum class FinalsProgram(val id: String) {
    PHOTOSHOP("photoshop"),
    LIGHTROOM("lightroom"),
    DNG_CONVERTER("dng-converter"),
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
    /** Lightroom is never chosen by itself, only when it is asked for. */
    val lightroomInstalled: Boolean = false,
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
    /** The program that makes the Adobe engine's finals; null for RawTherapee, which makes its own. */
    val finalsProgram: FinalsProgram? = null,
    /**
     * The program the engine's own version comes from, when that is not [finalsProgram]. It is set by
     * [EngineChoice.lightroomFinals], so that choosing Lightroom never looks like an engine update.
     */
    val versionFrom: FinalsProgram? = null,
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
            photoshop -> photoshop(dng)
            dng -> EngineOption(
                EngineKind.ADOBE,
                previews = "DNG Converter, 8-bit",
                finals = "DNG Converter, $EIGHT_BIT_LABEL",
                finalBits = 8,
                label = EIGHT_BIT_LABEL,
                finalsProgram = FinalsProgram.DNG_CONVERTER,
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

    private fun photoshop(dng: Boolean) = EngineOption(
        EngineKind.ADOBE,
        previews = if (dng) "DNG Converter, 8-bit" else "none (DNG Converter is not installed)",
        finals = "Photoshop, 16-bit",
        finalBits = 16,
        label = null,
        finalsProgram = FinalsProgram.PHOTOSHOP,
    )

    /**
     * The engine to use: [requested] if it is offered, else the default. With [finals] it is the Adobe engine with
     * that program, whether or not its check has passed yet: the check runs before the first render.
     */
    fun select(facts: EngineFacts, requested: EngineKind?, finals: FinalsProgram? = null): EngineSelection {
        val decision = decide(facts)
        if (finals != null) return withFinals(facts, requested, finals, decision)
        if (requested == null) {
            val d = decision.default
                ?: return EngineSelection.Refused("No engine is available. Install RawTherapee, or run 'keylapse doctor' for what is missing.")
            return EngineSelection.Chosen(d, overridden = false)
        }
        val match = decision.options.firstOrNull { it.engine == requested }
            ?: return EngineSelection.Refused(unavailable(requested, facts))
        return EngineSelection.Chosen(match, overridden = match != decision.default)
    }

    /**
     * [option], the Adobe engine as it is in use, with Lightroom making its finals; null when that is not possible. Its
     * previews and its version stay those of [option].
     */
    fun lightroomFinals(facts: EngineFacts, option: EngineOption?): EngineOption? {
        if (option?.engine != EngineKind.ADOBE || select(facts, null, FinalsProgram.LIGHTROOM) !is EngineSelection.Chosen) return null
        return option.copy(finals = LIGHTROOM_FINALS, finalBits = 16, label = null, finalsProgram = FinalsProgram.LIGHTROOM, versionFrom = option.finalsProgram)
    }

    private const val LIGHTROOM_FINALS = "Lightroom Classic, 16-bit"

    private fun withFinals(facts: EngineFacts, requested: EngineKind?, finals: FinalsProgram, decision: EngineDecision): EngineSelection {
        fun refused(reason: String) = EngineSelection.Refused(reason)
        if (requested == EngineKind.RAWTHERAPEE) return refused("RawTherapee makes its own finals; another program for them can only be chosen with the Adobe engine.")
        val dng = facts.dngConverterInstalled && AdobeSupport.offered(AdobeProgram.DNG_CONVERTER, facts.host)
        val option = when (finals) {
            FinalsProgram.PHOTOSHOP -> when {
                !AdobeSupport.offered(AdobeProgram.PHOTOSHOP, facts.host) -> return refused("Photoshop finals are not offered on ${facts.host.name.lowercase()}: they are not proven there.")
                !facts.photoshopInstalled -> return refused("Photoshop is not installed.")
                else -> photoshop(dng)
            }
            FinalsProgram.LIGHTROOM -> when {
                !AdobeSupport.offered(AdobeProgram.LIGHTROOM, facts.host) -> return refused("Lightroom Classic finals work only on a Mac.")
                !facts.lightroomInstalled -> return refused("Lightroom Classic is not installed.")
                !dng -> return refused("Lightroom Classic finals also need Adobe DNG Converter, which makes the previews.")
                else -> EngineOption(EngineKind.ADOBE, "DNG Converter, 8-bit", LIGHTROOM_FINALS, 16, null, FinalsProgram.LIGHTROOM)
            }
            FinalsProgram.DNG_CONVERTER -> decision.options.firstOrNull { it.finalsProgram == finals }
                ?: return refused("DNG Converter makes the finals only when it is installed and Photoshop is not in use.")
        }
        return EngineSelection.Chosen(option, overridden = option != decision.default)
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
