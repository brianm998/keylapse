package io.github.brianm998.keylapse.core

import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class ResolverTest {
    private val exposure = ControlKey(EXPOSURE_ID, InterpolationKind.LINEAR, SettingValue.Numeric(0.0))
    private val contrast = ControlKey("contrast", InterpolationKind.LINEAR, SettingValue.Numeric(0.0))
    private fun n(v: Double) = SettingValue.Numeric(v)

    private fun layers() = SettingsLayers(
        base = BaseLayer(mapOf("contrast" to n(12.0))),
        keyframes = KeyframeLayer(listOf(Keyframes(exposure, listOf(Keyframe(1, n(0.0)), Keyframe(11, n(1.0)))))),
        deflicker = DeflickerLayer(mapOf(6 to 0.25)),
    )

    @Test
    fun `exposure is keyframes plus holy grail plus deflicker and base fills the rest`() {
        val r = resolveFrame(layers(), 6, listOf(exposure, contrast))
        assertEquals(n(0.75), r.values[EXPOSURE_ID])
        assertEquals(n(12.0), r.values["contrast"])
        assertTrue(r.clamps.isEmpty())
    }

    @Test
    fun `clamping is reported with frame requested and used`() {
        val r = resolveFrame(layers(), 6, listOf(exposure), mapOf(EXPOSURE_ID to -0.5..0.5))
        assertEquals(n(0.5), r.values[EXPOSURE_ID])
        assertEquals(listOf(Clamp(EXPOSURE_ID, 6, 0.75, 0.5)), r.clamps)
    }

    @Test
    fun `base is used with empty keyframes and default without base`() {
        val l = SettingsLayers(keyframes = KeyframeLayer(listOf(Keyframes(contrast, emptyList()))))
        val r = resolveFrame(l, 1, listOf(contrast, exposure))
        assertEquals(n(0.0), r.values["contrast"])
    }

    @Test
    fun `resolving changes no layer`() {
        val l = layers()
        val before = Triple(l.base.values.toMap(), l.keyframes.byControl.mapValues { it.value.frames.toList() }, l.deflicker.offsets.toMap())
        resolveAll(l, 11, listOf(exposure, contrast), mapOf(EXPOSURE_ID to -0.1..0.1))
        val after = Triple(l.base.values, l.keyframes.byControl.mapValues { it.value.frames }, l.deflicker.offsets)
        assertEquals(before, after)
    }

    @Test
    fun `sequence orders by time then name with undated last`() {
        val t = Instant.parse("2024-01-01T00:00:00Z")
        val s = Sequence(
            listOf(
                FrameInfo("z.dng"), FrameInfo("a.dng"),
                FrameInfo("c.dng", t), FrameInfo("b.dng", t), FrameInfo("d.dng", t.minusSeconds(5)),
            ),
        )
        assertEquals(listOf("d.dng", "b.dng", "c.dng", "a.dng", "z.dng"), s.frames.map { it.fileName })
    }

    @Test
    fun `ranges are validated against the sequence`() {
        val s = Sequence((1..100).map { FrameInfo("f$it.dng") })
        assertEquals(FrameRange(1, 100), s.parseRange("1-100"))
        assertFailsWith<IllegalArgumentException> { s.parseRange("1-101") }
        assertFailsWith<IllegalArgumentException> { s.parseRange("0-5") }
        assertFailsWith<IllegalArgumentException> { s.parseRange("9-3") }
        assertFailsWith<IllegalArgumentException> { s.parseRange("x") }
    }
}
