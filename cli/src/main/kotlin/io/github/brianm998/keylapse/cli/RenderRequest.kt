package io.github.brianm998.keylapse.cli

import io.github.brianm998.keylapse.core.FrameRange
import io.github.brianm998.keylapse.video.ExportSettings
import io.github.brianm998.keylapse.video.FrameRate
import io.github.brianm998.keylapse.video.VideoProfile
import java.math.BigDecimal

/** What the user asked for, checked for form only. [frames] is null for the whole sequence. */
data class RenderRequest(
    val folder: java.nio.file.Path,
    val out: java.nio.file.Path,
    val frames: FrameRangeText?,
    val rate: FrameRate,
    val keyframes: List<KeyframeArgument>,
    val workBase: java.nio.file.Path?,
    /** `--engine`; null means the default for this machine. */
    val engine: io.github.brianm998.keylapse.verify.EngineKind? = null,
    /** `--restart`: discard an interrupted render of this folder instead of continuing it. */
    val restart: Boolean = false,
    val export: ExportSettings = ExportSettings(),
) {
    companion object {
        fun parse(
            folder: String,
            out: String,
            frames: String?,
            fps: String,
            keyframes: List<String>,
            workDir: String?,
            engine: String? = null,
            restart: Boolean = false,
            format: String = VideoProfile.PRORES_422_HQ.id,
            width: String? = null,
        ): RenderRequest = RenderRequest(
            java.nio.file.Path.of(folder),
            java.nio.file.Path.of(out),
            frames?.let(FrameRangeText::parse),
            parseFrameRate(fps),
            KeyframeParser.parseAll(keyframes),
            workDir?.let { java.nio.file.Path.of(it) },
            engine?.let(::parseEngine),
            restart,
            ExportSettings(
                VideoProfile.exports.find { it.id == format }
                    ?: throw InputError("--format must be one of ${VideoProfile.exports.joinToString { it.id }}"),
                width?.let {
                    it.toIntOrNull()?.takeIf { n -> n > 0 && n % 2 == 0 }
                        ?: throw InputError("--width must be a positive even number")
                },
            ),
        )
    }
}

/** `--frames 1-100` or `--frames 5`, not yet compared with the sequence. */
data class FrameRangeText(val first: Int, val last: Int) {
    fun toRange(sequenceSize: Int): FrameRange {
        if (last > sequenceSize) throw InputError("--frames $first-$last is outside the sequence of $sequenceSize frames")
        return FrameRange(first, last)
    }

    companion object {
        private val FORM = Regex("""(\d+)(?:-(\d+))?""")

        fun parse(text: String): FrameRangeText {
            val m = FORM.matchEntire(text.trim())
                ?: throw InputError("--frames '$text' is not a range; use 5 or 1-100")
            val first = m.groupValues[1].toIntOrNull() ?: throw InputError("--frames '$text': number too large")
            val last = if (m.groupValues[2].isEmpty()) first else m.groupValues[2].toIntOrNull()
                ?: throw InputError("--frames '$text': number too large")
            if (first < 1) throw InputError("--frames '$text': frame numbers start at 1")
            if (last < first) throw InputError("--frames '$text': the end is before the start")
            return FrameRangeText(first, last)
        }
    }
}

/** `24`, `30000/1001` or a decimal such as `23.976`, which is read as the broadcast rate it stands for. */
fun parseFrameRate(text: String): FrameRate {
    val t = text.trim()
    val known = mapOf(
        "23.976" to FrameRate(24000, 1001), "29.97" to FrameRate(30000, 1001),
        "47.952" to FrameRate(48000, 1001), "59.94" to FrameRate(60000, 1001),
    )
    known[t]?.let { return it }
    val rate = if ('/' in t) {
        FrameRate.parse(t)
    } else if (Regex("""\d+(\.\d{1,3})?""").matches(t)) {
        val d = BigDecimal(t)
        val scale = d.scale().coerceAtLeast(0)
        val denominator = BigDecimal.TEN.pow(scale).toInt()
        val numerator = d.movePointRight(scale).toInt()
        val gcd = gcd(numerator, denominator).coerceAtLeast(1)
        if (numerator <= 0) null else FrameRate(numerator / gcd, denominator / gcd)
    } else {
        null
    }
    if (rate == null) throw InputError("--fps '$text' is not a frame rate; use 24, 23.976 or 30000/1001")
    val fps = rate.numerator.toDouble() / rate.denominator
    if (fps > 240.0 || fps < 1.0) throw InputError("--fps '$text' must be between 1 and 240")
    return rate
}

private tailrec fun gcd(a: Int, b: Int): Int = if (b == 0) a else gcd(b, a % b)

/** `--engine rawtherapee|adobe`. */
fun parseEngine(text: String): io.github.brianm998.keylapse.verify.EngineKind =
    io.github.brianm998.keylapse.verify.EngineKind.parse(text)
        ?: throw InputError("--engine '$text' is not an engine; use rawtherapee or adobe")
