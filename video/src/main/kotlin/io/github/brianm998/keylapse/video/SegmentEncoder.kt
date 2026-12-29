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
    init {
        require(profile.codecName == "prores") { "Only ProRes can be encoded and joined in segments" }
    }

    private val job = FfmpegJob(prober, runner)

    suspend fun encode(
        images: ImageSequence,
        rate: FrameRate,
        width: Int,
        height: Int,
        target: Path,
        log: JobLog,
        overwrite: Boolean = false,
        /**
         * Source pixel formats accepted in addition to the profile's own (the 16-bit rgb48le and
         * rgb48be). Pass [SourceFormats.EIGHT_BIT] only when the engine declares that its finals are
         * 8-bit (the DNG Converter route without Photoshop). Otherwise 8-bit is refused.
         */
        extraSourceFormats: Set<String> = emptySet(),
    ): VideoOutcome {
        if (width <= 0 || height <= 0) return VideoOutcome.Failed("Size must be positive")
        if (profile == VideoProfile.PRORES_422_HQ && width % 2 != 0) return VideoOutcome.Failed("Width must be even for 4:2:2")
        images.all.firstOrNull { !Files.isRegularFile(it) }?.let { return VideoOutcome.Failed("Missing image $it") }
        val source = prober.probe(images.first, countFrames = false, log)
            ?: return VideoOutcome.Failed("Could not probe ${images.first}")
        val accepted = profile.acceptedSourceFormats + extraSourceFormats
        if (source.pixelFormat !in accepted) {
            return VideoOutcome.Failed(
                "Refused: ${images.first.fileName} is ${source.pixelFormat ?: "unknown"}, not ${accepted.joinToString(" or ")}",
            )
        }
        val expected = ExpectedVideo(profile, width, height, rate, images.count)
        return job.run(target, overwrite, expected, log) { temp ->
            FfmpegCommand.encodeSegment(ffmpeg, images, rate, width, height, profile, temp)
        }
    }
}

/** Source pixel format sets a caller may declare for [SegmentEncoder.encode]. */
object SourceFormats {
    /** 8-bit RGB TIFFs, as written by an engine that declares 8-bit finals. */
    val EIGHT_BIT: Set<String> = setOf("rgb24")
}
