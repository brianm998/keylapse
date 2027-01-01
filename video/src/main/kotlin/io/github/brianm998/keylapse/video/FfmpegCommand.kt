package io.github.brianm998.keylapse.video

import java.nio.file.Path

/** The numbered images of one segment: `dir/pattern` with `%0Nd`, [count] files from [startNumber]. */
data class ImageSequence(val directory: Path, val pattern: String, val startNumber: Int, val count: Int) {
    init {
        require(Regex(".*%0?\\d*d.*").matches(pattern) && !pattern.contains('/') && !pattern.contains('\\')) {
            "Pattern must be a file name with a %0Nd number: $pattern"
        }
        require(startNumber >= 0) { "startNumber must not be negative" }
        require(count > 0) { "count must be positive" }
    }

    fun file(number: Int): Path = directory.resolve(pattern.format(number))

    val first: Path get() = file(startNumber)
    val all: List<Path> get() = (startNumber until startNumber + count).map(::file)
}

/** Builds argument lists. Nothing here runs anything, and nothing is a shell string. */
object FfmpegCommand {
    private val quiet = listOf("-hide_banner", "-nostdin", "-v", "error")

    /** Key=value progress on stdout, about once a second; errors still go to stderr under `-v error`. */
    private val progress = listOf("-progress", "pipe:1", "-nostats")

    /**
     * `scale` to the size, then an explicit `format=` (guide section 7), then `setparams`:
     * FFmpeg 9.1 takes the tags from the filtered frames, so the output options alone left the
     * transfer and primaries unset [TESTED, FFmpeg 9.1, macOS arm64].
     */
    fun filter(profile: VideoProfile, width: Int, height: Int): String {
        val t = profile.tags
        return "scale=$width:$height:${profile.scaleOptions},format=${profile.pixelFormat}," +
            "setparams=color_primaries=${t.primaries}:color_trc=${t.transfer}:colorspace=${t.matrix}:range=${t.range}"
    }

    fun encodeSegment(
        ffmpeg: String,
        images: ImageSequence,
        rate: FrameRate,
        width: Int,
        height: Int,
        profile: VideoProfile,
        output: Path,
    ): List<String> = listOf(ffmpeg) + quiet + progress + listOf(
        "-y",
        "-framerate", rate.text,
        "-start_number", images.startNumber.toString(),
        "-i", images.directory.resolve(images.pattern).toString(),
        "-frames:v", images.count.toString(),
        "-vf", filter(profile, width, height),
    ) + outputArgs(profile, output)

    fun hevc(ffmpeg: String, master: Path, expected: ExpectedVideo, output: Path): List<String> =
        listOf(ffmpeg) + quiet + progress + listOf(
            "-y", "-i", master.toString(),
            "-vf", filter(VideoProfile.HEVC, expected.width, expected.height),
        ) + outputArgs(VideoProfile.HEVC, output)

    private fun outputArgs(profile: VideoProfile, output: Path) = profile.codecArgs + listOf(
        "-color_primaries", profile.tags.primaries,
        "-color_trc", profile.tags.transfer,
        "-colorspace", profile.tags.matrix,
        "-color_range", profile.tags.range,
        "-f", "mov",
        output.toString(),
    )

    fun joinSegments(ffmpeg: String, list: Path, output: Path): List<String> =
        listOf(ffmpeg) + quiet + listOf(
            "-y", "-f", "concat", "-safe", "0", "-i", list.toString(), "-c", "copy", "-f", "mov", output.toString(),
        )

    fun probe(ffprobe: String, file: Path, countFrames: Boolean): List<String> =
        listOf(ffprobe, "-v", "error", "-select_streams", "v:0") +
            (if (countFrames) listOf("-count_frames") else emptyList()) + listOf(
            "-show_entries",
            "stream=codec_name,codec_tag_string,pix_fmt,width,height,r_frame_rate,color_range,color_space,color_transfer," +
                "color_primaries,nb_read_frames",
            "-of", "default=noprint_wrappers=1",
            file.toString(),
        )

    /**
     * One line of a concat list. Single quotes in the name are written `'\''`, and on Windows
     * backslashes become `/` (inside quotes the demuxer takes a backslash literally, and
     * Windows accepts either separator). Newlines cannot be written at all and are refused.
     */
    fun concatEntry(path: String, windows: Boolean = System.getProperty("os.name").startsWith("Windows", true)): String {
        require('\n' !in path && '\r' !in path && '\u0000' !in path) { "A file name with a line break cannot be joined" }
        val p = if (windows) path.replace('\\', '/') else path
        return "file '" + p.replace("'", "'\\''") + "'"
    }
}
