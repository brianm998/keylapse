package io.github.brianm998.keylapse.video

import io.github.brianm998.keylapse.process.JobLog
import io.github.brianm998.keylapse.process.ProcessRunner
import java.nio.file.Files
import java.nio.file.Path

/** A finished segment and what it holds. */
data class Segment(val file: Path, val frames: Int)

/** Joins segments by stream copy and checks the exact total. */
class Joiner(
    private val ffmpeg: String,
    ffprobe: String,
    private val profile: VideoProfile = VideoProfile.PRORES_422_HQ,
    runner: ProcessRunner = ProcessRunner(),
) {
    init {
        require(profile.codecName == "prores") { "Only ProRes can be encoded and joined in segments" }
    }

    private val job = FfmpegJob(Prober(ffprobe, runner), runner)

    suspend fun join(
        segments: List<Segment>,
        rate: FrameRate,
        width: Int,
        height: Int,
        target: Path,
        log: JobLog,
        overwrite: Boolean = false,
    ): VideoOutcome {
        if (segments.isEmpty()) return VideoOutcome.Failed("No segments to join")
        segments.firstOrNull { !Files.isRegularFile(it.file) }?.let { return VideoOutcome.Failed("Missing segment ${it.file}") }
        val list = try {
            segments.joinToString("\n", postfix = "\n") { FfmpegCommand.concatEntry(it.file.toAbsolutePath().toString()) }
        } catch (e: IllegalArgumentException) {
            return VideoOutcome.Failed(e.message ?: "Bad segment name")
        }
        val expected = ExpectedVideo(profile, width, height, rate, segments.sumOf { it.frames })
        val dir = target.toAbsolutePath().parent ?: return VideoOutcome.Failed("No destination folder for $target")
        Files.createDirectories(dir)
        val listFile = Files.createTempFile(dir, ".${target.fileName}.", ".list")
        try {
            Files.writeString(listFile, list)
            return job.run(target, overwrite, expected, log) { temp -> FfmpegCommand.joinSegments(ffmpeg, listFile, temp) }
        } finally {
            runCatching { Files.deleteIfExists(listFile) }
        }
    }
}
