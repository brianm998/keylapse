package io.github.brianm998.keylapse.corpus.github

import io.github.brianm998.keylapse.corpus.CorpusFrame
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PackPlannerTest {
    private val gib = PackPlanner.GIB
    private fun frames(n: Int, size: Long) = (1..n).map { CorpusFrame("IMG_%05d.raw".format(it), size, "%064x".format(it)) }

    @Test
    fun packsStayAtOrBelow1GiBAndCoverEveryFrameOnce() {
        val f = frames(100, 150L shl 20)
        val plan = PackPlanner().plan("a".repeat(64), f, null)
        assertTrue(plan.fits)
        assertTrue(plan.packs.all { it.size <= gib })
        assertEquals(1, plan.packs.first().firstFrame)
        assertEquals(100, plan.packs.last().lastFrame)
        plan.packs.zipWithNext().forEach { (a, b) -> assertEquals(a.lastFrame + 1, b.firstFrame) }
        assertEquals(6, plan.packs.first().lastFrame) // 6 x 150 MiB fit under 1 GiB, 7 do not
        assertEquals(plan.packs.sumOf { it.size }, plan.totalBytes)
        for (p in plan.packs) assertEquals(PackFormat.packSize(f.subList(p.firstFrame - 1, p.lastFrame)), p.size)
    }

    @Test
    fun aPackFillsExactlyToTheLimitAndNotOneByteMore() {
        // bound of one entry for a 13-character name is 13 * 6 + 200 = 278; header 12 and index wrapper 64
        val planner = PackPlanner(maxPackBytes = 76 + 2 * (500 + 278))
        val id = "b".repeat(64)
        val fits = planner.plan(id, frames(2, 500), null)
        assertEquals(1, fits.packCount)
        assertTrue(fits.packs.single().size <= 76 + 2 * (500 + 278))
        assertEquals(2, planner.plan(id, frames(2, 501), null).packCount)
    }

    @Test
    fun framesOfTwoGiBOrMoreAreRefusedAndOneBigFrameGetsItsOwnPack() {
        val big = listOf(CorpusFrame("a.raw", 2 * gib, "1".repeat(64)), CorpusFrame("b.raw", 10, "2".repeat(64)))
        val plan = PackPlanner().plan("c".repeat(64), big, null)
        assertFalse(plan.fits)
        assertTrue("a.raw" in plan.problems.single())
        val just = listOf(CorpusFrame("a.raw", gib + 100, "1".repeat(64)), CorpusFrame("b.raw", 10, "2".repeat(64)))
        val ok = PackPlanner().plan("c".repeat(64), just, null)
        assertTrue(ok.fits)
        assertEquals(2, ok.packCount)
    }

    @Test
    fun releasesHoldAtMost1000PacksAndTheCapIsChecked() {
        val f = frames(2500, 600L shl 20) // one frame per pack
        val plan = PackPlanner().plan("d".repeat(64), f, null)
        assertEquals(2500, plan.packCount)
        assertEquals(3, plan.releaseCount)
        assertEquals(1000, plan.packs.count { it.release.endsWith("-r1") })
        assertEquals("d".repeat(64) + "-r3", plan.packs.last().release)
        val capped = PackPlanner().plan("d".repeat(64), frames(10, gib / 2), 3 * gib)
        assertFalse(capped.fits)
        assertTrue(PackPlanner().plan("d".repeat(64), frames(10, gib / 2), 6 * gib).fits)
    }
}
