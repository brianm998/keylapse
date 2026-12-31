package io.github.brianm998.keylapse.corpus.run

import java.time.LocalDate

/** One long case per night, in turn: every case comes up within as many nights as there are cases. */
object NightlyRotation {
    /** The key whose night it is, or null when there is none. Keys are sorted first, so the order does not depend on the input. */
    fun pick(keys: Collection<String>, date: LocalDate): String? {
        val sorted = keys.distinct().sorted()
        if (sorted.isEmpty()) return null
        return sorted[Math.floorMod(date.toEpochDay(), sorted.size.toLong()).toInt()]
    }
}
