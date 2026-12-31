package io.github.brianm998.keylapse.app.live

import io.github.brianm998.keylapse.core.InterpolationKind
import io.github.brianm998.keylapse.core.SettingValue
import io.github.brianm998.keylapse.engine.ControlSpec
import io.github.brianm998.keylapse.engine.SharedControl
import io.github.brianm998.keylapse.engine.SliderScale
import kotlin.test.*

/** Where the rungs sit, which two are blended, and how (decision 4637). */
class SliderLadderTest {
    private val exposure = ControlSpec("exp", SharedControl.EXPOSURE, "A", -5.0, 5.0, 0.0, 0.01, InterpolationKind.LINEAR)
    private val temperature = ControlSpec("temp", SharedControl.TEMPERATURE, "B", 2000.0, 50000.0, 5500.0, 50.0, InterpolationKind.MIRED, scale = SliderScale.MIRED)
    private val tint = ControlSpec("tint", SharedControl.TINT, "C", -150.0, 150.0, 0.0, 1.0, InterpolationKind.LINEAR)
    private val plain = ControlSpec("plain", null, "D", -100.0, 100.0, 0.0, 1.0, InterpolationKind.LINEAR)

    private fun grey(v: Int, w: Int = 2, h: Int = 2) = Argb(w, h, IntArray(w * h) { (0xFF shl 24) or (v shl 16) or (v shl 8) or v })

    @Test fun spacingFollowsTheControl() {
        assertEquals(0.5, SliderLadder.spacing(exposure))
        assertEquals(37.5, SliderLadder.spacing(tint))
        assertEquals(25.0, SliderLadder.spacing(plain))
    }

    @Test fun exposureRungsAreHalfEvStepsAroundTheValue() {
        assertEquals(listOf(-1.0, -0.5, 0.0, 0.5, 1.0, 1.5, 2.0, 2.5, 3.0), SliderLadder.rungs(exposure, 1.25))
    }

    @Test fun rungsAreClippedToTheRangeAndShiftAtTheEnds() {
        assertEquals(listOf(-2.0, -1.5, -1.0, -0.5, 0.0, 0.5, 1.0, 1.5, 2.0), SliderLadder.rungs(exposure, 0.0))
        assertEquals(listOf(1.0, 1.5, 2.0, 2.5, 3.0, 3.5, 4.0, 4.5, 5.0), SliderLadder.rungs(exposure, 5.0))
        assertEquals(listOf(-5.0, -4.5, -4.0, -3.5, -3.0, -2.5, -2.0, -1.5, -1.0), SliderLadder.rungs(exposure, -5.0))
        val tintRungs = SliderLadder.rungs(tint, 55.0)
        assertEquals(37.5, tintRungs.first { it > 0 })
        assertTrue(tintRungs.all { it in -150.0..150.0 })
        assertEquals(-150.0, SliderLadder.rungs(tint, -150.0).first())
    }

    @Test fun rungsDoNotDependOnWhereTheDragBegan() {
        // The same grid point is a rung of every window that has it.
        val a = SliderLadder.rungs(plain, 3.0)
        val b = SliderLadder.rungs(plain, 10.0)
        assertTrue(a.intersect(b.toSet()).isNotEmpty())
        assertTrue(a.all { it % 25.0 == 0.0 })
    }

    @Test fun temperatureRungsAreEvenInMired() {
        val rungs = SliderLadder.rungs(temperature, 3300.0)
        assertEquals(9, rungs.size)
        val mired = rungs.map { 1_000_000.0 / it }
        val steps = mired.zipWithNext { a, b -> a - b }
        assertTrue(steps.all { Math.abs(it - SliderLadder.MIRED_STEP) < 0.5 }, "steps in mired: $steps")
        assertTrue(rungs.all { it in 2000.0..50000.0 })
        assertTrue(rungs.first { it >= 3300.0 } > 3300.0 && rungs.last { it <= 3300.0 } < 3300.0)
    }

    @Test fun bracketGivesTheNeighboursAndTheWeight() {
        val rungs = listOf(0.0, 0.5, 1.0)
        assertEquals(Bracket(0.5, 1.0, 0.5), SliderLadder.bracket(exposure, rungs, 0.75))
        assertEquals(Bracket(0.0, 0.5, 0.0), SliderLadder.bracket(exposure, rungs, 0.0))
        assertEquals(Bracket(1.0, 1.0, 0.0), SliderLadder.bracket(exposure, rungs, 1.0))
        assertNull(SliderLadder.bracket(exposure, rungs, 1.01))
        assertNull(SliderLadder.bracket(exposure, rungs, -0.01))
        // Temperature weighs by mired: the middle of 3200 K and 3600 K in mired is not 3400 K.
        val t = SliderLadder.bracket(temperature, listOf(3200.0, 3600.0), 3400.0)!!.t
        assertEquals((-1e6 / 3400 + 1e6 / 3200) / (1e6 / 3200 - 1e6 / 3600), t, 1e-9)
        assertTrue(t > 0.5)
    }

    @Test fun blendKeepsEndsAndAveragesInTheMiddle() {
        val low = grey(10)
        val high = grey(110)
        assertSame(low, SliderLadder.blend(low, high, 0.0))
        assertSame(high, SliderLadder.blend(low, high, 1.0))
        val mid = SliderLadder.blend(low, high, 0.5)
        assertTrue(mid.pixels.all { (it and 255) == 60 && ((it shr 8) and 255) == 60 && ((it shr 24) and 255) == 255 })
        assertTrue(low.pixels.all { (it and 255) == 10 }, "the rungs are not changed")
        val quarter = SliderLadder.blend(low, high, 0.25)
        assertTrue(quarter.pixels.all { (it and 255) == 35 })
    }

    @Test fun pictureAtBlendsTheTwoNearestRungsOnly() {
        val pictures = listOf(0.0 to grey(0), 0.5 to grey(100), 1.0 to grey(250))
        assertEquals(50, SliderLadder.pictureAt(exposure, pictures, 0.25)!!.pixels[0] and 255)
        assertEquals(175, SliderLadder.pictureAt(exposure, pictures, 0.75)!!.pixels[0] and 255)
        assertNull(SliderLadder.pictureAt(exposure, pictures, 1.5))
    }

    @Test fun differentSizesAreBroughtToTheCommonOne() {
        val sized = SliderLadder.unify(listOf(0.0 to grey(10, 4, 4), 1.0 to grey(10, 4, 4), 2.0 to grey(10, 8, 8)))
        assertTrue(sized.all { it.second.width == 4 && it.second.height == 4 })
        assertTrue(sized.last().second.pixels.all { (it and 255) == 10 })
    }

    @Test fun keyDiffersForEveryField() {
        val base = LadderKey(3, "e", "1", "exp", mapOf("tint" to SettingValue.Numeric(0.0)), false)
        assertEquals(base, base.copy())
        assertNotEquals(base, base.copy(frame = 4))
        assertNotEquals(base, base.copy(engineId = "f"))
        assertNotEquals(base, base.copy(engineVersion = "2"))
        assertNotEquals(base, base.copy(controlKey = "temp"))
        assertNotEquals(base, base.copy(others = mapOf("tint" to SettingValue.Numeric(1.0))))
        assertNotEquals(base, base.copy(boost = true))
    }
}
