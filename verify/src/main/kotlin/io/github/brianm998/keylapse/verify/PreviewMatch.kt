package io.github.brianm998.keylapse.verify

import io.github.brianm998.keylapse.engine.ImageFormatException
import io.github.brianm998.keylapse.engine.TiffReader
import java.awt.image.BufferedImage
import java.io.IOException
import java.nio.file.Path
import javax.imageio.ImageIO
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

enum class PreviewVerdict { PASS, FAIL, INCONCLUSIVE }

/** Differences are on a 0..255 scale. [bias] is final minus preview, per channel (red, green, blue). */
data class PreviewMatchReport(
    val verdict: PreviewVerdict,
    val message: String,
    val median: Double = 0.0,
    val mean: Double = 0.0,
    val percentile99: Double = 0.0,
    val bias: List<Double> = emptyList(),
    val width: Int = 0,
    val height: Int = 0,
) {
    val passed: Boolean get() = verdict == PreviewVerdict.PASS
}

/**
 * Checks that a preview matches its final (docs/technical-guide.md 8.3). The 16-bit final is shrunk to the
 * preview's size by averaging in linear light (each final pixel goes to one preview pixel, so a preview that is one
 * pixel off in size is still aligned), then encoded to 8-bit sRGB values for this comparison only. That conversion
 * is allowed because the result never becomes a final frame.
 */
object PreviewMatch {
    /** Largest median absolute difference, of 255. */
    const val MAX_MEDIAN_DIFFERENCE = 2.0

    /** The bias of every channel must be smaller than this, of 255. */
    const val MAX_CHANNEL_BIAS = 1.0

    /** The preview may be this many pixels off the size its other side implies (a one-pixel rounding difference). */
    const val SIZE_SLACK_PIXELS = 1.5

    /**
     * RawTherapee trims a border from a small raw, so its preview shows a little less picture than the full raw's.
     * [comparePreviews] compares the same (centred) area when at most this share of the reference has to go [UNTESTED:
     * the trims seen were about 1.5%]; a larger difference in shape is still rejected.
     */
    const val MAX_TRIMMED_SHARE = 0.03

    private const val STEPS = 16 // histogram resolution: 1/16 of a level
    private const val MAX = 65535

    fun compare(
        final: Path,
        preview: Path,
        transfer: SettingsCheck.Transfer = SettingsCheck.Transfer.SRGB,
    ): PreviewMatchReport {
        val image = try {
            ImageIO.read(preview.toFile())
        } catch (e: IOException) {
            return fail("Cannot read the preview: ${e.message}")
        } ?: return fail("Cannot read the preview: unknown image format.")
        val pw = image.width
        val ph = image.height
        val info = try {
            TiffReader.readInfo(final)
        } catch (e: ImageFormatException) {
            return fail("Cannot read the final: ${e.message}")
        }
        val w = info.width
        val h = info.height
        if (info.channels < 3) return fail("The final has ${info.channels} channel(s); red, green and blue are needed.")
        if (pw > w || ph > h) return fail("The preview (${pw}x$ph) is larger than the final (${w}x$h).")
        val offHeight = abs(ph - h.toDouble() * pw / w)
        val offWidth = abs(pw - w.toDouble() * ph / h)
        if (offHeight > SIZE_SLACK_PIXELS && offWidth > SIZE_SLACK_PIXELS) {
            return fail("The preview shape (${pw}x$ph) does not fit the final (${w}x$h): the shapes differ by more than a pixel.")
        }
        if (pw.toLong() * ph > Int.MAX_VALUE / 3) return fail("The preview is too large to compare.")

        val toLinear = DoubleArray(MAX + 1) { i ->
            val v = i / MAX.toDouble()
            when (transfer) {
                SettingsCheck.Transfer.LINEAR -> v
                SettingsCheck.Transfer.SRGB -> if (v <= 0.04045) v / 12.92 else ((v + 0.055) / 1.055).pow(2.4)
            }
        }
        val sums = DoubleArray(pw * ph * 3)
        val counts = IntArray(pw * ph)
        val channels = info.channels
        var index = 0L
        try {
            TiffReader.streamSamples16(final) { buf, n ->
                var pixel = index / channels
                var ch = (index % channels).toInt()
                var x = (pixel % w).toInt()
                var y = (pixel / w).toInt()
                for (i in 0 until n) {
                    if (ch < 3) {
                        val bin = (y.toLong() * ph / h).toInt() * pw + (x.toLong() * pw / w).toInt()
                        sums[bin * 3 + ch] += toLinear[buf[i]]
                        if (ch == 0) counts[bin]++
                    }
                    if (++ch == channels) {
                        ch = 0
                        if (++x == w) { x = 0; y++ }
                    }
                }
                index += n
            }
        } catch (e: ImageFormatException) {
            return fail("Cannot read the final's samples: ${e.message}")
        }

        return score(image, pw, ph, sums, counts, "Preview matches the final")
    }

    /**
     * Checks that [preview] matches [reference], both 8-bit pictures from the same engine (a preview from a proxy
     * against one from the full raw). A preview of a slightly different shape is compared with the centred area of the
     * reference that has its shape (see [MAX_TRIMMED_SHARE]). The reference is reduced to the preview's size exactly as a final is in
     * [compare], with the same limits. A reference of the preview's own size is compared pixel by pixel.
     */
    fun comparePreviews(reference: Path, preview: Path): PreviewMatchReport {
        fun read(p: Path): BufferedImage? = try {
            ImageIO.read(p.toFile())
        } catch (e: IOException) {
            null
        }
        val image = read(preview) ?: return fail("Cannot read the preview.")
        val ref = read(reference) ?: return fail("Cannot read the reference preview.")
        val pw = image.width
        val ph = image.height
        val w = ref.width
        val h = ref.height
        if (pw > w || ph > h) return fail("The preview (${pw}x$ph) is larger than the reference (${w}x$h).")
        val offHeight = abs(ph - h.toDouble() * pw / w)
        val offWidth = abs(pw - w.toDouble() * ph / h)
        // The reference area that the preview shows: all of it, unless the engine trimmed a border from the smaller raw.
        var x0 = 0
        var y0 = 0
        var cw = w
        var ch = h
        if (offHeight > SIZE_SLACK_PIXELS && offWidth > SIZE_SLACK_PIXELS) {
            val aspect = pw.toDouble() / ph
            if (aspect > w.toDouble() / h) ch = Math.round(w / aspect).toInt() else cw = Math.round(h * aspect).toInt()
            val trimmed = if (aspect > w.toDouble() / h) 1.0 - ch.toDouble() / h else 1.0 - cw.toDouble() / w
            if (trimmed > MAX_TRIMMED_SHARE || ch < ph || cw < pw) {
                return fail(
                    "The preview shape (${pw}x$ph) does not fit the reference (${w}x$h): " +
                        "it would need more than ${(MAX_TRIMMED_SHARE * 100).toInt()}% of the reference trimmed.",
                )
            }
            x0 = (w - cw) / 2
            y0 = (h - ch) / 2
        }
        if (pw.toLong() * ph > Int.MAX_VALUE / 3) return fail("The preview is too large to compare.")
        val toLinear = DoubleArray(256) { i ->
            val v = i / 255.0
            if (v <= 0.04045) v / 12.92 else ((v + 0.055) / 1.055).pow(2.4)
        }
        val sums = DoubleArray(pw * ph * 3)
        val counts = IntArray(pw * ph)
        for (y in 0 until ch) for (x in 0 until cw) {
            val bin = (y.toLong() * ph / ch).toInt() * pw + (x.toLong() * pw / cw).toInt()
            val rgb = ref.getRGB(x0 + x, y0 + y)
            for (c in 0..2) sums[bin * 3 + c] += toLinear[(rgb shr (16 - 8 * c)) and 255]
            counts[bin]++
        }
        return score(image, pw, ph, sums, counts, "Preview matches the reference preview")
    }

    private fun score(
        image: BufferedImage, pw: Int, ph: Int, sums: DoubleArray, counts: IntArray, passText: String,
    ): PreviewMatchReport {
        val histogram = LongArray(255 * STEPS + 2)
        val signed = DoubleArray(3)
        var absolute = 0.0
        var samples = 0L
        for (py in 0 until ph) for (px in 0 until pw) {
            val bin = py * pw + px
            if (counts[bin] == 0) return fail("A preview pixel has no final pixels behind it; the sizes do not fit.")
            val rgb = image.getRGB(px, py)
            for (c in 0..2) {
                val mine = encode(sums[bin * 3 + c] / counts[bin])
                val theirs = (rgb shr (16 - 8 * c)) and 255
                val d = mine - theirs
                signed[c] += d
                absolute += abs(d)
                histogram[min((abs(d) * STEPS).toInt(), histogram.size - 1)]++
                samples++
            }
        }
        val median = percentile(histogram, samples, 0.5)
        val p99 = percentile(histogram, samples, 0.99)
        val mean = absolute / samples
        val bias = signed.map { it / (samples / 3) }
        val problems = ArrayList<String>()
        if (median > MAX_MEDIAN_DIFFERENCE) {
            problems += "The median difference %.2f is more than %.1f of 255.".format(median, MAX_MEDIAN_DIFFERENCE)
        }
        val names = listOf("red", "green", "blue")
        bias.forEachIndexed { c, b ->
            if (abs(b) >= MAX_CHANNEL_BIAS) problems += "The %s bias %+.2f is not under %.1f.".format(names[c], b, MAX_CHANNEL_BIAS)
        }
        val summary = "median %.2f, mean %.2f, 99th percentile %.2f, bias R %+.2f G %+.2f B %+.2f (of 255)"
            .format(median, mean, p99, bias[0], bias[1], bias[2])
        return if (problems.isEmpty()) {
            PreviewMatchReport(PreviewVerdict.PASS, "$passText: $summary.", median, mean, p99, bias, pw, ph)
        } else {
            PreviewMatchReport(PreviewVerdict.FAIL, problems.joinToString(" ") + " ($summary)", median, mean, p99, bias, pw, ph)
        }
    }

    /** Linear light 0..1 to 8-bit sRGB, rounded to a whole 8-bit value 0..255. */
    private fun encode(linear: Double): Double {
        val v = linear.coerceIn(0.0, 1.0)
        val s = if (v <= 0.0031308) v * 12.92 else 1.055 * v.pow(1 / 2.4) - 0.055
        return (s * 255.0).let { if (it.isNaN()) 0.0 else it }.roundToInt().toDouble()
    }

    private fun percentile(histogram: LongArray, total: Long, q: Double): Double {
        val target = (total * q).toLong().coerceAtMost(total - 1)
        var seen = 0L
        for (i in histogram.indices) {
            seen += histogram[i]
            if (seen > target) return i.toDouble() / STEPS
        }
        return histogram.size.toDouble() / STEPS
    }

    private fun fail(msg: String) = PreviewMatchReport(PreviewVerdict.FAIL, msg)
}
