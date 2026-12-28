package io.github.brianm998.keylapse.video

import io.github.brianm998.keylapse.process.JobLog
import io.github.brianm998.keylapse.process.OutputCheck
import io.github.brianm998.keylapse.process.ProcessRunner
import io.github.brianm998.keylapse.process.ProcessSpec
import io.github.brianm998.keylapse.process.Verdict
import java.nio.file.Path
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/** What ffprobe reported about the first video stream. Missing values are null. */
data class StreamInfo(
    val codecName: String?,
    val pixelFormat: String?,
    val width: Int?,
    val height: Int?,
    val frameRate: FrameRate?,
    /** Frames actually decoded (`nb_read_frames`), only with a counting probe. */
    val decodedFrames: Int?,
    val primaries: String?,
    val transfer: String?,
    val matrix: String?,
    val range: String?,
    val codecTag: String? = null,
)

object ProbeParser {
    /** Parses `key=value` lines. Lines from the log may carry the `out| ` prefix; `N/A` is null. */
    fun parse(lines: List<String>): StreamInfo {
        val map = HashMap<String, String>()
        for (raw in lines) {
            if (raw.startsWith("err| ")) continue
            val line = raw.removePrefix("out| ").trim()
            val i = line.indexOf('=')
            if (i <= 0) continue
            val value = line.substring(i + 1).trim()
            if (value.isNotEmpty() && value != "N/A" && value != "unknown") map.putIfAbsent(line.substring(0, i), value)
        }
        return StreamInfo(
            codecName = map["codec_name"],
            pixelFormat = map["pix_fmt"],
            width = map["width"]?.toIntOrNull(),
            height = map["height"]?.toIntOrNull(),
            frameRate = map["r_frame_rate"]?.let(FrameRate::parse),
            decodedFrames = map["nb_read_frames"]?.toIntOrNull(),
            primaries = map["color_primaries"],
            transfer = map["color_transfer"],
            matrix = map["color_space"],
            range = map["color_range"],
            codecTag = map["codec_tag_string"],
        )
    }

    /** Why [info] is not what [expected] describes, or an empty list when it matches. */
    fun mismatches(info: StreamInfo, expected: ExpectedVideo): List<String> {
        val out = ArrayList<String>()
        fun check(name: String, actual: Any?, want: Any) {
            if (actual != want) out += "$name is ${actual ?: "missing"}, expected $want"
        }
        check("codec", info.codecName, expected.profile.codecName)
        check("pixel format", info.pixelFormat, expected.profile.pixelFormat)
        if (expected.profile == VideoProfile.HEVC) check("codec tag", info.codecTag, "hvc1")
        check("width", info.width, expected.width)
        check("height", info.height, expected.height)
        if (info.frameRate?.sameAs(expected.rate) != true) {
            out += "frame rate is ${info.frameRate?.text ?: "missing"}, expected ${expected.rate.text}"
        }
        check("decoded frame count", info.decodedFrames, expected.frames)
        val t = expected.profile.tags
        check("color_primaries", info.primaries, t.primaries)
        check("color_trc", info.transfer, t.transfer)
        check("colorspace", info.matrix, t.matrix)
        check("color_range", info.range, t.range)
        return out
    }
}

/** What a finished video must be. */
data class ExpectedVideo(val profile: VideoProfile, val width: Int, val height: Int, val rate: FrameRate, val frames: Int)

/** Runs ffprobe through [ProcessRunner]. */
class Prober(
    private val ffprobe: String,
    private val runner: ProcessRunner = ProcessRunner(),
    private val timeout: Duration = 10.minutes,
) {
    /** Probes [file]; null with a reason in the log when ffprobe fails or says nothing. */
    suspend fun probe(file: Path, countFrames: Boolean, log: JobLog): StreamInfo? {
        // Its own log, so the tail holds only this probe's lines and never an earlier probe's.
        val probeLog = JobLog(log.path.resolveSibling("${log.path.fileName}.probe-${System.nanoTime()}"))
        val result = probeLog.use {
            runner.run(
                ProcessSpec(FfmpegCommand.probe(ffprobe, file, countFrames), totalTimeout = timeout),
                it,
                OutputCheck { exit -> if (exit.exitCode == 0) Verdict.Accepted else Verdict.Rejected("ffprobe exit ${exit.exitCode}") },
            )
        }
        log.note("probe of $file: ${result.tail.joinToString(" ")}")
        if (!result.accepted) return null
        val info = ProbeParser.parse(result.tail)
        return if (info.pixelFormat == null && info.codecName == null) null else info
    }
}
