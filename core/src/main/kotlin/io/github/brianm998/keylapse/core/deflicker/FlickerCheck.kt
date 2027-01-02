package io.github.brianm998.keylapse.core.deflicker

import kotlin.math.abs
import kotlin.math.sqrt

/** Tunable numbers for the flicker check. The ceilings and margins are [DESIGN] until real cases confirm them. */
data class FlickerOptions(
    /** The picture is also measured in grid x grid cells, to catch flicker in only part of it. */
    val grid: Int = 4,
    /** Smoothing window in frames (docs/results/milestone-4.md used 15). */
    val window: Int = 15,
    /** The limit is the accepted baseline times this, plus [marginEv]. */
    val baselineFactor: Double = 1.5,
    val marginEv: Double = 0.01,
    /** Whatever the baseline, the RMS limit is never above this (0.2 EV of added flicker measured 0.18 to 0.21). */
    val rmsCeilingEv: Double = 0.08,
    /** Whatever the baseline, the largest-jump limit is never above this. */
    val jumpCeilingEv: Double = 0.25,
    /** A region needs at least this fraction of the frames, and [minFrames], to have a value. */
    val minUsableFraction: Double = 0.7,
    val minFrames: Int = 10,
    val worstCount: Int = 5,
    val luminance: LuminanceOptions = LuminanceOptions(),
)

/** What one render measured: the worst region's RMS and largest jump, in EV. */
data class FlickerBaseline(val rmsEv: Double, val jumpEv: Double)

data class WorstFrame(val frame: Int, val region: String, val deviationEv: Double)

data class FlickerMeasurement(
    val frames: Int,
    /** Frames whose whole picture could not be measured (clipped or too dark). */
    val unusableFrames: Int,
    /** Regions (the whole picture or a cell) that had enough frames to be measured. */
    val regionsMeasured: Int,
    val rmsEv: Double,
    val jumpEv: Double,
    val rmsRegion: String,
    val jumpRegion: String,
    /** Largest deviations from the smoothed curve, worst first. */
    val worst: List<WorstFrame>,
) {
    val baseline get() = FlickerBaseline(rmsEv, jumpEv)
}

sealed interface FlickerVerdict {
    data object Pass : FlickerVerdict
    data class Fail(val reasons: List<String>) : FlickerVerdict

    /** No verdict; never to be read as a pass. [baseline] is set when this run made one. */
    data class NotJudged(val reason: String, val baseline: FlickerBaseline? = null) : FlickerVerdict
}

/** Collects frames one at a time (so 16-bit finals need not all be in memory) and measures them. */
class FlickerAccumulator(private val options: FlickerOptions = FlickerOptions()) {
    private val series = ArrayList<DoubleArray>() // per frame: region 0 = whole, then cells row-major

    val frames get() = series.size

    fun add(rgb: FloatArray, width: Int, height: Int) {
        series.add(measureRegions(rgb, width, height, null, options))
    }

    /** Adds a frame whose measurements were made elsewhere (index 0 whole picture, then cells); NaN is none. */
    fun addMeasured(values: DoubleArray) {
        require(values.size == 1 + options.grid * options.grid) { "wrong number of regions" }
        series.add(values.copyOf())
    }

    fun measure(): FlickerMeasurement = measureFlicker(series, options)
}

private fun ev(l: Luminance) = if (l is Luminance.Value) l.ev else Double.NaN

/**
 * One frame's EV per region: index 0 is the picture measured in [whole] (null: all of it), then each cell of the
 * grid, row by row. The cells always cover the whole picture. NaN where a region has no value.
 */
fun measureRegions(rgb: FloatArray, width: Int, height: Int, whole: Area?, options: FlickerOptions = FlickerOptions()): DoubleArray {
    val g = options.grid
    val row = DoubleArray(1 + g * g)
    row[0] = ev(measureLuminance(rgb, width, height, whole, options.luminance))
    for (cy in 0 until g) for (cx in 0 until g) {
        val x0 = cx * width / g
        val y0 = cy * height / g
        val area = Area(x0, y0, (cx + 1) * width / g - x0, (cy + 1) * height / g - y0)
        row[1 + cy * g + cx] = ev(measureLuminance(rgb, width, height, area, options.luminance))
    }
    return row
}

/** [series]: per frame, EV for the whole picture then each cell; NaN where there is no value. */
fun measureFlicker(series: List<DoubleArray>, options: FlickerOptions = FlickerOptions()): FlickerMeasurement {
    val n = series.size
    val regions = if (n == 0) 0 else series[0].size
    val unusable = series.count { it[0].isNaN() }
    var rms = 0.0
    var jump = 0.0
    var rmsRegion = "whole picture"
    var jumpRegion = "whole picture"
    var measured = 0
    val worstAll = ArrayList<WorstFrame>()
    val needed = maxOf(options.minFrames, Math.ceil(n * options.minUsableFraction).toInt())
    for (r in 0 until regions) {
        val values = DoubleArray(n) { series[it][r] }
        val valid = values.count { !it.isNaN() }
        if (valid < needed) continue
        measured++
        val name = regionName(r, options.grid)
        val smooth = smoothTarget(values, options.window)
        var sum = 0.0
        var prev = Double.NaN
        for (i in 0 until n) {
            if (values[i].isNaN()) {
                prev = Double.NaN
                continue
            }
            val dev = values[i] - smooth[i]
            sum += dev * dev
            if (!prev.isNaN() && abs(dev - prev) > jump) {
                jump = abs(dev - prev)
                jumpRegion = name
            }
            prev = dev
            worstAll += WorstFrame(i, name, dev)
        }
        val regionRms = sqrt(sum / valid)
        if (regionRms > rms) {
            rms = regionRms
            rmsRegion = name
        }
    }
    val worst = worstAll.sortedByDescending { abs(it.deviationEv) }.distinctBy { it.frame }.take(options.worstCount)
    return FlickerMeasurement(n, unusable, measured, rms, jump, rmsRegion, jumpRegion, worst)
}

fun regionName(r: Int, grid: Int) =
    if (r == 0) "whole picture" else "cell row ${(r - 1) / grid + 1} column ${(r - 1) % grid + 1}"

/**
 * Judges [m] against the render the owner accepted ([baseline]). Too few measurable frames, or no baseline,
 * gives [FlickerVerdict.NotJudged], never a pass.
 */
fun judgeFlicker(m: FlickerMeasurement, baseline: FlickerBaseline?, options: FlickerOptions = FlickerOptions()): FlickerVerdict {
    if (m.regionsMeasured == 0 || m.unusableFrames > m.frames * (1 - options.minUsableFraction) || m.frames < options.minFrames) {
        return FlickerVerdict.NotJudged(
            "only ${m.frames - m.unusableFrames} of ${m.frames} frames could be measured (the rest are clipped or too dark)",
        )
    }
    if (baseline == null) return FlickerVerdict.NotJudged("no accepted baseline yet; one was made from this run", m.baseline)
    val rmsLimit = minOf(options.rmsCeilingEv, baseline.rmsEv * options.baselineFactor + options.marginEv)
    val jumpLimit = minOf(options.jumpCeilingEv, baseline.jumpEv * options.baselineFactor + options.marginEv)
    val reasons = ArrayList<String>()
    if (m.rmsEv > rmsLimit) reasons += "flicker RMS %.3f EV in the %s is above the limit %.3f EV".format(m.rmsEv, m.rmsRegion, rmsLimit)
    if (m.jumpEv > jumpLimit) reasons += "largest frame jump %.3f EV in the %s is above the limit %.3f EV".format(m.jumpEv, m.jumpRegion, jumpLimit)
    return if (reasons.isEmpty()) FlickerVerdict.Pass else FlickerVerdict.Fail(reasons)
}

/** The RMS of the EV change between neighbouring frames in one region, and how it is named. */
data class RegionFlicker(val region: String, val rmsEv: Double)

/** A frame whose EV differs from a neighbouring frame by [jumpEv]. */
data class FrameJump(val frame: Int, val jumpEv: Double)

/**
 * What a run left behind, measured on the previews the run already decoded. Whole-picture numbers follow the run's
 * reference area; regions are always cells of the whole picture. A null value means there were no two checked
 * neighbours to compare. Regions can change for real (clouds, car lights), so they are information, not a failure.
 */
data class FlickerSummary(
    val rmsBeforeEv: Double?,
    val rmsAfterEv: Double?,
    val worstRegionBefore: RegionFlicker?,
    val worstRegionAfter: RegionFlicker?,
    /** Frames that could not be checked (skipped), never counted as smooth. */
    val notChecked: Int,
    val limitEv: Double,
    /** Checked frames still above [limitEv] from a checked neighbour, worst first. */
    val stillJumping: List<FrameJump>,
) {
    init {
        require(notChecked >= 0 && limitEv.isFinite() && limitEv > 0)
        require(listOfNotNull(rmsBeforeEv, rmsAfterEv).all { it.isFinite() && it >= 0 })
        require(stillJumping.all { it.frame > 0 && it.jumpEv.isFinite() })
    }
}

private fun ev3(v: Double) = "%.3f".format(java.util.Locale.ROOT, v)

/** The summary as lines of text, for the panel and the command line. */
fun FlickerSummary.lines(): List<String> {
    val out = ArrayList<String>()
    if (rmsBeforeEv != null && rmsAfterEv != null) out += "Flicker: ${ev3(rmsBeforeEv)} EV before, ${ev3(rmsAfterEv)} EV after"
    else out += "Flicker: too few neighbouring frames could be checked"
    val b = worstRegionBefore
    val a = worstRegionAfter
    if (b != null && a != null) {
        out += "Worst region: ${ev3(b.rmsEv)} EV before (${b.region}), ${ev3(a.rmsEv)} EV after (${a.region}). " +
            "Clouds and lights can change a region for real; this is information, not a failure."
    }
    out += when (stillJumping.size) {
        0 -> "No checked frame jumps more than ${ev3(limitEv)} EV"
        1 -> "1 frame still jumps more than ${ev3(limitEv)} EV"
        else -> "${stillJumping.size} frames still jump more than ${ev3(limitEv)} EV"
    }
    if (notChecked > 0) out += "$notChecked ${if (notChecked == 1) "frame" else "frames"} could not be checked"
    return out
}

const val DEFAULT_JUMP_LIMIT_EV = 0.05 // [DESIGN]

/**
 * [before] and [after]: per frame number, EV per region as from [measureRegions]. Only frames in both maps are
 * compared; [notChecked] frames are reported as they are.
 */
fun summarizeFlicker(
    before: Map<Int, DoubleArray>,
    after: Map<Int, DoubleArray>,
    notChecked: Int,
    limitEv: Double = DEFAULT_JUMP_LIMIT_EV,
    grid: Int = FlickerOptions().grid,
): FlickerSummary {
    fun rms(rows: Map<Int, DoubleArray>, region: Int): Double? {
        var sum = 0.0
        var n = 0
        for ((frame, row) in rows) {
            val next = rows[frame + 1] ?: continue
            val d = next[region] - row[region]
            if (d.isNaN()) continue
            sum += d * d
            n++
        }
        return if (n == 0) null else sqrt(sum / n)
    }
    fun worst(rows: Map<Int, DoubleArray>): RegionFlicker? =
        (1 until 1 + grid * grid).mapNotNull { r -> rms(rows, r)?.let { RegionFlicker(regionName(r, grid), it) } }.maxByOrNull { it.rmsEv }
    val jumps = ArrayList<FrameJump>()
    for ((frame, row) in after) {
        var jump = 0.0
        for (other in listOf(after[frame - 1], after[frame + 1])) {
            if (other == null) continue
            val d = abs(other[0] - row[0])
            if (!d.isNaN() && d > jump) jump = d
        }
        if (jump > limitEv) jumps += FrameJump(frame, jump)
    }
    return FlickerSummary(
        rms(before, 0), rms(after, 0), worst(before), worst(after), notChecked, limitEv,
        jumps.sortedWith(compareByDescending<FrameJump> { it.jumpEv }.thenBy { it.frame }),
    )
}
