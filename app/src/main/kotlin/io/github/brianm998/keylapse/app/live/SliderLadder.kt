package io.github.brianm998.keylapse.app.live

import io.github.brianm998.keylapse.core.SettingValue
import io.github.brianm998.keylapse.engine.ControlSpec
import io.github.brianm998.keylapse.engine.SharedControl
import io.github.brianm998.keylapse.engine.SliderScale
import java.util.stream.IntStream
import kotlin.math.roundToLong

/**
 * What a ladder belongs to (decision 4637): one frame, one engine at one version, one control, the values of every
 * other control and whether the rungs were rendered with the boost values. A ladder is used only for an equal key.
 * [others] are the settings of the frame without [controlKey], before Boost is applied.
 */
internal data class LadderKey(
    val frame: Int,
    val engineId: String,
    val engineVersion: String,
    val controlKey: String,
    val others: Map<String, SettingValue>,
    val boost: Boolean,
)

/** The two rungs either side of a value and how far the value is from [low] to [high] (0 to 1, by position). */
internal data class Bracket(val low: Double, val high: Double, val t: Double)

/**
 * Where the rungs of a slider ladder sit, and how two rendered rungs are blended (pure; no I/O). Rungs lie on a fixed
 * grid, so a rung does not depend on where a drag began: exposure every [EXPOSURE_STEP] EV, temperature evenly in
 * mired ([MIRED_STEP]), every other control every (max - min) / 8. A ladder holds [RUNGS] neighbouring grid points.
 */
internal object SliderLadder {
    const val RUNGS = 9
    const val EXPOSURE_STEP = 0.5
    const val MIRED_STEP = 35.0

    private enum class Kind { EXPOSURE, MIRED, LINEAR }

    private fun kind(c: ControlSpec) = when {
        c.shared == SharedControl.EXPOSURE -> Kind.EXPOSURE
        c.shared == SharedControl.TEMPERATURE || c.scale == SliderScale.MIRED -> Kind.MIRED
        else -> Kind.LINEAR
    }

    /** The distance between two grid points, in EV, mired or the control's own units. */
    fun spacing(c: ControlSpec): Double = when (kind(c)) {
        Kind.EXPOSURE -> EXPOSURE_STEP
        Kind.MIRED -> MIRED_STEP
        Kind.LINEAR -> (c.max - c.min) / (RUNGS - 1)
    }

    /** Increases with the value: the value itself, or minus its mired scale. Equal steps of it are equal steps of the grid. */
    fun position(c: ControlSpec, value: Double): Double = when (kind(c)) {
        Kind.MIRED -> -1_000_000.0 / value
        else -> value
    }

    /** Every grid point of [c] within its range, ascending, the range's ends included. */
    fun grid(c: ControlSpec): List<Double> {
        val s = spacing(c)
        val points = sortedSetOf(c.min, c.max)
        when (kind(c)) {
            Kind.MIRED -> {
                val lo = (1_000_000.0 / c.max / s).let { Math.ceil(it) }.toLong()
                val hi = (1_000_000.0 / c.min / s).let { Math.floor(it) }.toLong()
                for (j in maxOf(lo, 1L)..hi) points += (1_000_000.0 / (j * s)).roundToLong().toDouble().coerceIn(c.min, c.max)
            }
            else -> {
                val anchor = if (c.min <= 0.0 && 0.0 <= c.max) 0.0 else c.min
                val lo = Math.ceil((c.min - anchor) / s - 1e-9).toLong()
                val hi = Math.floor((c.max - anchor) / s + 1e-9).toLong()
                for (j in lo..hi) points += round6(anchor + j * s).coerceIn(c.min, c.max)
            }
        }
        return points.toList()
    }

    private fun round6(v: Double) = Math.round(v * 1e6) / 1e6

    /** The [RUNGS] grid points around [value] (all of them when the grid is shorter), ascending, clipped to the range. */
    fun rungs(c: ControlSpec, value: Double): List<Double> {
        val g = grid(c)
        if (g.size <= RUNGS) return g
        val low = g.indexOfLast { it <= value }.coerceAtLeast(0)
        val start = (low - RUNGS / 2).coerceIn(0, g.size - RUNGS)
        return g.subList(start, start + RUNGS)
    }

    /** The rungs either side of [value] and its place between them; null when [value] is outside the rungs. */
    fun bracket(c: ControlSpec, rungs: List<Double>, value: Double): Bracket? {
        if (rungs.isEmpty() || value < rungs.first() || value > rungs.last()) return null
        val i = rungs.indexOfLast { it <= value }
        if (i == rungs.lastIndex) return Bracket(rungs[i], rungs[i], 0.0)
        val low = rungs[i]
        val high = rungs[i + 1]
        val a = position(c, low)
        val b = position(c, high)
        return Bracket(low, high, ((position(c, value) - a) / (b - a)).coerceIn(0.0, 1.0))
    }

    /** A picture between [low] (at 0.0) and [high] (at 1.0): the weighted mean of every channel. Neither is changed. */
    fun blend(low: Argb, high: Argb, t: Double): Argb {
        require(low.width == high.width && low.height == high.height) { "rungs differ in size" }
        if (t <= 0.0) return low
        if (t >= 1.0) return high
        val w = (t * 256).roundToLong().toInt()
        val out = IntArray(low.pixels.size)
        val rowWidth = low.width
        IntStream.range(0, low.height).parallel().forEach { y ->
            for (x in y * rowWidth until (y + 1) * rowWidth) {
                val a = low.pixels[x]
                val b = high.pixels[x]
                var p = 0
                for (shift in intArrayOf(24, 16, 8, 0)) {
                    val ca = (a shr shift) and 255
                    val cb = (b shr shift) and 255
                    p = p or (((ca * (256 - w) + cb * w + 128) shr 8) shl shift)
                }
                out[x] = p
            }
        }
        return Argb(low.width, low.height, out)
    }

    /** The picture for [value] from decoded [rungs] (one picture per value, ascending); null outside them. */
    fun pictureAt(c: ControlSpec, rungs: List<Pair<Double, Argb>>, value: Double): Argb? {
        val b = bracket(c, rungs.map { it.first }, value) ?: return null
        val low = rungs.first { it.first == b.low }.second
        val high = rungs.first { it.first == b.high }.second
        return blend(low, high, b.t)
    }

    /**
     * Brings every picture to one size, the most common one (the smaller on a tie): a rung that came from a cached
     * full preview can differ from those rendered from the proxy.
     */
    fun unify(pictures: List<Pair<Double, Argb>>): List<Pair<Double, Argb>> {
        val sizes = pictures.groupingBy { it.second.width to it.second.height }.eachCount()
        val target = sizes.entries.maxWithOrNull(compareBy({ it.value }, { -it.key.first }))?.key ?: return pictures
        return pictures.map { (v, p) -> v to if (p.width == target.first && p.height == target.second) p else resized(p, target.first, target.second) }
    }

    /** [p] scaled to [width] x [height] by bilinear sampling. */
    fun resized(p: Argb, width: Int, height: Int): Argb {
        val out = IntArray(width * height)
        IntStream.range(0, height).parallel().forEach { y ->
            val fy = ((y + 0.5) * p.height / height - 0.5).coerceIn(0.0, p.height - 1.0)
            val y0 = fy.toInt()
            val y1 = minOf(y0 + 1, p.height - 1)
            val wy = fy - y0
            for (x in 0 until width) {
                val fx = ((x + 0.5) * p.width / width - 0.5).coerceIn(0.0, p.width - 1.0)
                val x0 = fx.toInt()
                val x1 = minOf(x0 + 1, p.width - 1)
                val wx = fx - x0
                var px = 0
                for (shift in intArrayOf(24, 16, 8, 0)) {
                    fun c(xx: Int, yy: Int) = (p.pixels[yy * p.width + xx] shr shift) and 255
                    val top = c(x0, y0) * (1 - wx) + c(x1, y0) * wx
                    val bottom = c(x0, y1) * (1 - wx) + c(x1, y1) * wx
                    px = px or ((top * (1 - wy) + bottom * wy).roundToLong().toInt().coerceIn(0, 255) shl shift)
                }
                out[y * width + x] = px
            }
        }
        return Argb(width, height, out)
    }
}
