package io.github.brianm998.keylapse.core.suggest

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.roundToInt

/** Tunable values of the keyframe suggestion. Values are [TESTED] on one real sequence and engine (docs/results/suggested-keyframes.md). */
data class SuggestOptions(
    /** Longest allowed gap between neighbouring keyframes, in frames. */
    val maxGap: Int = 250,
    /** Brightness change, in stops, that calls for another keyframe. */
    val brightnessLimit: Double = 1.0,
    /** Colour change, in stops, that calls for another keyframe. */
    val colourLimit: Double = 1.0,
    /** Keyframes added for a change are never closer than this many frames. */
    val minGap: Int = 12,
    /** Ceiling on the number of keyframes; not a target. */
    val maximum: Int? = null,
    /** Divides both limits: higher gives more keyframes. */
    val sensitivity: Double = 1.0,
) {
    init {
        require(maxGap >= 1) { "maxGap must be at least 1" }
        require(minGap >= 1) { "minGap must be at least 1" }
        require(brightnessLimit > 0 && colourLimit > 0 && sensitivity > 0) { "limits must be positive" }
        require(maximum == null || maximum >= 2) { "maximum must be at least 2" }
    }
}

enum class KeyframeReason { End, Length, Brightness, Colour }

data class PlannedKeyframe(val frame: Int, val reason: KeyframeReason)

sealed interface PlannerStep {
    /** Measure these frames (all of this round, sorted) and call the planner again. */
    data class NeedMeasurements(val frames: List<Int>) : PlannerStep

    /** The finished plan, sorted by frame. */
    data class Plan(val keyframes: List<PlannedKeyframe>) : PlannerStep
}

/**
 * Chooses which frames get suggested keyframes. A pure step function: the caller measures frames
 * and passes every signature known so far. A frame present with a null value is unmeasurable and
 * takes part by length only.
 */
object KeyframePlanner {
    /**
     * [exposure] is the camera exposure (EV at ISO 100) per frame, NaN where unknown; null means no metadata.
     * It only ever adds keyframes the pictures alone could not show.
     */
    fun step(
        frameCount: Int,
        options: SuggestOptions,
        signatures: Map<Int, FrameSignature?>,
        exposure: DoubleArray? = null,
    ): PlannerStep {
        require(frameCount >= 1) { "frameCount must be at least 1" }
        if (frameCount == 1) return PlannerStep.Plan(listOf(PlannedKeyframe(0, KeyframeReason.End)))
        val base = firstGuess(frameCount, options)
        val anchors = sortedMapOf<Int, KeyframeReason>()
        while (true) {
            val plan = when (val r = solve(base, anchors, options, signatures)) {
                is PlannerStep.NeedMeasurements -> return r
                is PlannerStep.Plan -> r
            }
            if (exposure == null) return plan
            val ask = sortedSetOf<Int>()
            var total = plan.keyframes.size
            var added = false
            for ((x, y) in plan.keyframes.zipWithNext()) {
                val c = exposureCandidate(x.frame, y.frame, options, exposure) ?: continue
                if (c !in signatures) { ask.add(c); continue }
                val sc = signatures[c] ?: continue
                if (total >= (options.maximum ?: Int.MAX_VALUE)) continue
                val s1 = signatures[x.frame]
                val s2 = signatures[y.frame]
                val r1 = s1?.let { reasonOf(sc, it, options) }
                val r2 = s2?.let { reasonOf(sc, it, options) }
                val best = listOfNotNull(r1, r2).maxByOrNull { it.first } ?: continue
                if (best.first <= 1.0) continue
                anchors[c] = best.second
                total++
                added = true
            }
            if (added) continue
            return if (ask.isEmpty()) plan else PlannerStep.NeedMeasurements(ask.toList())
        }
    }

    /** Score (1.0 = at the limit) and reason of the difference between two signatures. */
    private fun reasonOf(a: FrameSignature, b: FrameSignature, o: SuggestOptions): Pair<Double, KeyframeReason> {
        val d = a.differenceTo(b)
        val bs = d.brightness / (o.brightnessLimit / o.sensitivity)
        val cs = d.colour / (o.colourLimit / o.sensitivity)
        return maxOf(bs, cs) to (if (bs >= cs) KeyframeReason.Brightness else KeyframeReason.Colour)
    }

    /**
     * The frame strictly between [a] and [b] (at least minGap from both) whose camera exposure differs most from
     * both ends, if that is more than [EXPOSURE_STOPS]. Needs known exposure at both ends.
     */
    private fun exposureCandidate(a: Int, b: Int, o: SuggestOptions, exposure: DoubleArray): Int? {
        val ea = exposure.getOrNull(a)?.takeIf { it.isFinite() } ?: return null
        val eb = exposure.getOrNull(b)?.takeIf { it.isFinite() } ?: return null
        var best = -1
        var bestDiff = EXPOSURE_STOPS
        for (f in a + o.minGap..b - o.minGap) {
            val e = exposure.getOrNull(f)?.takeIf { it.isFinite() } ?: continue
            val diff = minOf(abs(e - ea), abs(e - eb))
            if (diff > bestDiff) { bestDiff = diff; best = f }
        }
        return if (best >= 0) best else null
    }

    private fun solve(
        base: List<Int>,
        anchors: Map<Int, KeyframeReason>,
        options: SuggestOptions,
        signatures: Map<Int, FrameSignature?>,
    ): PlannerStep {
        val guess = (base + anchors.keys).distinct().sorted()

        // Round 1: expand every possible split with what is known; ask for what is missing.
        val needed = sortedSetOf<Int>()
        guess.filter { it !in signatures }.forEach { needed.add(it) }
        val stack = ArrayDeque<Pair<Int, Int>>()
        for (k in 0 until guess.size - 1) stack.add(guess[k] to guess[k + 1])
        while (stack.isNotEmpty()) {
            val (a, b) = stack.removeLast()
            val split = evaluate(a, b, options, signatures) ?: continue
            val mid = split.mid
            if (mid !in signatures) {
                needed.add(mid)
            } else {
                stack.add(a to mid)
                stack.add(mid to b)
            }
        }
        if (needed.isNotEmpty()) return PlannerStep.NeedMeasurements(needed.toList())

        // Everything reachable is measured: take splits, strongest first, within the ceiling.
        val kept = sortedMapOf<Int, KeyframeReason>()
        for ((i, f) in guess.withIndex()) {
            kept[f] = if (i == 0 || i == guess.size - 1) KeyframeReason.End else anchors[f] ?: KeyframeReason.Length
        }
        var candidates = (0 until guess.size - 1).map { guess[it] to guess[it + 1] }
        while (kept.size < (options.maximum ?: Int.MAX_VALUE)) {
            val best = candidates
                .mapNotNull { (a, b) -> evaluate(a, b, options, signatures)?.let { Triple(a, b, it) } }
                .minWithOrNull(
                    compareByDescending<Triple<Int, Int, Split>> { it.third.score }
                        .thenByDescending { it.second - it.first }
                        .thenBy { it.first },
                ) ?: break
            val (a, b, split) = best
            kept[split.mid] = split.reason
            candidates = candidates - (a to b) + (a to split.mid) + (split.mid to b)
        }
        return PlannerStep.Plan(kept.map { PlannedKeyframe(it.key, it.value) })
    }

    /** [DESIGN] Camera exposure change, in stops, from both neighbours that is worth measuring. */
    private const val EXPOSURE_STOPS = 1.0

    private class Split(val mid: Int, val score: Double, val reason: KeyframeReason)

    /** The split of the pair (a, b), or null if either is unmeasured, unmeasurable, fine or too short. */
    private fun evaluate(a: Int, b: Int, o: SuggestOptions, sigs: Map<Int, FrameSignature?>): Split? {
        val mid = a + (b - a) / 2
        if (mid - a < o.minGap || b - mid < o.minGap) return null
        val sa = sigs[a] ?: return null
        val sb = sigs[b] ?: return null
        val d = sa.differenceTo(sb)
        val bs = d.brightness / (o.brightnessLimit / o.sensitivity)
        val cs = d.colour / (o.colourLimit / o.sensitivity)
        val score = maxOf(bs, cs)
        if (score <= 1.0) return null
        return Split(mid, score, if (bs >= cs) KeyframeReason.Brightness else KeyframeReason.Colour)
    }

    private fun firstGuess(frameCount: Int, o: SuggestOptions): List<Int> {
        var total = ceil((frameCount - 1).toDouble() / o.maxGap).toInt() + 1
        if (o.maximum != null) total = minOf(total, maxOf(2, o.maximum / 2))
        val last = frameCount - 1
        return (0 until total).map { i -> if (i == total - 1) last else (i.toDouble() * last / (total - 1)).roundToInt() }
            .distinct().sorted()
    }
}
