package io.github.brianm998.keylapse.render

import io.github.brianm998.keylapse.process.JobLog
import io.github.brianm998.keylapse.video.*
import java.nio.file.Path

/** Done must carry the counting probe of the file just written. */
interface RenderEncoder {
    suspend fun encode(images: ImageSequence, expected: ExpectedVideo, target: Path): VideoOutcome
    suspend fun join(segments: List<Segment>, expected: ExpectedVideo, target: Path): VideoOutcome
}

class ProResEncoder(ffmpeg: String, ffprobe: String) : RenderEncoder {
    private val encoder = SegmentEncoder(ffmpeg, ffprobe)
    private val joiner = Joiner(ffmpeg, ffprobe)

    override suspend fun encode(images: ImageSequence, expected: ExpectedVideo, target: Path) =
        log(target).use { encoder.encode(images, expected.rate, expected.width, expected.height, target, it) }

    override suspend fun join(segments: List<Segment>, expected: ExpectedVideo, target: Path) =
        log(target).use { joiner.join(segments, expected.rate, expected.width, expected.height, target, it) }

    private fun log(target: Path) = JobLog(target.resolveSibling("${target.fileName}.log"))
}
