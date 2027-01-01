package io.github.brianm998.keylapse.video

import io.github.brianm998.keylapse.process.*
import java.nio.file.Files
import java.nio.file.Path
import kotlin.time.Duration.Companion.seconds

/** One encode of the entire verified 4444 join. */
class HevcEncoder(
    private val ffmpeg: String,
    ffprobe: String,
    private val runner: ProcessRunner = ProcessRunner(),
) {
    private val job = FfmpegJob(Prober(ffprobe, runner), runner)

    suspend fun unavailableReason(): String? {
        val path = Files.createTempFile("keylapse-x265", ".log")
        try {
            val result = JobLog(path).use { log ->
                runner.run(
                    ProcessSpec(listOf(ffmpeg, "-hide_banner", "-h", "encoder=libx265"), totalTimeout = 10.seconds),
                    log,
                    OutputCheck { if (it.exitCode == 0) Verdict.Accepted else Verdict.Rejected("Cannot query FFmpeg") },
                )
            }
            return if (result.accepted && supportsMain10(result.tail)) null
            else "HEVC unavailable. This FFmpeg needs libx265 with yuv420p10le support."
        } finally {
            Files.deleteIfExists(path)
        }
    }

    suspend fun encode(master: Path, expected: ExpectedVideo, target: Path, log: JobLog, onFrames: ((Int) -> Unit)? = null): VideoOutcome {
        require(expected.profile == VideoProfile.HEVC && expected.width % 2 == 0 && expected.height % 2 == 0)
        return job.run(target, false, expected, log, onFrames) { FfmpegCommand.hevc(ffmpeg, master, expected, it) }
    }

    internal companion object {
        fun supportsMain10(lines: List<String>): Boolean = lines.any { line ->
            val text = line.removePrefix("out| ").trim()
            text.startsWith("Supported pixel formats:") && "yuv420p10le" in text.split(' ')
        }
    }
}
