package io.github.brianm998.keylapse.core

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class InterpolationTest {
    private val exposure = ControlKey("exposure", InterpolationKind.LINEAR, SettingValue.Numeric(0.0))
    private val temp = ControlKey("temperature", InterpolationKind.MIRED, SettingValue.Numeric(5500.0))
    private val preset = ControlKey("preset", InterpolationKind.HOLD, SettingValue.Text("none"))

    private fun n(v: Double) = SettingValue.Numeric(v)
    private fun num(v: SettingValue) = (v as SettingValue.Numeric).value
    private fun kfs(c: ControlKey, vararg p: Pair<Int, Double>) =
        Keyframes(c, p.map { Keyframe(it.first, n(it.second)) })

    @Test
    fun `no keyframes gives default`() {
        assertEquals(n(0.0), Keyframes(exposure, emptyList()).valueAt(5))
    }

    @Test
    fun `one keyframe is constant and values hold outside`() {
        val one = kfs(exposure, 10 to 1.5)
        assertEquals(n(1.5), one.valueAt(1))
        assertEquals(n(1.5), one.valueAt(99))
        val two = kfs(exposure, 10 to 1.0, 20 to 3.0)
        assertEquals(n(1.0), two.valueAt(1))
        assertEquals(n(3.0), two.valueAt(50))
    }

    @Test
    fun `two keyframes with monotone cubic are a straight line`() {
        val k = kfs(exposure, 1 to 0.0, 11 to 5.0)
        for (f in 1..11) assertEquals((f - 1) * 0.5, num(k.valueAt(f)), 1e-9)
    }

    @Test
    fun `monotone cubic never leaves neighbouring keyframe range`() {
        val rnd = Random(42)
        repeat(300) {
            val count = rnd.nextInt(2, 9)
            val frames = generateSequence { rnd.nextInt(1, 200) }.distinct().take(count).sorted().toList()
            val vals = frames.map { if (rnd.nextInt(4) == 0) 0.0 else rnd.nextDouble(-10.0, 10.0) }
            val k = Keyframes(exposure, frames.zip(vals).map { Keyframe(it.first, n(it.second)) })
            for (f in frames.first()..frames.last()) {
                val next = frames.indexOfFirst { it >= f }
                val lo = if (frames[next] == f) next else next - 1
                val hi = if (frames[next] == f) next else next
                val a = vals[lo]
                val b = vals[hi]
                val v = num(k.valueAt(f))
                assertTrue(v >= minOf(a, b) - 1e-12 && v <= maxOf(a, b) + 1e-12, "frame $f value $v outside [$a,$b]")
            }
        }
    }

    @Test
    fun `temperature is blended in mireds`() {
        val k = kfs(temp, 1 to 2000.0, 3 to 10000.0)
        val mid = (1_000_000.0 / 2000.0 + 1_000_000.0 / 10000.0) / 2
        assertEquals(1_000_000.0 / mid, num(k.valueAt(2)), 1e-6)
    }

    @Test
    fun `linear ease and hold curves`() {
        val k = kfs(exposure, 1 to 0.0, 3 to 4.0)
        assertEquals(2.0, num(k.valueAt(2, Curve.LINEAR)), 1e-9)
        assertEquals(2.0, num(k.valueAt(2, Curve.EASE)), 1e-9)
        assertEquals(0.0, num(k.valueAt(2, Curve.HOLD)), 1e-9)
    }

    @Test
    fun `non-numeric settings hold until the next keyframe`() {
        val k = Keyframes(preset, listOf(Keyframe(1, SettingValue.Text("a")), Keyframe(10, SettingValue.Text("b"))))
        assertEquals(SettingValue.Text("a"), k.valueAt(9))
        assertEquals(SettingValue.Text("b"), k.valueAt(10))
    }

    @Test
    fun `duplicates and bad temperatures are rejected`() {
        val dup = assertFailsWith<IllegalArgumentException> { kfs(exposure, 4 to 1.0, 4 to 2.0) }
        assertTrue("duplicate" in dup.message!!)
        assertFailsWith<IllegalArgumentException> { kfs(temp, 1 to 0.0) }
        assertFailsWith<IllegalArgumentException> { kfs(temp, 1 to -5.0) }
    }
}
