package io.github.brianm998.keylapse.core.corpus

import io.github.brianm998.keylapse.core.ControlKey
import io.github.brianm998.keylapse.core.Curve
import io.github.brianm998.keylapse.core.KeyframeLayer
import io.github.brianm998.keylapse.core.ResolvedFrame
import io.github.brianm998.keylapse.core.SettingsLayers
import io.github.brianm998.keylapse.core.resolveFrame
import java.security.MessageDigest

/** Rules for test sequences and test cases [DESIGN]. Pure logic: hashing of files happens in the `corpus` module. */
object SequenceId {
    private val sha256 = Regex("[0-9a-f]{64}")

    fun isHash(text: String): Boolean = sha256.matches(text)

    /**
     * SHA-256 over the ordered frame hashes, each followed by a newline, as lowercase hex.
     * File names, paths, dates and camera data are not part of it, so the same photos give the same ID anywhere.
     */
    fun of(frameHashes: List<String>): String {
        require(frameHashes.isNotEmpty()) { "a sequence needs at least one frame" }
        for ((i, h) in frameHashes.withIndex()) {
            require(isHash(h)) { "frame ${i + 1} has no valid SHA-256 hash (64 lowercase hex digits): '$h'" }
        }
        val digest = MessageDigest.getInstance("SHA-256")
        for (h in frameHashes) digest.update((h + "\n").toByteArray(Charsets.US_ASCII))
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}

/** Frames (1-based, sorted) where any control has a keyframe. Refuses keyframes outside 1..[frameCount]. */
fun keypoints(layer: KeyframeLayer, frameCount: Int): List<Int> {
    val frames = layer.byControl.values.flatMap { k -> k.frames.map { it.frame } }.toSortedSet()
    for (f in frames) {
        require(f in 1..frameCount) { "keyframe at frame $f is outside the sequence (1..$frameCount)" }
    }
    return frames.toList()
}

/** Refuses a sequence whose first or last frame has no keypoint. [what] names the settings in the message. */
fun requireEndKeypoints(layer: KeyframeLayer, frameCount: Int, what: String = "the sequence") {
    require(frameCount >= 2) { "$what needs at least 2 frames, has $frameCount" }
    val points = keypoints(layer, frameCount)
    require(1 in points) { "$what has no keypoint at its first frame (frame 1)" }
    require(frameCount in points) { "$what has no keypoint at its last frame (frame $frameCount)" }
}

/** A frame range of a sequence, from keypoint [start] to keypoint [end]. */
data class CorpusCase(val start: Int, val end: Int, val active: Boolean = true) {
    /** Refuses the case unless 1 <= start <= end <= [frameCount] and both ends are in [keypoints]. */
    fun validate(frameCount: Int, keypoints: Collection<Int>) {
        require(start <= end) { "case ends before it starts: start $start is after end $end (keypoints reversed)" }
        require(start >= 1) { "case start $start is before the first frame" }
        require(end <= frameCount) { "case end $end is after the last frame ($frameCount)" }
        require(start in keypoints) { "case start $start is not a keypoint (a frame with a keyframe)" }
        require(end in keypoints) { "case end $end is not a keypoint (a frame with a keyframe)" }
    }

    companion object {
        /** The default case: the whole sequence. */
        fun wholeSequence(frameCount: Int): CorpusCase = CorpusCase(1, frameCount, true)
    }
}

/**
 * Resolves the frames of [case] with the settings of the WHOLE sequence. Keyframes are never cut or renumbered,
 * because interpolation depends on the neighbouring keyframes outside the range.
 */
fun resolveCase(
    case: CorpusCase,
    layers: SettingsLayers,
    controls: List<ControlKey>,
    ranges: Map<String, ClosedFloatingPointRange<Double>> = emptyMap(),
    curve: Curve = Curve.MONOTONE_CUBIC,
): List<ResolvedFrame> = (case.start..case.end).map { resolveFrame(layers, it, controls, ranges, curve) }

/** Size class from the frame count [DESIGN: thresholds chosen here, about 20 / 200 / 1000 to 2000 frames]. */
enum class SizeClass {
    SMALL, MEDIUM, LONG;

    companion object {
        fun of(frameCount: Int): SizeClass {
            require(frameCount >= 1) { "frame count must be positive: $frameCount" }
            return when {
                frameCount < 100 -> SMALL
                frameCount < 500 -> MEDIUM
                else -> LONG
            }
        }
    }
}

/** Resolution class from the picture size, in megapixels of the sensor classes 12, 24 and 42 [DESIGN]. */
enum class ResolutionClass(val megapixels: Int) {
    MP12(12), MP24(24), MP42(42);

    companion object {
        fun of(width: Int, height: Int): ResolutionClass {
            require(width > 0 && height > 0) { "picture size must be positive: ${width}x$height" }
            val pixels = width.toLong() * height
            return when {
                pixels < 18_000_000L -> MP12
                pixels < 33_000_000L -> MP24
                else -> MP42
            }
        }
    }
}

private val LABEL = Regex("seq-(12|24|42)mp-\\d{2,}")

/** A neutral label such as `seq-24mp-01`: no place, date or owner. The number must match the resolution class. */
fun requireNeutralLabel(label: String, resolution: ResolutionClass) {
    val m = LABEL.matchEntire(label)
        ?: throw IllegalArgumentException("label '$label' must look like seq-24mp-01 (resolution class and number only)")
    require(m.groupValues[1].toInt() == resolution.megapixels) {
        "label '$label' says ${m.groupValues[1]} MP but the picture size is in the ${resolution.megapixels} MP class"
    }
}
