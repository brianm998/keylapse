package io.github.brianm998.keylapse.cli

import io.github.brianm998.keylapse.core.DeflickerLayer
import io.github.brianm998.keylapse.verify.FinalsProgram
import io.github.brianm998.keylapse.core.FrameRange
import io.github.brianm998.keylapse.core.deflicker.Area
import io.github.brianm998.keylapse.core.deflicker.Smoothing
import io.github.brianm998.keylapse.engine.PhotoFormat
import io.github.brianm998.keylapse.render.SaveMode
import io.github.brianm998.keylapse.render.deflicker.DeflickerOptions
import io.github.brianm998.keylapse.video.ExportSettings
import io.github.brianm998.keylapse.video.FrameRate
import io.github.brianm998.keylapse.video.VideoProfile
import java.math.BigDecimal

/** What the user asked for, checked for form only. [frames] is null for the whole sequence. */
data class RenderRequest(
    val folder: java.nio.file.Path,
    /** `--out`; null when no video is saved. */
    val out: java.nio.file.Path?,
    val frames: FrameRangeText?,
    val rate: FrameRate,
    val keyframes: List<KeyframeArgument>,
    val workBase: java.nio.file.Path?,
    /** `--engine`; null means the default for this machine. */
    val engine: io.github.brianm998.keylapse.verify.EngineKind? = null,
    /** `--restart`: discard an interrupted render of this folder instead of continuing it. */
    val restart: Boolean = false,
    val deflicker: DeflickerOptions? = null,
    val export: ExportSettings = ExportSettings(),
    /** `--photo-format`; null means the default for the chosen engine. */
    val photoFormat: PhotoFormat? = null,
    /** `--save`: the video (default), the photos, or both. */
    val save: SaveMode = SaveMode.VIDEO,
    /** `--photos-dir`: the new folder for the photos; set exactly when photos are saved. */
    val photosDir: java.nio.file.Path? = null,
    /** A deflicker correction measured earlier (corpus runs); no command-line option. Frame numbers are those of the whole sequence. */
    val recordedDeflicker: DeflickerLayer = DeflickerLayer(),
    /** `--finals`; null means the default for the chosen engine. */
    val finals: FinalsProgram? = null,
) {
    init {
        if (deflicker != null && recordedDeflicker.offsets.isNotEmpty()) {
            throw InputError("--deflicker cannot be combined with a recorded deflicker correction")
        }
    }

    companion object {
        fun parse(
            folder: String,
            out: String?,
            frames: String?,
            fps: String,
            keyframes: List<String>,
            workDir: String?,
            engine: String? = null,
            restart: Boolean = false,
            deflicker: Boolean = false,
            window: String? = null,
            area: String? = null,
            tolerance: String? = null,
            format: String = VideoProfile.PRORES_422_HQ.id,
            width: String? = null,
            photoFormat: String? = null,
            save: String? = null,
            photosDir: String? = null,
            finals: String? = null,
        ): RenderRequest {
            val mode = save?.let { SaveMode.parse(it) ?: throw InputError("--save '$it' is not a choice; use ${SaveMode.entries.joinToString(", ") { m -> m.cliName }}") } ?: SaveMode.VIDEO
            if (mode.video && out == null) throw InputError("--out is required when a video is saved")
            if (!mode.video && out != null) throw InputError("--out is only used when a video is saved; with --save photos use --photos-dir")
            if (mode.photos && photosDir == null) throw InputError("--photos-dir is required when photos are saved")
            if (!mode.photos && photosDir != null) throw InputError("--photos-dir is only used with --save photos or --save both")
            if (!mode.video && width != null) throw InputError("--width does not apply when only photos are saved; photos are always full size")
            return build(folder, out, frames, fps, keyframes, workDir, engine, restart, deflicker, window, area, tolerance, format, width, photoFormat, mode, photosDir)
                .copy(finals = finals?.let(::parseFinals))
        }

        private fun build(
            folder: String,
            out: String?,
            frames: String?,
            fps: String,
            keyframes: List<String>,
            workDir: String?,
            engine: String?,
            restart: Boolean,
            deflicker: Boolean,
            window: String?,
            area: String?,
            tolerance: String?,
            format: String,
            width: String?,
            photoFormat: String?,
            save: SaveMode,
            photosDir: String?,
        ): RenderRequest = RenderRequest(
            java.nio.file.Path.of(folder),
            out?.let { java.nio.file.Path.of(it) },
            frames?.let(FrameRangeText::parse),
            parseFrameRate(fps),
            KeyframeParser.parseAll(keyframes),
            workDir?.let { java.nio.file.Path.of(it) },
            engine?.let(::parseEngine),
            restart,
            parseDeflicker(deflicker, window, area, tolerance),
            ExportSettings(
                VideoProfile.exports.find { it.id == format }
                    ?: throw InputError("--format must be one of ${VideoProfile.exports.joinToString { it.id }}"),
                width?.let {
                    it.toIntOrNull()?.takeIf { n -> n > 0 && n % 2 == 0 }
                        ?: throw InputError("--width must be a positive even number")
                },
            ),
            photoFormat?.let(::parsePhotoFormat),
            save,
            photosDir?.let { java.nio.file.Path.of(it) },
        )

        private fun parseDeflicker(enabled: Boolean, window: String?, area: String?, tolerance: String?): DeflickerOptions? {
            if (!enabled) {
                if (window != null || area != null || tolerance != null) throw InputError("Deflicker options require --deflicker")
                return null
            }
            val defaults = DeflickerOptions()
            val size = if (window == null || window.equals("auto", ignoreCase = true)) Smoothing.Auto
            else Smoothing.Fixed(window.toIntOrNull()?.takeIf { it > 0 } ?: throw InputError("--deflicker-window needs auto or a positive frame count"))
            val limit = (tolerance ?: defaults.tolerance.toString()).toDoubleOrNull()?.takeIf { it.isFinite() && it > 0 }
                ?: throw InputError("--deflicker-tolerance needs a positive finite EV value")
            val rectangle = area?.let {
                val error = InputError("--deflicker-area needs x,y,width,height with nonnegative coordinates and positive dimensions")
                val parts = it.split(',').map { n -> n.trim().toIntOrNull() ?: throw error }
                if (parts.size != 4) throw error
                val (x, y, w, h) = parts
                if (x < 0 || y < 0 || w <= 0 || h <= 0 || x > Int.MAX_VALUE - w || y > Int.MAX_VALUE - h) throw error
                Area(x, y, w, h)
            }
            return DeflickerOptions(size, rectangle, limit)
        }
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

/** `--finals photoshop|lightroom`. */
fun parseFinals(text: String): FinalsProgram =
    listOf(FinalsProgram.PHOTOSHOP, FinalsProgram.LIGHTROOM).find { it.id.equals(text.trim(), ignoreCase = true) }
        ?: throw InputError("--finals '$text' is not a choice; use photoshop or lightroom")

/** The command-line name of a photo format: `tiff16`, `tiff8` or `jpeg`. */
val PhotoFormat.cliName: String get() = name.lowercase()

/** `--photo-format tiff16|tiff8|jpeg`. */
fun parsePhotoFormat(text: String): PhotoFormat =
    PhotoFormat.entries.find { it.cliName == text.trim().lowercase() }
        ?: throw InputError("--photo-format '$text' is not a photo format; use ${PhotoFormat.entries.joinToString(", ") { it.cliName }}")
