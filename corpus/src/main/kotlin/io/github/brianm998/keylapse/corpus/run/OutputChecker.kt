package io.github.brianm998.keylapse.corpus.run

import io.github.brianm998.keylapse.engine.OutputProbe
import io.github.brianm998.keylapse.engine.ProbeResult
import io.github.brianm998.keylapse.video.ExpectedVideo
import io.github.brianm998.keylapse.video.ProbeParser
import io.github.brianm998.keylapse.video.StreamInfo
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

/** Looks at what a render wrote, whatever its exit code said. Problems are worded without file names. */
object OutputChecker {
    private const val MAX_LISTED = 5
    private val NUMBERED = Regex("""_(\d{5,})\.[A-Za-z0-9]+""")

    /** Every image for [frames] (the frame numbers of the sequence) exists, opens, has the size and the bit depth, and there are no others. */
    fun images(dir: Path, frames: IntRange, width: Int, height: Int, bits: Int): List<String> {
        if (!Files.isDirectory(dir, NOFOLLOW_LINKS)) return listOf("the photo folder was not made")
        val files = Files.newDirectoryStream(dir).use { s -> s.filter { Files.isRegularFile(it, NOFOLLOW_LINKS) } }
        val byFrame = HashMap<Int, Path>()
        var unnumbered = 0
        for (f in files) {
            val n = NUMBERED.findAll(f.fileName.toString()).lastOrNull()?.groupValues?.get(1)?.toIntOrNull()
            if (n == null) unnumbered++ else byFrame[n] = f
        }
        val problems = ArrayList<String>()
        for (n in frames) {
            val file = byFrame[n]
            if (file == null) {
                problems += "the image for frame $n is missing"
                continue
            }
            when (val probe = OutputProbe.probe(file)) {
                is ProbeResult.Invalid -> problems += "the image for frame $n does not open: ${probe.reason.withoutName(file)}"
                is ProbeResult.Ok -> {
                    val info = probe.info
                    if (info.width != width || info.height != height) {
                        problems += "the image for frame $n is ${info.width}x${info.height}, expected ${width}x$height"
                    }
                    if (info.bitsPerSample != bits) {
                        problems += "the image for frame $n is ${info.bitsPerSample}-bit, expected $bits-bit"
                    }
                }
            }
        }
        val expectedCount = frames.last - frames.first + 1
        if (files.size != expectedCount) problems += "${files.size} images were written, expected $expectedCount"
        if (unnumbered > 0 && files.size == expectedCount) problems += "$unnumbered images have no frame number in their name"
        return limited(problems)
    }

    /** The video exists, is not empty and [info] (from a counting probe) matches [expected]: frame count, size, pixel format and the rest. */
    fun video(file: Path?, info: StreamInfo?, expected: ExpectedVideo): List<String> {
        if (file == null || !Files.isRegularFile(file, NOFOLLOW_LINKS)) return listOf("the video was not made")
        if (Files.size(file) == 0L) return listOf("the video is empty")
        if (info == null) return listOf("the video cannot be read by ffprobe")
        return limited(ProbeParser.mismatches(info, expected).map { "the video: $it" })
    }

    private fun String.withoutName(file: Path) = replace(file.fileName.toString(), "the file").replace(file.toString(), "the file")

    private fun limited(problems: List<String>): List<String> =
        if (problems.size <= MAX_LISTED) problems else problems.take(MAX_LISTED) + "and ${problems.size - MAX_LISTED} more problems"
}
