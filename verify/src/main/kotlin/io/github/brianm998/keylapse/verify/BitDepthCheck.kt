package io.github.brianm998.keylapse.verify

import io.github.brianm998.keylapse.engine.ImageFormatException
import io.github.brianm998.keylapse.engine.TiffReader
import java.nio.file.Path

enum class BitDepthVerdict { PASS, FAIL, INCONCLUSIVE }

/** What the check found. [levels] has one entry per checked channel (at most the first three). */
data class BitDepthReport(
    val verdict: BitDepthVerdict,
    val bitsPerSample: Int,
    val width: Int,
    val height: Int,
    val levels: List<Int>,
    /** True when every checked sample is a multiple of 257, i.e. 8-bit data stretched to 16 bits. */
    val allMultiplesOf257: Boolean,
    val message: String,
) {
    val passed: Boolean get() = verdict == BitDepthVerdict.PASS
}

/**
 * Counts the real levels in a TIFF (docs/technical-guide.md 8.1). Streams the samples of the area inside a
 * [border]-pixel margin, keeping one 65,536-bit set per channel, so no decoded copy or 8-bit image class is used.
 */
object BitDepthCheck {
    const val BORDER = 40
    const val PASS_LEVELS = 1024
    private const val PADDED_MIN_LEVELS = 32
    private const val BRIGHTER = "Try a brighter frame with a smooth gradient (for example a sky) and run the check again."

    fun check(path: Path, border: Int = BORDER): BitDepthReport {
        val info = try {
            TiffReader.readInfo(path)
        } catch (e: ImageFormatException) {
            return BitDepthReport(BitDepthVerdict.FAIL, 0, 0, 0, emptyList(), false, "Cannot read the TIFF: ${e.message}")
        }
        fun report(v: BitDepthVerdict, levels: List<Int>, p: Boolean, msg: String) =
            BitDepthReport(v, info.bitsPerSample, info.width, info.height, levels, p, msg)

        if (info.bitsPerSample != 16) {
            return report(BitDepthVerdict.FAIL, emptyList(), false, "The file is ${info.bitsPerSample}-bit, not 16-bit.")
        }
        if (info.width <= 2L * border || info.height <= 2L * border) {
            return report(
                BitDepthVerdict.INCONCLUSIVE, emptyList(), false,
                "The image is ${info.width}x${info.height}, too small to judge once a $border-pixel border is ignored. " +
                    "Check a native-size frame.",
            )
        }
        val checked = minOf(info.channels, 3)
        val seen = Array(checked) { LongArray(1024) }
        var allMultiples = true
        val channels = info.channels
        val width = info.width
        var index = 0L // index of the first sample of the next chunk
        try {
            TiffReader.streamSamples16(path) { buf, n ->
                val pixel = index / channels
                var ch = (index % channels).toInt()
                var x = (pixel % width).toInt()
                var y = pixel / width
                for (i in 0 until n) {
                    if (ch < checked && x >= border && x < width - border && y >= border && y < info.height - border) {
                        val v = buf[i]
                        seen[ch][v ushr 6] = seen[ch][v ushr 6] or (1L shl (v and 63))
                        if (v % 257 != 0) allMultiples = false
                    }
                    if (++ch == channels) {
                        ch = 0
                        if (++x == width) { x = 0; y++ }
                    }
                }
                index += n
            }
        } catch (e: ImageFormatException) {
            return report(BitDepthVerdict.FAIL, emptyList(), false, "Cannot read the samples: ${e.message}")
        }
        val levels = seen.map { words -> words.sumOf { java.lang.Long.bitCount(it) } }
        val most = levels.max()
        val least = levels.min()
        return when {
            allMultiples && most >= PADDED_MIN_LEVELS -> report(
                BitDepthVerdict.FAIL, levels, true,
                "Every value is a multiple of 257: this is 8-bit data padded into a 16-bit file.",
            )
            allMultiples -> report(
                BitDepthVerdict.INCONCLUSIVE, levels, true,
                "Too few distinct values to tell padded 8-bit from a flat or dark picture. $BRIGHTER",
            )
            least > PASS_LEVELS -> report(
                BitDepthVerdict.PASS, levels, false,
                "16-bit with $least or more distinct levels in every channel and no padding.",
            )
            least <= 256 -> report(
                BitDepthVerdict.INCONCLUSIVE, levels, false,
                "Only $least distinct levels in the weakest channel: the picture may be flat or dark. $BRIGHTER",
            )
            else -> report(
                BitDepthVerdict.FAIL, levels, false,
                "Only $least distinct levels in the weakest channel; more than $PASS_LEVELS are needed.",
            )
        }
    }
}
