package io.github.brianm998.keylapse.corpus.run

import io.github.brianm998.keylapse.corpus.timing.TimeGuess
import io.github.brianm998.keylapse.corpus.timing.TimeRange

/** Which mason suite runs a case: by how long it takes. */
enum class TimeGroup {
    SMALL, MEDIUM, LONG;

    companion object {
        fun parse(text: String): TimeGroup? = entries.firstOrNull { it.name.equals(text, ignoreCase = true) }
    }
}

/**
 * Groups a case from its measured times [DESIGN]. Borders are medians of 5 min (small to medium) and 30 min (medium to long).
 * A case moves up only past the border plus [SLACK] and down only below the border minus [SLACK], so a time that
 * hovers around a border keeps its group instead of flapping.
 */
object TimeGroups {
    const val SMALL_BORDER = 300.0
    const val MEDIUM_BORDER = 1800.0
    const val SLACK = 0.2

    /** The group of a time with no history: the guess against the plain borders. */
    fun byTime(seconds: Double): TimeGroup = when {
        seconds > MEDIUM_BORDER -> TimeGroup.LONG
        seconds > SMALL_BORDER -> TimeGroup.MEDIUM
        else -> TimeGroup.SMALL
    }

    /** [history] is passing times, oldest first. Under [TimeRange.MIN_RUNS] passes the guess decides. */
    fun classify(history: List<Double>, frames: Int, megapixels: Double): TimeGroup {
        if (history.size < TimeRange.MIN_RUNS) return byTime(TimeGuess.seconds(frames, megapixels))
        var group: TimeGroup? = null
        for (n in TimeRange.MIN_RUNS..history.size) {
            val measure = TimeRange.median(history.subList(0, n).takeLast(TimeRange.RECENT))
            group = if (group == null) byTime(measure) else step(group, measure)
        }
        return group!!
    }

    private fun step(group: TimeGroup, measure: Double): TimeGroup {
        var g = group
        // At most one border per measure in each direction is enough for a replay; loop so a jump over two borders lands right.
        while (true) {
            val next = when {
                g == TimeGroup.SMALL && measure > SMALL_BORDER * (1 + SLACK) -> TimeGroup.MEDIUM
                g == TimeGroup.MEDIUM && measure > MEDIUM_BORDER * (1 + SLACK) -> TimeGroup.LONG
                g == TimeGroup.MEDIUM && measure < SMALL_BORDER * (1 - SLACK) -> TimeGroup.SMALL
                g == TimeGroup.LONG && measure < MEDIUM_BORDER * (1 - SLACK) -> TimeGroup.MEDIUM
                else -> return g
            }
            g = next
        }
    }
}
