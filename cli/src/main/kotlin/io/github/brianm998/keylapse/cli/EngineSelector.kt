package io.github.brianm998.keylapse.cli

import io.github.brianm998.keylapse.engine.RawEngine
import io.github.brianm998.keylapse.verify.EngineChoice
import io.github.brianm998.keylapse.verify.EngineKind
import io.github.brianm998.keylapse.verify.EngineOption
import io.github.brianm998.keylapse.verify.EngineSelection
import io.github.brianm998.keylapse.verify.FinalsProgram
import io.github.brianm998.keylapse.verify.VerificationStore
import io.github.brianm998.keylapse.verify.isAutomatedRun
import java.nio.file.Path

/** The engine a command will use. [option] is null when the wiring has a single engine and makes no choice. */
internal class SelectedEngine(val option: EngineOption?, val engineFor: (Path) -> RawEngine) {
    val eightBit: Boolean get() = option?.isEightBitFinal == true
}

/** Applies the default-engine table to this machine, or the user's `--engine` and `--finals`. */
internal fun selectEngine(wiring: Wiring, store: VerificationStore, requested: EngineKind?, finals: FinalsProgram? = null): SelectedEngine {
    if (finals == FinalsProgram.LIGHTROOM && isAutomatedRun(wiring.environment)) {
        throw InputError("--finals lightroom is refused in an automated run: Lightroom Classic appears on screen. Run it by hand.")
    }
    val set = wiring.engines
    if (set == null) {
        if (finals != null) throw InputError("--finals is not available: this build has a single engine.")
        if (requested != null) throw InputError("--engine is not available: this build has a single engine.")
        return SelectedEngine(null, wiring.engineFor)
    }
    return when (val selection = EngineChoice.select(set.facts(store), requested, finals)) {
        is EngineSelection.Chosen -> SelectedEngine(selection.option) { dir -> set.engineFor(selection.option, dir) }
        is EngineSelection.Refused ->
            if (requested != null || finals != null) throw InputError(selection.reason) else throw WiringException(selection.reason)
    }
}
