package io.github.brianm998.keylapse.core.corpus

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CaseBudgetTest {
    private val frameSizes = List(10) { 1_000L }
    private val packs = listOf(BudgetPack(4_500, 1, 4), BudgetPack(5_500, 5, 10))

    @Test
    fun aCaseInsideOnePackCountsOnlyThatPack() {
        assertEquals(listOf(packs[0]), CaseBudget.packsFor(2, 4, packs))
        assertEquals(4_500, CaseBudget.packBytes(2, 4, packs))
    }

    @Test
    fun aCaseSpanningTwoPacksCountsBoth() {
        assertEquals(packs, CaseBudget.packsFor(4, 5, packs))
        assertEquals(10_000, CaseBudget.packBytes(4, 5, packs))
    }

    @Test
    fun neededAddsPacksFramesDevelopedImagesAndMargin() {
        // 2 frames of 10x10 pixels: 2 * 100 * 6 = 1200, doubled with a video.
        assertEquals(4_500 + 2_000 + 1_200 + CaseBudget.MARGIN, CaseBudget.needed(2, 3, frameSizes, 10, 10, packs, video = false))
        assertEquals(4_500 + 2_000 + 2_400 + CaseBudget.MARGIN, CaseBudget.needed(2, 3, frameSizes, 10, 10, packs))
    }

    @Test
    fun exactlyTheLimitFitsAndOneByteOverDoesNot() {
        val needed = CaseBudget.needed(1, 10, frameSizes, 10, 10, packs)
        assertTrue(CaseBudget.fits(needed, needed))
        assertFalse(CaseBudget.fits(needed, needed - 1))
    }

    @Test
    fun aHundredFramesIsNotSmall() {
        assertTrue(CaseBudget.isSmall(99))
        assertFalse(CaseBudget.isSmall(100))
    }

    @Test
    fun aCaseOutsideTheFramesIsRefused() {
        assertFailsWith<IllegalArgumentException> { CaseBudget.needed(1, 11, frameSizes, 10, 10, packs) }
    }
}
