package io.github.brianm998.keylapse.core.corpus

import io.github.brianm998.keylapse.core.BaseLayer
import io.github.brianm998.keylapse.core.ControlKey
import io.github.brianm998.keylapse.core.InterpolationKind
import io.github.brianm998.keylapse.core.Keyframe
import io.github.brianm998.keylapse.core.KeyframeLayer
import io.github.brianm998.keylapse.core.Keyframes
import io.github.brianm998.keylapse.core.SettingValue
import io.github.brianm998.keylapse.core.SettingsLayers
import io.github.brianm998.keylapse.core.resolveAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class CorpusModelTest {
    private val exposure = ControlKey("exposure", InterpolationKind.LINEAR, SettingValue.Numeric(0.0))
    private val temp = ControlKey("temperature", InterpolationKind.MIRED, SettingValue.Numeric(5500.0))

    private fun num(v: Double) = SettingValue.Numeric(v)

    private val layer = KeyframeLayer(
        listOf(
            Keyframes(exposure, listOf(1, 10, 20, 40).zip(listOf(0.0, 1.0, -0.5, 2.0)).map { Keyframe(it.first, num(it.second)) }),
            Keyframes(temp, listOf(1, 20, 40).zip(listOf(5000.0, 6500.0, 4000.0)).map { Keyframe(it.first, num(it.second)) }),
        ),
    )

    @Test
    fun keypointsAreSortedUnionOfKeyframes() {
        assertEquals(listOf(1, 10, 20, 40), keypoints(layer, 40))
    }

    @Test
    fun keyframeOutsideSequenceIsRefused() {
        val e = assertFailsWith<IllegalArgumentException> { keypoints(layer, 30) }
        assertTrue("frame 40" in e.message!!)
    }

    @Test
    fun missingEndsAreNamed() {
        val noFirst = KeyframeLayer(listOf(Keyframes(exposure, listOf(Keyframe(5, num(0.0)), Keyframe(40, num(1.0))))))
        assertTrue("first frame" in assertFailsWith<IllegalArgumentException> { requireEndKeypoints(noFirst, 40) }.message!!)
        val noLast = KeyframeLayer(listOf(Keyframes(exposure, listOf(Keyframe(1, num(0.0)), Keyframe(5, num(1.0))))))
        assertTrue("last frame" in assertFailsWith<IllegalArgumentException> { requireEndKeypoints(noLast, 40) }.message!!)
        requireEndKeypoints(layer, 40)
    }

    @Test
    fun reversedAndNonKeypointCasesAreRefused() {
        val points = keypoints(layer, 40)
        val reversed = assertFailsWith<IllegalArgumentException> { CorpusCase(20, 10).validate(40, points) }
        assertTrue("reversed" in reversed.message!!)
        val notKey = assertFailsWith<IllegalArgumentException> { CorpusCase(10, 15).validate(40, points) }
        assertTrue("case end 15 is not a keypoint" in notKey.message!!)
        assertFailsWith<IllegalArgumentException> { CorpusCase(10, 50).validate(40, points) }
        CorpusCase(10, 40).validate(40, points)
        CorpusCase.wholeSequence(40).validate(40, points)
    }

    @Test
    fun caseResolvesLikeTheWholeSequenceBetweenNonAdjacentKeypoints() {
        val layers = SettingsLayers(base = BaseLayer(), keyframes = layer)
        val controls = listOf(exposure, temp)
        val whole = resolveAll(layers, 40, controls)
        val case = CorpusCase(10, 40)
        assertEquals(whole.subList(9, 40), resolveCase(case, layers, controls))
        val mid = CorpusCase(10, 20)
        assertEquals(whole.subList(9, 20), resolveCase(mid, layers, controls))
    }

    @Test
    fun sequenceIdDependsOnlyOnOrderedHashes() {
        val a = "a".repeat(64)
        val b = "b".repeat(64)
        assertEquals(SequenceId.of(listOf(a, b)), SequenceId.of(listOf(a, b)))
        assertTrue(SequenceId.of(listOf(a, b)) != SequenceId.of(listOf(b, a)))
        assertFailsWith<IllegalArgumentException> { SequenceId.of(listOf("xyz")) }
        assertFailsWith<IllegalArgumentException> { SequenceId.of(emptyList()) }
    }

    @Test
    fun classBoundaries() {
        assertEquals(SizeClass.SMALL, SizeClass.of(20))
        assertEquals(SizeClass.SMALL, SizeClass.of(99))
        assertEquals(SizeClass.MEDIUM, SizeClass.of(100))
        assertEquals(SizeClass.MEDIUM, SizeClass.of(499))
        assertEquals(SizeClass.LONG, SizeClass.of(500))
        assertEquals(SizeClass.LONG, SizeClass.of(2000))
        assertEquals(ResolutionClass.MP12, ResolutionClass.of(4000, 3000))
        assertEquals(ResolutionClass.MP24, ResolutionClass.of(6000, 4000))
        assertEquals(ResolutionClass.MP42, ResolutionClass.of(8256, 5504))
    }

    @Test
    fun labelMustBeNeutralAndMatchClass() {
        requireNeutralLabel("seq-24mp-01", ResolutionClass.MP24)
        assertFailsWith<IllegalArgumentException> { requireNeutralLabel("seq-24mp-01", ResolutionClass.MP42) }
        assertFailsWith<IllegalArgumentException> { requireNeutralLabel("beach-2024", ResolutionClass.MP24) }
        assertFailsWith<IllegalArgumentException> { requireNeutralLabel("seq-24mp-1", ResolutionClass.MP24) }
    }
}
