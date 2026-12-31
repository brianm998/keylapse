package io.github.brianm998.keylapse.corpus.run

import io.github.brianm998.keylapse.corpus.timing.RunTimes
import io.github.brianm998.keylapse.corpus.timing.TimingHistory
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals

class TimeGroupsTest {
    private fun group(vararg t: Double) = TimeGroups.classify(t.toList(), 20, 24.0)
    private fun runs(seconds: Double, n: Int) = List(n) { seconds }

    @Test
    fun `fewer than three passes use the guess`() {
        assertEquals(TimeGroup.SMALL, TimeGroups.classify(emptyList(), 20, 24.0))
        assertEquals(TimeGroup.MEDIUM, TimeGroups.classify(listOf(1.0, 1.0), 200, 24.0))
        assertEquals(TimeGroup.LONG, TimeGroups.classify(emptyList(), 1000, 24.0))
    }

    @Test
    fun `measured times decide and beat the guess`() {
        assertEquals(TimeGroup.SMALL, TimeGroups.classify(runs(100.0, 3), 1000, 24.0))
        assertEquals(TimeGroup.MEDIUM, TimeGroups.classify(runs(600.0, 3), 20, 24.0))
        assertEquals(TimeGroup.LONG, TimeGroups.classify(runs(3000.0, 3), 20, 24.0))
    }

    @Test
    fun `inside the band a case keeps its group and past it moves`() {
        // Starts small, hovers at 330 s (above the border, below border plus slack): stays small.
        assertEquals(TimeGroup.SMALL, TimeGroups.classify(runs(100.0, 3) + runs(330.0, 30), 20, 24.0))
        // 361 s is over 300 * 1.2: up.
        assertEquals(TimeGroup.MEDIUM, TimeGroups.classify(runs(100.0, 3) + runs(361.0, 30), 20, 24.0))
        // Medium, back to 270 s (inside the band 240..360): stays medium.
        assertEquals(TimeGroup.MEDIUM, TimeGroups.classify(runs(600.0, 3) + runs(270.0, 30), 20, 24.0))
        // Below 240 s: down.
        assertEquals(TimeGroup.SMALL, TimeGroups.classify(runs(600.0, 3) + runs(230.0, 30), 20, 24.0))
        // Medium and long: 1900 s stays medium, 2200 s moves up; 1500 s keeps long, 1400 s moves down.
        assertEquals(TimeGroup.MEDIUM, TimeGroups.classify(runs(1000.0, 3) + runs(1900.0, 30), 20, 24.0))
        assertEquals(TimeGroup.LONG, TimeGroups.classify(runs(1000.0, 3) + runs(2200.0, 30), 20, 24.0))
        assertEquals(TimeGroup.LONG, TimeGroups.classify(runs(3000.0, 3) + runs(1500.0, 30), 20, 24.0))
        assertEquals(TimeGroup.MEDIUM, TimeGroups.classify(runs(3000.0, 3) + runs(1400.0, 30), 20, 24.0))
    }

    @Test
    fun `a history that alternates inside the band does not flap`() {
        val h = runs(250.0, 3) + (1..20).flatMap { listOf(340.0, 260.0) }
        assertEquals(TimeGroup.SMALL, TimeGroups.classify(h, 20, 24.0))
    }

    @Test
    fun `the case group reads only this machine and takes the slowest engine`() {
        val dir = Files.createTempDirectory("kl-groups")
        try {
            val history = TimingHistory(dir.resolve("t.json"))
            val runner = RunTimes(history, "runner")
            val local = RunTimes(history, "local")
            repeat(3) {
                runner.record(runner.key("s", 1, 6, "alpha", "1"), 100.0)
                runner.record(runner.key("s", 1, 6, "beta", "1"), 900.0)
                local.record(local.key("s", 1, 6, "alpha", "1"), 5000.0)
            }
            assertEquals(TimeGroup.MEDIUM, runner.caseGroup("s", 1, 6, 6, 1.0))
            assertEquals(TimeGroup.LONG, local.caseGroup("s", 1, 6, 6, 1.0))
            assertEquals(TimeGroup.SMALL, RunTimes(history, "other").caseGroup("s", 1, 6, 6, 1.0))
            assertEquals(runner.caseGroup("s", 1, 6, 6, 1.0), runner.caseGroup("s", 1, 6, 6, 1.0))
        } finally {
            dir.toFile().deleteRecursively()
        }
    }
}
