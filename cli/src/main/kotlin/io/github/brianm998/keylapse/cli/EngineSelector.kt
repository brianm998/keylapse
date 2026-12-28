package io.github.brianm998.keylapse.cli

import io.github.brianm998.keylapse.engine.RawEngine
import io.github.brianm998.keylapse.verify.EngineChoice
import io.github.brianm998.keylapse.verify.EngineKind
import io.github.brianm998.keylapse.verify.EngineOption
import io.github.brianm998.keylapse.verify.EngineSelection
import io.github.brianm998.keylapse.verify.VerificationStore
import java.nio.file.Path

/** The engine a command will use. [option] is null when the wiring has a single engine and makes no choice. */
internal class SelectedEngine(val option: EngineOption?, val engineFor: (Path) -> RawEngine) {
    val eightBit: Boolean get() = option?.isEightBitFinal == true
}

/** Applies the default-engine table to this machine, or the user's `--engine`. */
internal fun selectEngine(wiring: Wiring, store: VerificationStore, requested: EngineKind?): SelectedEngine {
    val set = wiring.engines
    if (set == null) {
        if (requested != null) throw InputError("--engine is not available: this build has a single engine.")
        return SelectedEngine(null, wiring.engineFor)
    }
    return when (val selection = EngineChoice.select(set.facts(store), requested)) {
        is EngineSelection.Chosen -> SelectedEngine(selection.option) { dir -> set.engineFor(selection.option, dir) }
        is EngineSelection.Refused ->
            if (requested != null) throw InputError(selection.reason) else throw WiringException(selection.reason)
    }
}
