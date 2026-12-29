package io.github.brianm998.keylapse.render

import io.github.brianm998.keylapse.process.JobLog
import io.github.brianm998.keylapse.video.*
import java.nio.file.Path

/** Done must carry the counting probe of the file just written. */
interface RenderEncoder {
    suspend fun hevcUnavailableReason(): String? = "HEVC unavailable. This encoder does not support libx265."
    suspend fun transcode(master: Path, expected: ExpectedVideo, target: Path): VideoOutcome =
        VideoOutcome.Failed("HEVC unavailable")

    /** [extraSourceFormats] are source pixel formats accepted besides 16-bit RGB, e.g. [SourceFormats.EIGHT_BIT]. */
    suspend fun encode(
        images: ImageSequence,
        expected: ExpectedVideo,
        target: Path,
        extraSourceFormats: Set<String> = emptySet(),
    ): VideoOutcome
    suspend fun join(segments: List<Segment>, expected: ExpectedVideo, target: Path): VideoOutcome
}

class ProResEncoder(private val ffmpeg: String, private val ffprobe: String) : RenderEncoder {
    private val hevc = HevcEncoder(ffmpeg, ffprobe)

    override suspend fun hevcUnavailableReason() = hevc.unavailableReason()

    override suspend fun transcode(master: Path, expected: ExpectedVideo, target: Path) =
        log(target).use { hevc.encode(master, expected, target, it) }

    override suspend fun encode(images: ImageSequence, expected: ExpectedVideo, target: Path, extraSourceFormats: Set<String>) =
        log(target).use {
            SegmentEncoder(ffmpeg, ffprobe, expected.profile).encode(
                images, expected.rate, expected.width, expected.height, target, it,
                extraSourceFormats = extraSourceFormats,
            )
        }

    override suspend fun join(segments: List<Segment>, expected: ExpectedVideo, target: Path) =
        log(target).use {
            Joiner(ffmpeg, ffprobe, expected.profile)
                .join(segments, expected.rate, expected.width, expected.height, target, it)
        }

    private fun log(target: Path) = JobLog(target.resolveSibling("${target.fileName}.log"))
}
