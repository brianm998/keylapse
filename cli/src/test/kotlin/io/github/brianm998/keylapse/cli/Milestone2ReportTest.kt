package io.github.brianm998.keylapse.cli

import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class Milestone2ReportTest {
    @TempDir lateinit var dir: Path

    private fun report() = Milestone2Report(dir.resolve("state.tsv"), mapOf("/Volumes/photos/trip" to "<sequence>"))

    @Test fun everyCriterionIsListedAndUnrecordedOnesAreNotRun() {
        val md = report().markdown("test machine")
        for (c in Milestone2Report.CRITERIA) assertTrue(c.text in md, c.id)
        assertEquals(Milestone2Report.CRITERIA.size, Regex("""\*\*not run\*\*""").findAll(md).count())
        assertTrue("0 passed, 0 failed, ${Milestone2Report.CRITERIA.size} not run" in md)
    }

    @Test fun personalPathsNeverReachTheReport() {
        val r = report()
        val home = System.getProperty("user.home")
        r.record("previews-500", CheckStatus.FAILED, "bad at /Volumes/photos/trip/IMG_1.ARW and $home/x and /Users/someone/y\nsecond line", "v1", "2026-01-01")
        val md = r.markdown("m")
        assertFalse("/Volumes/photos/trip" in md || "/Users/someone" in md || home in md || "\nsecond" in md)
        assertTrue("<sequence>/IMG_1.ARW" in md)
    }

    @Test fun laterRunAddsToEarlierOnesAndNotRunNeverErasesAResult() {
        report().record("previews-500", CheckStatus.PASSED, "ok | fine", "v1", "2026-01-01")
        val again = report()
        again.record("previews-500", CheckStatus.NOT_RUN, "later, without the program", "", "2026-01-02")
        again.record("automation-refused", CheckStatus.PASSED, "guidance shown", "v2", "2026-01-02")
        val md = report().markdown("m")
        assertEquals(CheckStatus.PASSED, report().row("previews-500")?.status)
        assertTrue("ok \\| fine" in md)
        assertTrue("2 passed" in md)
    }

    @Test fun failedResultReplacesPassedOne() {
        val r = report()
        r.record("damaged-raw", CheckStatus.PASSED, "ok", "v", "d")
        r.record("damaged-raw", CheckStatus.FAILED, "broke", "v", "d")
        assertEquals(CheckStatus.FAILED, report().row("damaged-raw")?.status)
    }
}
