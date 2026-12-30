package io.github.brianm998.keylapse.corpus.timing

import kotlin.math.abs
import kotlin.math.max

/** What a run time is kept under: the case, the engine and its version, and the kind of machine. */
data class TimingKey(val case: String, val engine: String, val engineVersion: String, val machine: String)

/** Whether an expectation is still the first guess or comes from measured runs. */
enum class Basis { GUESS, RANGE }

/** The expected time of a run in seconds: [low] to [high], from [runs] passing runs ([basis] says which kind). */
data class Expectation(val basis: Basis, val low: Double, val high: Double, val runs: Int) {
    /** A generous multiple of the range. A run over this is stopped, as a no-progress timeout stops a stuck one. */
    val limitSeconds: Double get() = max(MIN_LIMIT, LIMIT_FACTOR * high)

    fun contains(seconds: Double) = seconds in low..high

    companion object {
        const val LIMIT_FACTOR = 3.0
        const val MIN_LIMIT = 600.0
    }
}

/**
 * The first guess [DESIGN]: a fixed part plus a part per frame scaled by megapixels. It is fitted to the endurance run
 * (docs/results/endurance.md: 1000 frames at 24 MP, RawTherapee, 3957 s) and gives about 2.3 min for 20 frames, 14 min
 * for 200, 66 min for 1000 and 2 h 11 min for 2000.
 */
object TimeGuess {
    const val FIXED_SECONDS = 60.0
    const val SECONDS_PER_FRAME_MEGAPIXEL = 0.1625

    fun seconds(frames: Int, megapixels: Double): Double = FIXED_SECONDS + frames * megapixels * SECONDS_PER_FRAME_MEGAPIXEL

    /** A guess is wide: half to double. */
    fun expectation(frames: Int, megapixels: Double): Expectation {
        val s = seconds(frames, megapixels)
        return Expectation(Basis.GUESS, s / 2, s * 2, 0)
    }
}

/** A range from the most recent runs, by median and median absolute deviation, so one outlier does not move it. */
object TimeRange {
    /** Runs needed before the guess is dropped. */
    const val MIN_RUNS = 3

    /** Only the most recent runs count. */
    const val RECENT = 20

    private const val SPREAD = 4.0
    private const val MIN_SPREAD = 0.25

    fun expectation(history: List<Double>, frames: Int, megapixels: Double): Expectation {
        val recent = history.takeLast(RECENT)
        if (recent.size < MIN_RUNS) return TimeGuess.expectation(frames, megapixels).copy(runs = recent.size)
        val median = median(recent)
        val mad = median(recent.map { abs(it - median) }) * 1.4826
        val spread = max(SPREAD * mad, MIN_SPREAD * median)
        return Expectation(Basis.RANGE, max(0.0, median - spread), median + spread, recent.size)
    }

    fun median(values: List<Double>): Double {
        val s = values.sorted()
        val n = s.size
        return if (n % 2 == 1) s[n / 2] else (s[n / 2 - 1] + s[n / 2]) / 2
    }
}

/** What to say about a time. A time outside the range is a warning, never a failure. */
object TimeCheck {
    fun warning(name: String, expectation: Expectation, seconds: Double): String? {
        if (expectation.contains(seconds)) return null
        val kind = if (seconds > expectation.high) "slower" else "faster"
        val what = if (expectation.basis == Basis.GUESS) "the guess" else "the range from ${expectation.runs} runs"
        return "$name took ${format(seconds)}, $kind than $what (${format(expectation.low)} to ${format(expectation.high)})"
    }

    fun format(seconds: Double): String {
        val s = seconds.toLong()
        return when {
            s >= 3600 -> "${s / 3600} h ${(s % 3600) / 60} min"
            s >= 60 -> "${s / 60} min ${s % 60} s"
            else -> "$s s"
        }
    }
}
