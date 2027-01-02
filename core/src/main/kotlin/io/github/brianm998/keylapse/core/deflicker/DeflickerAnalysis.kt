package io.github.brianm998.keylapse.core.deflicker

enum class DeflickerState { CONVERGED, BEST_EFFORT, STALE }

/** Target EVs indexed by original, one-based frame number. Missing measurements have no target. */
data class DeflickerAnalysis(
    val target: Map<Int, Double>,
    val smoothing: Smoothing,
    val area: Area?,
    val state: DeflickerState,
    val reference: RelativeArea? = null,
    val before: Map<Int, Double> = emptyMap(),
    val after: Map<Int, Double> = emptyMap(),
    val skipped: Set<Int> = emptySet(),
    val passes: Int = 0,
    val rms: Double? = null,
    /** What the run left behind; null in results made before it existed. */
    val flicker: FlickerSummary? = null,
) {
    init {
        require(area == null || reference == null)
        require(passes >= 0 && (rms == null || rms.isFinite() && rms >= 0))
        require(skipped.all { it > 0 })
        require(listOf(target, before, after).all { values -> values.all { (frame, ev) -> frame > 0 && ev.isFinite() } })
    }
}

/** Fractions of the developed picture, independent of the viewer and engine preview sizes. */
data class RelativeArea(val left: Double, val top: Double, val right: Double, val bottom: Double) {
    init {
        require(left >= 0 && left < right && right <= 1 && top >= 0 && top < bottom && bottom <= 1)
    }

    fun pixels(width: Int, height: Int): Area {
        val x = (left * width).toInt().coerceAtMost(width - 1)
        val y = (top * height).toInt().coerceAtMost(height - 1)
        return Area(x, y, kotlin.math.ceil(right * width).toInt() - x, kotlin.math.ceil(bottom * height).toInt() - y)
    }
}
