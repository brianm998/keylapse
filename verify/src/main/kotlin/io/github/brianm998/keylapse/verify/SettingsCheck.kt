package io.github.brianm998.keylapse.verify

import io.github.brianm998.keylapse.engine.ImageFormatException
import io.github.brianm998.keylapse.engine.TiffReader
import java.nio.file.Path
import java.util.BitSet
import kotlin.math.pow

enum class SettingsVerdict { PASS, FAIL, INCONCLUSIVE }

/** Mean linear-light values of one render, taken over the pixels that are unclipped in every render compared. */
data class RenderMeans(val red: Double, val green: Double, val blue: Double) {
    val luma: Double get() = 0.2126 * red + 0.7152 * green + 0.0722 * blue
    val redToBlue: Double get() = red / blue
}

data class SettingsReport(
    val verdict: SettingsVerdict,
    val message: String,
    /** Brightness at +1 EV divided by brightness at 0 EV; null when not measured. */
    val exposureRatio: Double? = null,
    /** Red-to-blue ratio at the warm setting divided by that at the cool setting; null when not measured. */
    val temperatureRatio: Double? = null,
) {
    val passed: Boolean get() = verdict == SettingsVerdict.PASS
}

/**
 * Checks that an engine obeys its settings (docs/technical-guide.md 8.2) by comparing four finals of one raw:
 * 0 EV, +1 EV, a cool temperature and a warm one. Means come from 16-bit samples (or 8-bit ones scaled up, for an
 * engine that makes nothing else) decoded to linear light,
 * leaving out every pixel that is clipped (any of red, green, blue at 0 or 65535) in any of the four files,
 * so all four means describe the same pixels. A higher temperature setting must make the picture warmer
 * (more red relative to blue), as in the Adobe and RawTherapee controls [DESIGN].
 */
object SettingsCheck {
    /** How the TIFF samples are encoded. Final TIFFs are normally sRGB-like encoded [DESIGN]. */
    enum class Transfer { SRGB, LINEAR }

    const val MIN_EXPOSURE_RATIO = 1.05
    const val MIN_TEMPERATURE_RATIO = 1.02
    private const val SAME = 0.005
    private const val MIN_USABLE_FRACTION = 0.01
    private const val MAX = 65535

    fun check(
        baseline: Path,
        brighter: Path,
        cool: Path,
        warm: Path,
        transfer: Transfer = Transfer.SRGB,
    ): SettingsReport {
        val paths = listOf(baseline, brighter, cool, warm)
        val clipped = BitSet()
        var width = -1
        var height = -1
        try {
            for (p in paths) {
                val info = scan(p) { pixel -> clipped.set(pixel) }
                if (info.channels < 3) {
                    return SettingsReport(SettingsVerdict.FAIL, "${p.fileName} has ${info.channels} channel(s); a colour picture with red, green and blue is needed to check the temperature.")
                }
                if (width >= 0 && (info.width != width || info.height != height)) {
                    return SettingsReport(
                        SettingsVerdict.FAIL,
                        "The renders differ in size (${info.width}x${info.height} against ${width}x$height), so they cannot be compared.",
                    )
                }
                width = info.width
                height = info.height
            }
            val total = width.toLong() * height
            val usable = total - clipped.cardinality()
            if (usable < MIN_USABLE_FRACTION * total || usable < 1) {
                return SettingsReport(
                    SettingsVerdict.INCONCLUSIVE,
                    "Nearly every pixel is clipped to black or white in at least one render. Try a raw with mid-tone content.",
                )
            }
            val lut = lut(transfer)
            val means = paths.map { meanOf(it, clipped, lut, usable) }
            return judge(means[0], means[1], means[2], means[3])
        } catch (e: ImageFormatException) {
            return SettingsReport(SettingsVerdict.FAIL, "Cannot read a rendered TIFF: ${e.message}")
        }
    }

    /** The decision itself, from the four means. */
    fun judge(base: RenderMeans, brighter: RenderMeans, cool: RenderMeans, warm: RenderMeans): SettingsReport {
        val exposure = brighter.luma / base.luma
        val temperature = warm.redToBlue / cool.redToBlue
        if (!exposure.isFinite() || !temperature.isFinite()) {
            return SettingsReport(SettingsVerdict.INCONCLUSIVE, "A render has no light in a channel, so the ratios cannot be measured.", exposure.takeIf { it.isFinite() }, temperature.takeIf { it.isFinite() })
        }
        val exposureSame = kotlin.math.abs(exposure - 1.0) < SAME
        val temperatureSame = kotlin.math.abs(temperature - 1.0) < SAME
        val problems = ArrayList<String>()
        when {
            exposureSame -> problems += "The exposure setting did nothing: the +1 EV picture is as bright as the 0 EV one."
            exposure < 1.0 -> problems += "The exposure setting works backwards: +1 EV made the picture darker (brightness x%.2f).".format(exposure)
            exposure < MIN_EXPOSURE_RATIO -> problems += "The exposure setting has almost no effect: +1 EV raised brightness only x%.3f.".format(exposure)
        }
        when {
            temperatureSame -> problems += "The temperature setting did nothing: the warm and cool pictures have the same red-to-blue ratio."
            temperature < 1.0 -> problems += "The temperature setting works backwards: the higher temperature made the picture cooler (red-to-blue x%.2f).".format(temperature)
            temperature < MIN_TEMPERATURE_RATIO -> problems += "The temperature setting has almost no effect: red-to-blue changed only x%.3f.".format(temperature)
        }
        if (problems.isNotEmpty()) {
            val head = if (exposureSame && temperatureSame) {
                "The engine ignored the settings: all four renders look the same. "
            } else ""
            return SettingsReport(SettingsVerdict.FAIL, head + problems.joinToString(" "), exposure, temperature)
        }
        return SettingsReport(
            SettingsVerdict.PASS,
            "Settings take effect: +1 EV raised brightness x%.2f and the warmer setting raised red-to-blue x%.2f.".format(exposure, temperature),
            exposure, temperature,
        )
    }

    private fun lut(transfer: Transfer): DoubleArray = DoubleArray(MAX + 1) { i ->
        val v = i / MAX.toDouble()
        when (transfer) {
            Transfer.LINEAR -> v
            Transfer.SRGB -> if (v <= 0.04045) v / 12.92 else ((v + 0.055) / 1.055).pow(2.4)
        }
    }

    /** Streams [path] and calls [onClipped] with the index of every pixel with a red, green or blue sample at 0 or 65535. */
    private fun scan(path: Path, onClipped: (Int) -> Unit): io.github.brianm998.keylapse.engine.TiffInfo {
        val first = TiffReader.readInfo(path)
        require(first.width.toLong() * first.height <= Int.MAX_VALUE) { "image too large" }
        walk(path) { pixel, ch, v, _ -> if (ch < 3 && (v == 0 || v == MAX)) onClipped(pixel) }
        return first
    }

    private fun meanOf(path: Path, clipped: BitSet, lut: DoubleArray, usable: Long): RenderMeans {
        val sums = DoubleArray(3)
        walk(path) { pixel, ch, v, _ -> if (ch < 3 && !clipped.get(pixel)) sums[ch] += lut[v] }
        return RenderMeans(sums[0] / usable, sums[1] / usable, sums[2] / usable)
    }

    private inline fun walk(path: Path, crossinline f: (pixel: Int, channel: Int, value: Int, index: Long) -> Unit) {
        var index = 0L
        var channels = 0
        streamSamplesScaled(path) { buf, n ->
            if (channels == 0) channels = TiffReader.readInfo(path).channels
            var pixel = (index / channels).toInt()
            var ch = (index % channels).toInt()
            for (i in 0 until n) {
                f(pixel, ch, buf[i], index + i)
                if (++ch == channels) { ch = 0; pixel++ }
            }
            index += n
        }
    }
}
