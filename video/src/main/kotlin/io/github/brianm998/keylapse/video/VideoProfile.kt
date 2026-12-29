package io.github.brianm998.keylapse.video

/** A frame rate as an exact fraction, so 30000/1001 is never rounded. */
data class FrameRate(val numerator: Int, val denominator: Int = 1) {
    init {
        require(numerator > 0 && denominator > 0) { "Frame rate must be positive: $numerator/$denominator" }
    }

    /** The form FFmpeg accepts: `24` or `30000/1001`. */
    val text: String get() = if (denominator == 1) "$numerator" else "$numerator/$denominator"

    fun sameAs(other: FrameRate): Boolean =
        numerator.toLong() * other.denominator == other.numerator.toLong() * denominator

    companion object {
        /** Parses ffprobe's `24/1`, `30000/1001` or `24`. Null when it is not a positive fraction. */
        fun parse(text: String): FrameRate? {
            val parts = text.trim().split('/')
            if (parts.size > 2) return null
            val n = parts[0].toIntOrNull() ?: return null
            val d = if (parts.size == 2) parts[1].toIntOrNull() ?: return null else 1
            return if (n > 0 && d > 0) FrameRate(n, d) else null
        }
    }
}

/** Colour tags written to and expected from a video stream. */
data class ColorTags(val primaries: String, val transfer: String, val matrix: String, val range: String) {
    companion object {
        val REC709_TV = ColorTags("bt709", "bt709", "bt709", "tv")
    }
}

/**
 * How one codec is written: the codec arguments, the pixel format the frames must end in and
 * what a probe must report afterwards.
 */
data class VideoProfile(
    val id: String,
    val codecName: String,
    val pixelFormat: String,
    val codecArgs: List<String>,
    val tags: ColorTags,
    /** The scale filter's colour options, before `format=`. */
    val scaleOptions: String,
    /**
     * The pixel formats the source images may have, or the encode is refused. Either byte order
     * of 16-bit RGB is accepted: byte order does not change depth.
     */
    val acceptedSourceFormats: Set<String> = setOf("rgb48le", "rgb48be"),
    val extension: String = "mov",
) {
    companion object {
        /** ProRes 422 HQ, 10-bit 4:2:2, Rec. 709, limited range (guide section 7) [TESTED]. */
        val PRORES_422_HQ = VideoProfile(
            id = "prores-422-hq",
            codecName = "prores",
            pixelFormat = "yuv422p10le",
            codecArgs = listOf("-c:v", "prores_ks", "-profile:v", "3"),
            tags = ColorTags.REC709_TV,
            scaleOptions = "out_color_matrix=bt709:out_range=tv:flags=accurate_rnd+full_chroma_int",
        )
        val PRORES_4444 = PRORES_422_HQ.copy(
            id = "prores-4444", pixelFormat = "yuv444p12le",
            codecArgs = listOf("-c:v", "prores_ks", "-profile:v", "4"),
        )
        val HEVC = PRORES_422_HQ.copy(
            id = "hevc", codecName = "hevc", pixelFormat = "yuv420p10le",
            codecArgs = listOf("-c:v", "libx265", "-crf", "16", "-tag:v", "hvc1"),
            acceptedSourceFormats = setOf(PRORES_4444.pixelFormat),
        )
        val exports = listOf(PRORES_422_HQ, PRORES_4444, HEVC)
    }
}
