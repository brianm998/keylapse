package io.github.brianm998.keylapse.core.suggest

import kotlin.math.abs
import kotlin.math.pow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class KeyframePlannerTest {
    private fun image(r: Float, g: Float, b: Float, n: Int = 100) =
        FloatArray(n * 3) { when (it % 3) { 0 -> r; 1 -> g; else -> b } }

    private fun sig(r: Float, g: Float, b: Float) = FrameSignature.measure(image(r, g, b), 10, 10)

    private fun gray(stops: Double) = (0.18 * 2.0.pow(stops)).let { lin ->
        val s = if (lin <= 0.0031308) lin * 12.92 else 1.055 * lin.pow(1 / 2.4) - 0.055
        sig(s.toFloat(), s.toFloat(), s.toFloat())
    }

    /** Runs the planner against a signature function, returning the plan and the frames it asked for. */
    private fun run(
        n: Int,
        o: SuggestOptions = SuggestOptions(),
        unmeasurable: Set<Int> = emptySet(),
        exposure: DoubleArray? = null,
        f: (Int) -> FrameSignature,
    ): Pair<List<PlannedKeyframe>, Set<Int>> {
        val known = HashMap<Int, FrameSignature?>()
        val asked = HashSet<Int>()
        repeat(100) {
            when (val s = KeyframePlanner.step(n, o, known, exposure)) {
                is PlannerStep.NeedMeasurements -> s.frames.forEach {
                    assertTrue(it !in known, "asked again for $it")
                    asked.add(it)
                    known[it] = if (it in unmeasurable) null else f(it)
                }
                is PlannerStep.Plan -> return s.keyframes to asked
            }
        }
        error("did not finish")
    }

    private fun frames(p: List<PlannedKeyframe>) = p.map { it.frame }

    @Test fun oneStopShiftMeasuresOneStop() {
        val d = gray(0.0).differenceTo(gray(1.0))
        assertEquals(1.0, d.brightness, 0.15)
        assertEquals(0.0, d.colour, 1e-9)
    }

    @Test fun steadySequencesGetLengthKeyframes() {
        val s = gray(0.0)
        assertEquals(1, run(1) { s }.first.size)
        assertEquals(2, run(2) { s }.first.size)
        assertEquals(2, run(100) { s }.first.size)
        assertEquals(5, run(832) { s }.first.size)
        assertEquals(9, run(2000) { s }.first.size)
    }

    @Test fun endsAreAlwaysInAndSorted() {
        val (p, _) = run(1000) { gray(if (it in 400..600) -(it - 400) / 50.0 else 0.0) }
        val f = frames(p)
        assertEquals(0, f.first()); assertEquals(999, f.last())
        assertEquals(f.sorted().distinct(), f)
    }

    @Test fun brightnessChangeGetsKeyframesInChangingPart() {
        val ramp = { i: Int -> gray(-((i - 400).coerceIn(0, 200)) / 50.0) }
        val (p, _) = run(1000, f = ramp)
        val extra = p.filter { it.reason == KeyframeReason.Brightness }.map { it.frame }
        assertTrue(extra.isNotEmpty())
        assertTrue(extra.all { it in 333..666 }, "$extra")
    }

    @Test fun colourOnlyChangeGetsKeyframes() {
        val a = sig(0.5f, 0.5f, 0.5f)
        val b = sig(0.7f, 0.42f, 0.42f)
        val (p, _) = run(1000) { if (it < 400) a else if (it > 600) b else if (it < 500) a else b }
        assertTrue(p.any { it.reason == KeyframeReason.Colour })
        assertTrue(p.filter { it.reason == KeyframeReason.Colour }.all { it.frame in 333..666 })
    }

    @Test fun singleFrameJumpRespectsMinGap() {
        val lo = gray(0.0); val hi = gray(-4.0)
        val o = SuggestOptions(minGap = 12)
        val (p, _) = run(400, o) { if (it == 150) hi else lo }
        val f = frames(p)
        for (k in 0 until f.size - 1) assertTrue(f[k + 1] - f[k] >= 12, "$f")
    }

    @Test fun maximumIsNeverExceededAndBiggestServedFirst() {
        // Larger change near frame 700 than near 300.
        val f = { i: Int -> gray(if (i < 300) 0.0 else if (i < 700) -1.5 else -5.0) }
        for (m in 2..8) {
            val (p, _) = run(1000, SuggestOptions(maximum = m), f = f)
            assertTrue(p.size <= m, "max $m got ${p.size}")
        }
        val (p, _) = run(1000, SuggestOptions(maximum = 4), f = f)
        assertTrue(p.any { it.frame in 650..750 }, "${frames(p)}")
        val steady = gray(0.0)
        assertTrue(run(1000, SuggestOptions(maximum = 50)) { steady }.first.size < 50)
    }

    @Test fun deterministicAndUnmeasurableByLengthOnly() {
        val f = { i: Int -> gray(-i / 100.0) }
        assertEquals(run(1000, f = f), run(1000, f = f))
        val (p, _) = run(1000, unmeasurable = setOf(0, 999)) { gray(0.0) }
        assertEquals(listOf(0, 999), frames(p).filter { it == 0 || it == 999 })
        assertTrue(p.all { it.reason == KeyframeReason.End || it.reason == KeyframeReason.Length })
    }

    @Test fun darkFrameHasNoColourEvidence() {
        val dark = sig(0f, 0f, 0f)
        assertEquals(null, dark.redGreen)
        assertEquals(0.0, dark.differenceTo(sig(0.5f, 0.4f, 0.3f)).colour, 1e-9)
        assertTrue(abs(dark.differenceTo(gray(0.0)).brightness) > 0.0)
    }

    private val night = { i: Int -> if (i in 300..450) gray(-4.0) else gray(0.0) }
    private val nightEv = DoubleArray(1000) { if (it in 300..450) 14.0 else 10.0 }

    @Test fun exposureCatchesNightBetweenAlikeEnds() {
        val without = run(1000, f = night).first
        assertTrue(without.none { it.frame in 300..450 }, "missed without metadata")
        val (p, asked) = run(1000, exposure = nightEv, f = night)
        assertTrue(p.any { it.frame in 300..450 && it.reason == KeyframeReason.Brightness }, "${frames(p)}")
        assertTrue(asked.size < 60, "only few frames measured: ${asked.size}")
    }

    @Test fun exposureChangeWithAlikePicturesAddsNothing() {
        val steady = gray(0.0)
        val base = run(1000) { steady }.first
        assertEquals(base, run(1000, exposure = nightEv) { steady }.first)
    }

    @Test fun missingMetadataIsHarmless() {
        val base = run(1000, f = night).first
        assertEquals(base, run(1000, exposure = DoubleArray(1000) { Double.NaN }, f = night).first)
        val partial = DoubleArray(1000) { if (it % 2 == 0) Double.NaN else nightEv[it] }
        run(1000, exposure = partial, f = night)
        run(1000, exposure = DoubleArray(10), f = night)
    }

    @Test fun thirdStopStepsAddNothing() {
        val ev = DoubleArray(1000) { 10.0 + (it % 2) / 3.0 }
        assertEquals(run(1000, f = night).first, run(1000, exposure = ev, f = night).first)
    }

    @Test fun exposureKeyframesRespectMaximumAndMinGap() {
        val capped = run(1000, SuggestOptions(maximum = 5), exposure = nightEv, f = night).first
        assertTrue(capped.size <= 5)
        val p = run(1000, SuggestOptions(minGap = 100), exposure = nightEv, f = night).first
        assertTrue(p.filter { it.reason == KeyframeReason.Brightness }.all { x ->
            p.filter { it !== x }.all { abs(it.frame - x.frame) >= 100 || it.reason == KeyframeReason.Length || it.reason == KeyframeReason.End }
        })
    }
}
