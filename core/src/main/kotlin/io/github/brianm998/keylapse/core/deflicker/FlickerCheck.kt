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
        val g = options.grid
        val row = DoubleArray(1 + g * g)
        row[0] = ev(measureLuminance(rgb, width, height, null, options.luminance))
        for (cy in 0 until g) for (cx in 0 until g) {
            val x0 = cx * width / g
            val y0 = cy * height / g
            val area = Area(x0, y0, (cx + 1) * width / g - x0, (cy + 1) * height / g - y0)
            row[1 + cy * g + cx] = ev(measureLuminance(rgb, width, height, area, options.luminance))
        }
        series.add(row)
    }

    /** Adds a frame whose measurements were made elsewhere (index 0 whole picture, then cells); NaN is none. */
    fun addMeasured(values: DoubleArray) {
        require(values.size == 1 + options.grid * options.grid) { "wrong number of regions" }
        series.add(values.copyOf())
    }

    fun measure(): FlickerMeasurement = measureFlicker(series, options)

    private fun ev(l: Luminance) = if (l is Luminance.Value) l.ev else Double.NaN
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

private fun regionName(r: Int, grid: Int) =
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
