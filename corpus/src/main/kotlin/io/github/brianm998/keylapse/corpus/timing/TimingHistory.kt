package io.github.brianm998.keylapse.corpus.timing

import io.github.brianm998.keylapse.corpus.run.TimeGroup
import io.github.brianm998.keylapse.corpus.run.TimeGroups
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

@Serializable
private class Entry(val case: String, val engine: String, val engineVersion: String, val machine: String, val seconds: Double) {
    fun key() = TimingKey(case, engine, engineVersion, machine)
}

/**
 * Passing run times, oldest first, in one file. It lives beside the corpus folder, never in the repository.
 * Failed, cancelled and skipped runs are not recorded: callers record only passes.
 */
class TimingHistory(private val file: Path) {
    private val json = Json { prettyPrint = true }
    private val serializer = ListSerializer(Entry.serializer())

    private fun load(): List<Entry> {
        if (!Files.isRegularFile(file)) return emptyList()
        return try {
            json.decodeFromString(serializer, Files.readString(file))
        } catch (e: Exception) {
            // A damaged history only costs the guess back; it must never stop a run.
            emptyList()
        }
    }

    /** The times of [key], oldest first. */
    fun times(key: TimingKey): List<Double> = load().filter { it.key() == key }.map { it.seconds }

    fun record(key: TimingKey, seconds: Double) {
        if (!seconds.isFinite() || seconds < 0) return
        val all = load() + Entry(key.case, key.engine, key.engineVersion, key.machine, seconds)
        // Keep the last few runs of each key; older ones no longer count.
        val kept = all.groupBy { it.key() }.values.flatMap { it.takeLast(KEEP) }.let { k -> all.filter { e -> k.any { it === e } } }
        try {
            file.toAbsolutePath().parent?.let { Files.createDirectories(it) }
            val tmp = file.resolveSibling(file.fileName.toString() + ".tmp")
            Files.writeString(tmp, json.encodeToString(serializer, kept))
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: IOException) {
            // Timing is a courtesy: losing a record is not a failure.
        }
    }

    fun latest(key: TimingKey): Double? = times(key).lastOrNull()

    /** The keys of one case on one machine, in the order they were first recorded. */
    fun keys(case: String, machine: String): List<TimingKey> =
        load().map { it.key() }.filter { it.case == case && it.machine == machine }.distinct()

    companion object {
        const val KEEP = 50

        /** The history file for a corpus folder: beside it, not inside. */
        fun besideCorpus(root: Path): Path {
            val abs = root.toAbsolutePath().normalize()
            return abs.resolveSibling("${abs.fileName}-run-times.json")
        }
    }
}

/** The expectation and the recording of one case, over a [TimingHistory], for one kind of machine. */
class RunTimes(private val history: TimingHistory, val machine: String) {
    fun key(sequenceId: String, start: Int, end: Int, engine: String, version: String) =
        TimingKey("$sequenceId:$start-$end", engine, version, machine)

    fun expectation(key: TimingKey, frames: Int, megapixels: Double): Expectation =
        TimeRange.expectation(history.times(key), frames, megapixels)

    fun record(key: TimingKey, seconds: Double) = history.record(key, seconds)

    fun latest(key: TimingKey): Double? = history.latest(key)

    /**
     * The group of one case on this machine: the slowest of its engine keys that have enough passes, else the guess.
     * Only this machine's keys count, so a run under MASON reads what MASON measured.
     */
    fun caseGroup(sequenceId: String, start: Int, end: Int, frames: Int, megapixels: Double): TimeGroup {
        val measured = history.keys("$sequenceId:$start-$end", machine)
            .map { history.times(it) }
            .filter { it.size >= TimeRange.MIN_RUNS }
            .map { TimeGroups.classify(it, frames, megapixels) }
        return measured.maxOrNull() ?: TimeGroups.classify(emptyList(), frames, megapixels)
    }

    fun runs(key: TimingKey): Int = history.times(key).size

    /** What `corpus list --times` shows for a case: one summary per engine and version run here, or the guess. */
    fun summaries(sequenceId: String, start: Int, end: Int, frames: Int, megapixels: Double): List<TimeSummary> {
        val keys = history.keys("$sequenceId:$start-$end", machine)
        if (keys.isEmpty()) return listOf(TimeSummary(null, TimeGuess.expectation(frames, megapixels), null))
        return keys.map { TimeSummary(it, expectation(it, frames, megapixels), latest(it)) }
    }
}

/** One line of `corpus list --times`. [key] is null for a case that has no run yet. */
class TimeSummary(val key: TimingKey?, val expectation: Expectation, val latest: Double?) {
    fun text(): String {
        val what = when (expectation.basis) {
            Basis.GUESS -> "guess ${TimeCheck.format(expectation.low)} to ${TimeCheck.format(expectation.high)}"
            Basis.RANGE -> "range ${TimeCheck.format(expectation.low)} to ${TimeCheck.format(expectation.high)}"
        }
        val who = key?.let { "${it.engine} ${it.engineVersion}: " } ?: ""
        return "$who$what, ${expectation.runs} runs, latest ${latest?.let(TimeCheck::format) ?: "none"}"
    }
}
