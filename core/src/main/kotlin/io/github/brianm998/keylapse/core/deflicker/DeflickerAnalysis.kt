package io.github.brianm998.keylapse.core.deflicker

enum class DeflickerState { CONVERGED, BEST_EFFORT, STALE }

/** Target EVs indexed by original, one-based frame number. Missing measurements have no target. */
data class DeflickerAnalysis(
    val target: Map<Int, Double>,
    val window: Int,
    val area: Area?,
    val state: DeflickerState,
) {
    init {
        require(window > 0)
        require(target.all { (frame, ev) -> frame > 0 && ev.isFinite() })
    }
}
