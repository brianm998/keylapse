package io.github.brianm998.keylapse.render

import io.github.brianm998.keylapse.process.JobLog
import io.github.brianm998.keylapse.video.*
import java.nio.file.Path

/** Done must carry the counting probe of the file just written. */
interface RenderEncoder {
    suspend fun hevcUnavailableReason(): String? = "HEVC unavailable. This encoder does not support libx265."
    suspend fun transcode(master: Path, expected: ExpectedVideo, target: Path): VideoOutcome =
        VideoOutcome.Failed("HEVC unavailable")

    /** [sourceFormats] are the only source pixel formats accepted, e.g. [SourceFormats.TIFF16]. */
    suspend fun encode(
        images: ImageSequence,
        expected: ExpectedVideo,
        target: Path,
        sourceFormats: Set<String> = SourceFormats.TIFF16,
    ): VideoOutcome
    suspend fun join(segments: List<Segment>, expected: ExpectedVideo, target: Path): VideoOutcome
}

class ProResEncoder(private val ffmpeg: String, private val ffprobe: String) : RenderEncoder {
    private val hevc = HevcEncoder(ffmpeg, ffprobe)

    override suspend fun hevcUnavailableReason() = hevc.unavailableReason()

    override suspend fun transcode(master: Path, expected: ExpectedVideo, target: Path) =
        log(target).use { hevc.encode(master, expected, target, it) }

    override suspend fun encode(images: ImageSequence, expected: ExpectedVideo, target: Path, sourceFormats: Set<String>) =
        log(target).use {
            SegmentEncoder(ffmpeg, ffprobe, expected.profile).encode(
                images, expected.rate, expected.width, expected.height, target, it,
                sourceFormats = sourceFormats,
            )
        }

    override suspend fun join(segments: List<Segment>, expected: ExpectedVideo, target: Path) =
        log(target).use {
            Joiner(ffmpeg, ffprobe, expected.profile)
                .join(segments, expected.rate, expected.width, expected.height, target, it)
        }

    private fun log(target: Path) = JobLog(target.resolveSibling("${target.fileName}.log"))
}
