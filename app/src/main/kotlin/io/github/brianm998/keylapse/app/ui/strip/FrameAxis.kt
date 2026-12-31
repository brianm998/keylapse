package io.github.brianm998.keylapse.app.ui.strip

import io.github.brianm998.keylapse.core.FrameInfo
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.log2

/**
 * The frames the views show, in order. [keys] is the sorted list of shown frame numbers, or null when every
 * frame from 1 to [count] is shown (no list is built then). Positions are 0-based.
 */
internal class ShownFrames private constructor(private val keys: IntArray?, count: Int) {
    val size: Int = keys?.size ?: count

    fun frameAt(position: Int): Int = keys?.get(position) ?: (position + 1)

    /** The position of [frame], or -1 when it is hidden. */
    fun positionOf(frame: Int): Int {
        if (keys == null) return if (frame in 1..size) frame - 1 else -1
        val i = keys.binarySearch(frame)
        return if (i >= 0) i else -1
    }

    operator fun contains(frame: Int) = positionOf(frame) >= 0

    override fun equals(other: Any?) = other is ShownFrames && size == other.size &&
        (keys == null) == (other.keys == null) && (keys == null || keys.contentEquals(other.keys!!))

    override fun hashCode() = 31 * size + (keys?.contentHashCode() ?: 0)

    /** The number of shown frames before [frame]; the position of the first shown frame at or after it. */
    fun lowerBound(frame: Int): Int {
        if (keys == null) return (frame - 1).coerceIn(0, size)
        val i = keys.binarySearch(frame)
        return if (i >= 0) i else -i - 1
    }

    /** The position of the shown frame nearest to [frame], the earlier one on a tie; -1 when none is shown. */
    fun nearestPosition(frame: Int): Int {
        if (size == 0) return -1
        val at = positionOf(frame)
        if (at >= 0) return at
        val after = lowerBound(frame)
        if (after == 0) return 0
        if (after >= size) return size - 1
        return if (frame - frameAt(after - 1) <= frameAt(after) - frame) after - 1 else after
    }

    companion object {
        fun all(count: Int) = ShownFrames(null, count)

        /** [frames] sorted and distinct; those outside 1..[count] are dropped. */
        fun of(frames: List<Int>, count: Int) = ShownFrames(frames.filter { it in 1..count }.toIntArray(), count)
    }
}

/** Pixel positions relative to the left edge of the strip (and its curves). [first] is the 1-based position of the first visible item. */
internal data class FrameAxis(val first: Int, val scrollPx: Int, val pitchPx: Int, val shown: ShownFrames) {
    constructor(first: Int, scrollPx: Int, pitchPx: Int, count: Int) : this(first, scrollPx, pitchPx, ShownFrames.all(count))

    init { require(pitchPx > 0 && first in 1..shown.size) }

    val count: Int get() = shown.size

    /** Where the centre of [frame] is, or NaN when the frame is hidden. */
    fun center(frame: Int): Float {
        val position = shown.positionOf(frame)
        return if (position < 0) Float.NaN else centerOfPosition(position)
    }

    fun centerOfPosition(position: Int) = (position + 1 - first + 0.5f) * pitchPx - scrollPx

    fun positionAt(x: Float) = (first - 1 + floor((x + scrollPx) / pitchPx).toInt()).coerceIn(0, shown.size - 1)

    fun frameAt(x: Float) = shown.frameAt(positionAt(x))
}

internal fun exposureStep(before: FrameInfo?, after: FrameInfo?): Boolean {
    fun FrameInfo.light(): Double? {
        val seconds = shutterSeconds?.takeIf { it > 0 } ?: return null
        val speed = iso?.takeIf { it > 0 } ?: return null
        return log2(seconds * speed / 100)
    }
    val delta = (after?.light() ?: return false) - (before?.light() ?: return false)
    val a = before.aperture
    val b = after.aperture
    val stops = if (a != null && b != null && a > 0 && b > 0) 2 * log2(b / a) else 0.0
    return abs(delta - stops) > 0.1
}
