package io.github.brianm998.keylapse.cli

import kotlin.math.PI
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class DeflickerNightMetricsTest {
    private fun curve(n: Int, f: (Int) -> Double) = (1..n).associateWith(f)

    @Test fun `a sine inside the band is measured at amplitude over root two`() {
        val ev = curve(1000) { 0.05 * sin(2 * PI * it / 20.0) }
        assertEquals(0.05 / sqrt(2.0), DeflickerNightMetrics.pulseRms(ev, 1..1000), 0.002)
    }

    @Test fun `slow drift and fast noise outside the band are left out`() {
        val slow = curve(1000) { 0.5 * sin(2 * PI * it / 300.0) + 0.001 * it }
        assertTrue(DeflickerNightMetrics.pulseRms(slow, 1..1000) < 0.005)
        val fast = curve(1000) { if (it % 2 == 0) 0.1 else -0.1 }
        assertTrue(DeflickerNightMetrics.pulseRms(fast, 1..1000) < 0.005)
    }

    @Test fun `missing frames are filled and do not break the measure`() {
        val ev = curve(1000) { 0.05 * sin(2 * PI * it / 25.0) }.filterKeys { it % 37 != 0 }
        val rms = DeflickerNightMetrics.pulseRms(ev, 1..1000)
        assertTrue(rms in 0.03..0.04, "rms $rms")
    }

    @Test fun `neighbour change counts only measured neighbours inside the range`() {
        val ev = mapOf(1 to 0.0, 2 to 0.3, 3 to 0.3, 5 to 9.0, 6 to 9.0)
        // pairs 1-2 (0.3), 2-3 (0), 5-6 (0); 3-5 is a gap
        assertEquals(sqrt(0.09 / 3), DeflickerNightMetrics.neighbourRms(ev, 1..6), 1e-12)
        assertEquals(sqrt(0.09 / 2), DeflickerNightMetrics.neighbourRms(ev, 1..3), 1e-12)
        assertTrue(DeflickerNightMetrics.neighbourRms(ev, 3..4).isNaN())
    }

    @Test fun `the largest step names the later frame`() {
        val ev = mapOf(1 to 0.0, 2 to 0.1, 3 to -0.4, 4 to -0.4)
        val step = assertNotNull(DeflickerNightMetrics.largestStep(ev, 1..4))
        assertEquals(3, step.first)
        assertEquals(-0.5, step.second, 1e-12)
    }
}
