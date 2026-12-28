package io.github.brianm998.keylapse.video

import io.github.brianm998.keylapse.process.JobLog
import io.github.brianm998.keylapse.process.ProcessRunner
import java.nio.file.Files
import java.nio.file.Path

/**
 * Encodes numbered 16-bit TIFFs into one video segment. FFmpeg reads the files itself, so no
 * frame passes through an 8-bit image class.
 */
class SegmentEncoder(
    private val ffmpeg: String,
    ffprobe: String,
    private val profile: VideoProfile = VideoProfile.PRORES_422_HQ,
    runner: ProcessRunner = ProcessRunner(),
) {
    private val prober = Prober(ffprobe, runner)
    private val job = FfmpegJob(prober, runner)

    suspend fun encode(
        images: ImageSequence,
        rate: FrameRate,
        width: Int,
        height: Int,
        target: Path,
        log: JobLog,
        overwrite: Boolean = false,
    ): VideoOutcome {
        if (width <= 0 || height <= 0 || width % 2 != 0) return VideoOutcome.Failed("Size ${width}x$height must be positive with an even width")
        if (profile.pixelFormat.contains("420") && height % 2 != 0) return VideoOutcome.Failed("Height must be even for 4:2:0")
        images.all.firstOrNull { !Files.isRegularFile(it) }?.let { return VideoOutcome.Failed("Missing image $it") }
        val source = prober.probe(images.first, countFrames = false, log)
            ?: return VideoOutcome.Failed("Could not probe ${images.first}")
        if (source.pixelFormat != profile.requiredSourceFormat) {
            return VideoOutcome.Failed(
                "Refused: ${images.first.fileName} is ${source.pixelFormat ?: "unknown"}, not ${profile.requiredSourceFormat}",
            )
        }
        val expected = ExpectedVideo(profile, width, height, rate, images.count)
        return job.run(target, overwrite, expected, log) { temp ->
            FfmpegCommand.encodeSegment(ffmpeg, images, rate, width, height, profile, temp)
        }
    }
}
