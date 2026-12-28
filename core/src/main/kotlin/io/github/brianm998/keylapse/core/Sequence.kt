package io.github.brianm998.keylapse.core

import java.time.Instant

/** Metadata of one source frame. Every field except the file name may be missing. */
data class FrameInfo(
    val fileName: String,
    val captureTime: Instant? = null,
    val camera: String? = null,
    val width: Int? = null,
    val height: Int? = null,
    val iso: Int? = null,
    val shutterSeconds: Double? = null,
    val aperture: Double? = null,
)

/** A 1-based inclusive range of frames, such as 1-100. */
data class FrameRange(val first: Int, val last: Int) {
    init {
        require(first >= 1) { "frame numbers start at 1: $first" }
        require(last >= first) { "range end $last is before its start $first" }
    }

    override fun toString() = "$first-$last"
}

/** Frames ordered by capture time, then file name; frames without a time come last, by name. */
class Sequence(frames: List<FrameInfo>) {
    val frames: List<FrameInfo> = frames.sortedWith(
        compareBy<FrameInfo> { it.captureTime == null }
            .thenBy { it.captureTime }
            .thenBy { it.fileName },
    )

    val size: Int get() = frames.size

    /** The frame at a 1-based [number]. */
    fun frame(number: Int): FrameInfo {
        require(number in 1..size) { "frame $number is outside 1-$size" }
        return frames[number - 1]
    }

    fun contains(range: FrameRange): Boolean = range.last <= size

    /** Returns [range] if it fits this sequence; throws otherwise. */
    fun validate(range: FrameRange): FrameRange {
        require(contains(range)) { "range $range is outside the sequence of $size frames" }
        return range
    }

    /** Parses "5" or "1-100" and validates it against this sequence. */
    fun parseRange(text: String): FrameRange {
        val parts = text.trim().split("-")
        val nums = parts.map { it.trim().toIntOrNull() ?: throw IllegalArgumentException("not a frame range: '$text'") }
        val range = when (nums.size) {
            1 -> FrameRange(nums[0], nums[0])
            2 -> FrameRange(nums[0], nums[1])
            else -> throw IllegalArgumentException("not a frame range: '$text'")
        }
        return validate(range)
    }
}
