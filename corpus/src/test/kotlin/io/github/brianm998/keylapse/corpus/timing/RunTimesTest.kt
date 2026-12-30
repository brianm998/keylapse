package io.github.brianm998.keylapse.corpus.timing

import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RunTimesTest {
    private val base = Files.createTempDirectory("kl-times").toRealPath()
    private val history = TimingHistory(TimingHistory.besideCorpus(base.resolve("corpus")))
    private val local = RunTimes(history, "local")

    @AfterTest fun cleanup() { base.toFile().deleteRecursively() }

    private fun key(engine: String = "rawtherapee", version: String = "5.9", machine: String = "local") =
        TimingKey("abc:1-200", engine, version, machine)

    private fun record(k: TimingKey, vararg seconds: Double) = seconds.forEach { history.record(k, it) }

    @Test
    fun `the guess follows the endurance run`() {
        fun minutes(frames: Int) = TimeGuess.seconds(frames, 24.0) / 60
        assertEquals(2.3, minutes(20), 0.1)
        assertEquals(14.0, minutes(200), 0.5)
        assertEquals(66.0, minutes(1000), 1.0)
        assertEquals(131.0, minutes(2000), 2.0)
    }

    @Test
    fun `with no runs the expectation is a guess`() {
        val e = local.expectation(key(), 200, 24.0)
        assertEquals(Basis.GUESS, e.basis)
        assertEquals(0, e.runs)
        assertTrue(e.contains(TimeGuess.seconds(200, 24.0)))
    }

    @Test
    fun `the first runs still say guess and count`() {
        record(key(), 800.0, 820.0)
        val e = local.expectation(key(), 200, 24.0)
        assertEquals(Basis.GUESS, e.basis)
        assertEquals(2, e.runs)
        assertEquals(820.0, local.latest(key()))
    }

    @Test
    fun `enough runs settle a range around the median`() {
        record(key(), 800.0, 820.0, 810.0, 805.0, 815.0)
        val e = local.expectation(key(), 200, 24.0)
        assertEquals(Basis.RANGE, e.basis)
        assertEquals(5, e.runs)
        assertTrue(e.contains(810.0) && !e.contains(400.0) && !e.contains(1500.0), e.toString())
    }

    @Test
    fun `an outlier does not move the range`() {
        record(key(), 800.0, 820.0, 810.0, 805.0, 815.0)
        val before = local.expectation(key(), 200, 24.0)
        record(key(), 5000.0)
        val after = local.expectation(key(), 200, 24.0)
        assertEquals(before.low, after.low, 20.0)
        assertEquals(before.high, after.high, 20.0)
        assertTrue(!after.contains(5000.0))
    }

    @Test
    fun `only the most recent runs count`() {
        record(key(), *DoubleArray(25) { 100.0 })
        record(key(), *DoubleArray(20) { 500.0 })
        val e = local.expectation(key(), 200, 24.0)
        assertTrue(e.contains(500.0) && !e.contains(100.0), e.toString())
    }

    @Test
    fun `a new engine version starts again as a guess`() {
        record(key(), 800.0, 820.0, 810.0)
        assertEquals(Basis.RANGE, local.expectation(key(), 200, 24.0).basis)
        val newer = local.expectation(key(version = "5.10"), 200, 24.0)
        assertEquals(Basis.GUESS, newer.basis)
        assertEquals(0, newer.runs)
    }

    @Test
    fun `another machine has its own history`() {
        record(key(), 800.0, 820.0, 810.0)
        val runner = RunTimes(history, "runner").expectation(key(machine = "runner"), 200, 24.0)
        assertEquals(Basis.GUESS, runner.basis)
        assertEquals(0, runner.runs)
        assertEquals(1, local.summaries("abc", 1, 200, 200, 24.0).size)
        assertNull(RunTimes(history, "runner").summaries("abc", 1, 200, 200, 24.0).single().key)
    }

    @Test
    fun `a time outside the range is a warning and the limit is a generous multiple`() {
        record(key(), 800.0, 820.0, 810.0, 805.0, 815.0)
        val e = local.expectation(key(), 200, 24.0)
        assertNull(TimeCheck.warning("x", e, 810.0))
        assertNotNull(TimeCheck.warning("x", e, 1500.0))
        assertTrue(e.limitSeconds >= 3 * e.high)
        assertTrue(Expectation(Basis.GUESS, 1.0, 2.0, 0).limitSeconds >= Expectation.MIN_LIMIT)
    }

    @Test
    fun `a damaged history file costs only the guess`() {
        Files.writeString(TimingHistory.besideCorpus(base.resolve("corpus")), "not json")
        assertEquals(Basis.GUESS, local.expectation(key(), 20, 12.0).basis)
        record(key(), 10.0)
        assertEquals(1, local.runs(key()))
    }

    @Test
    fun `the history lives beside the corpus folder`() {
        val file = TimingHistory.besideCorpus(base.resolve("corpus"))
        assertEquals(base, file.parent)
    }
}
