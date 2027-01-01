package io.github.brianm998.keylapse.video

import io.github.brianm998.keylapse.process.JobLog
import io.github.brianm998.keylapse.process.ProcessRunner
import java.nio.file.Files
import java.nio.file.Path

/**
 * Encodes numbered TIFFs or JPEGs into one video segment. FFmpeg reads the files itself, so no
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
         * The only source pixel formats accepted: those of the chosen photo format ([SourceFormats]).
         * Anything else is refused, so a frame in the wrong format is never encoded.
         */
        sourceFormats: Set<String> = SourceFormats.TIFF16,
        /** Called with the number of frames FFmpeg has written so far, from another thread. For display only. */
        onFrames: ((Int) -> Unit)? = null,
    ): VideoOutcome {
        if (width <= 0 || height <= 0) return VideoOutcome.Failed("Size must be positive")
        if (profile == VideoProfile.PRORES_422_HQ && width % 2 != 0) return VideoOutcome.Failed("Width must be even for 4:2:2")
        images.all.firstOrNull { !Files.isRegularFile(it) }?.let { return VideoOutcome.Failed("Missing image $it") }
        val source = prober.probe(images.first, countFrames = false, log)
            ?: return VideoOutcome.Failed("Could not probe ${images.first}")
        val accepted = sourceFormats
        if (source.pixelFormat !in accepted) {
            return VideoOutcome.Failed(
                "Refused: ${images.first.fileName} is ${source.pixelFormat ?: "unknown"}, not ${accepted.joinToString(" or ")}",
            )
        }
        val expected = ExpectedVideo(profile, width, height, rate, images.count)
        return job.run(target, overwrite, expected, log, onFrames) { temp ->
            FfmpegCommand.encodeSegment(ffmpeg, images, rate, width, height, profile, temp)
        }
    }
}

/** The source pixel formats that belong to each photo format, for [SegmentEncoder.encode]. */
object SourceFormats {
    /** 16-bit RGB TIFFs, either byte order. */
    val TIFF16: Set<String> = setOf("rgb48le", "rgb48be")

    /** 8-bit RGB TIFFs. */
    val TIFF8: Set<String> = setOf("rgb24")

    /** JPEGs, as FFmpeg reports them: full-range YUV 4:4:4, 4:2:2 or 4:2:0. */
    val JPEG: Set<String> = setOf("yuvj444p", "yuvj422p", "yuvj420p")
}
