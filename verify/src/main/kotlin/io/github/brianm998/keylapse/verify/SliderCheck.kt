package io.github.brianm998.keylapse.verify

import io.github.brianm998.keylapse.core.SettingValue
import io.github.brianm998.keylapse.engine.ControlSpec
import io.github.brianm998.keylapse.engine.FrameJob
import io.github.brianm998.keylapse.engine.FrameResult
import io.github.brianm998.keylapse.engine.RawEngine
import io.github.brianm998.keylapse.engine.TiffReader
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.toList
import java.nio.file.Files
import java.nio.file.Path
import kotlin.math.abs
import kotlin.math.roundToLong

/** The outcome for one control: [difference] is the change against the default render, [noise] the change between two default renders. */
data class ControlResult(
    val control: ControlSpec,
    val changedTo: Double,
    val verdict: SettingsVerdict,
    val difference: Double?,
    val noise: Double?,
    val message: String,
)

/**
 * Checks, one control at a time, that moving a slider changes the render (STARTUP.md, milestone 2). One raw is
 * rendered twice at every default and once with the control moved halfway to its farther end. A control passes when
 * its render differs from the default one by more than [NOISE_FACTOR] times the difference between the two default
 * renders, and by at least [MIN_DIFFERENCE]. Differences are mean absolute differences of 16-bit samples, as a
 * fraction of full scale, taken over a grid of block means so a large picture needs little memory.
 * It is slow (two renders plus one per control), so it runs on demand and not with the tests.
 */
object SliderCheck {
    const val NOISE_FACTOR = 3.0
    const val MIN_DIFFERENCE = 0.0005
    private const val GRID = 64
    private const val MAX = 65535.0

    /** The value to test: halfway from the default to the farther end of the range, rounded to the step. */
    fun testValue(c: ControlSpec): Double {
        val end = if (c.max - c.default >= c.default - c.min) c.max else c.min
        val raw = c.default + (end - c.default) / 2
        val stepped = c.min + ((raw - c.min) / c.step).roundToLong() * c.step
        return stepped.coerceIn(c.min, c.max).let { if (it == c.default) end else it }
    }

    /**
     * [render] makes the finals; it defaults to the engine's own. A run that cannot use the engine's 16-bit route
     * (Adobe without Photoshop) passes its 8-bit route, and [blocks] then reads those 8-bit TIFFs scaled to 16-bit range.
     * That is for this check only: the bit-depth check never reads an 8-bit file as 16-bit.
     */
    suspend fun run(
        engine: RawEngine,
        version: String,
        sample: Path,
        controls: List<ControlSpec> = engine.candidateControls(version),
        render: suspend (List<FrameJob>) -> Flow<FrameResult> = { engine.renderFinals(it) },
    ): List<ControlResult> {
        val defaults = controls.associate { it.key to SettingValue.Numeric(it.default) as SettingValue }
        val tested = controls.filter { it.shared == null }
        val jobs = ArrayList<FrameJob>()
        jobs += FrameJob(sample, 0, defaults)
        jobs += FrameJob(sample, 1, defaults)
        tested.forEachIndexed { i, c -> jobs += FrameJob(sample, i + 2, defaults + (c.key to SettingValue.Numeric(testValue(c)))) }
        val results = try {
            render(jobs).toList().associateBy { it.index }
        } catch (e: Exception) {
            return tested.map { ControlResult(it, testValue(it), SettingsVerdict.INCONCLUSIVE, null, null, "The engine stopped while rendering: ${e.message}") }
        }
        fun file(index: Int): Path? = (results[index] as? FrameResult.Ok)?.file?.takeIf { Files.isRegularFile(it) }
        val base = file(0)
        val repeat = file(1)
        if (base == null || repeat == null) {
            val why = "The two default renders were not produced, so no control can be judged."
            return tested.map { ControlResult(it, testValue(it), SettingsVerdict.INCONCLUSIVE, null, null, why) }
        }
        val baseBlocks = blocks(base)
        val noise = distance(baseBlocks, blocks(repeat))
        return tested.mapIndexed { i, c ->
            val value = testValue(c)
            val out = file(i + 2)
            if (out == null) {
                val reason = (results[i + 2] as? FrameResult.Failed)?.reason ?: "no file was written"
                ControlResult(c, value, SettingsVerdict.FAIL, null, noise, "The render with ${c.label} at ${plain(value)} failed: $reason")
            } else {
                val d = distance(baseBlocks, blocks(out))
                val verdict = judge(d, noise)
                ControlResult(c, value, verdict, d, noise, describe(c, value, d, noise, verdict))
            }
        }
    }

    /** The decision from the two differences. */
    fun judge(difference: Double, noise: Double): SettingsVerdict =
        if (difference > NOISE_FACTOR * noise && difference >= MIN_DIFFERENCE) SettingsVerdict.PASS else SettingsVerdict.FAIL

    private fun describe(c: ControlSpec, value: Double, d: Double, noise: Double, v: SettingsVerdict) =
        if (v == SettingsVerdict.PASS) "${c.label} at ${plain(value)} changed the render by %.5f against repeat noise %.5f.".format(d, noise)
        else "${c.label} at ${plain(value)} did not change the render beyond noise: difference %.5f, repeat noise %.5f.".format(d, noise)

    private fun plain(v: Double) = if (v == v.toLong().toDouble()) v.toLong().toString() else v.toString()

    /** Mean absolute difference of two block-mean vectors, as a fraction of full scale. */
    fun distance(a: DoubleArray, b: DoubleArray): Double {
        require(a.size == b.size) { "The renders differ in size, so they cannot be compared." }
        var sum = 0.0
        for (i in a.indices) sum += abs(a[i] - b[i])
        return sum / a.size / MAX
    }

    /** Mean of every channel in a GRID x GRID grid of blocks. 8-bit files are scaled to 0..65535. */
    fun blocks(path: Path): DoubleArray {
        val info = TiffReader.readInfo(path)
        val channels = info.channels
        val sums = DoubleArray(GRID * GRID * channels)
        val counts = LongArray(GRID * GRID)
        var index = 0L
        val scale = if (info.bitsPerSample == 8) MAX / 255.0 else 1.0
        val read = if (info.bitsPerSample == 8) TiffReader::streamSamples8 else TiffReader::streamSamples16
        read(path, 65536) { buf, n ->
            for (i in 0 until n) {
                val pixel = (index + i) / channels
                val ch = ((index + i) % channels).toInt()
                val x = (pixel % info.width).toInt()
                val y = (pixel / info.width).toInt()
                val block = (y * GRID / info.height) * GRID + (x * GRID / info.width)
                sums[block * channels + ch] += buf[i] * scale
                if (ch == 0) counts[block]++
            }
            index += n
        }
        for (i in sums.indices) {
            val c = counts[i / channels]
            if (c > 0) sums[i] /= c
        }
        return sums
    }

    /** The markdown table rows for docs/results/controls.md. */
    fun table(engineId: String, version: String, machine: String, results: List<ControlResult>): String = buildString {
        appendLine("| Engine | Version | Machine | Control | Key | Tested at | Difference | Noise | Result |")
        appendLine("|---|---|---|---|---|---|---|---|---|")
        for (r in results) {
            appendLine("| $engineId | $version | $machine | ${r.control.label} | `${r.control.key}` | ${plain(r.changedTo)} | " +
                "${r.difference?.let { "%.5f".format(it) } ?: "-"} | ${r.noise?.let { "%.5f".format(it) } ?: "-"} | ${r.verdict} |")
        }
    }
}
