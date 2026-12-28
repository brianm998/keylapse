package io.github.brianm998.keylapse.app.ui.strip

import io.github.brianm998.keylapse.core.FrameInfo
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.log2

/** Pixel positions relative to the left edge of the strip (and its curves). */
internal data class FrameAxis(val first: Int, val scrollPx: Int, val pitchPx: Int, val count: Int) {
    init { require(pitchPx > 0 && first in 1..count) }

    fun center(frame: Int) = (frame - first + 0.5f) * pitchPx - scrollPx
    fun frameAt(x: Float) = (first + floor((x + scrollPx) / pitchPx).toInt()).coerceIn(1, count)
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
