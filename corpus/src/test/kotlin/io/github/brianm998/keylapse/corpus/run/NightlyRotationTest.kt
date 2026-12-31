package io.github.brianm998.keylapse.corpus.run

import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class NightlyRotationTest {
    @Test
    fun `every window of n nights holds each key once`() {
        for (n in listOf(1, 3, 7)) {
            val keys = (1..n).map { "k$it" }.reversed()
            val start = LocalDate.of(2026, 12, 25)
            for (offset in 0L..40L) {
                val window = (0 until n).map { NightlyRotation.pick(keys, start.plusDays(offset + it)) }
                assertEquals(keys.sorted(), window.filterNotNull().sorted(), "n=$n offset=$offset")
            }
        }
    }

    @Test
    fun `no keys, no case`() {
        assertNull(NightlyRotation.pick(emptyList(), LocalDate.of(2026, 1, 1)))
    }

    @Test
    fun `the order of the input does not matter`() {
        val d = LocalDate.of(2027, 3, 4)
        assertEquals(NightlyRotation.pick(listOf("a", "b", "c"), d), NightlyRotation.pick(listOf("c", "a", "b"), d))
    }
}
