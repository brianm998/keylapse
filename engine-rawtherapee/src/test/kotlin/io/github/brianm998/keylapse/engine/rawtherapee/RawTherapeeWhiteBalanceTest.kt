package io.github.brianm998.keylapse.engine.rawtherapee

import io.github.brianm998.keylapse.core.whitebalance.CameraColour
import io.github.brianm998.keylapse.core.whitebalance.CameraNeutral
import org.junit.jupiter.api.Test
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RawTherapeeWhiteBalanceTest {
    private val camera = CameraColour.of(
        listOf(0.6886, -0.2314, -0.0094, -0.5285, 1.2967, 0.258, -0.0681, 0.129, 0.7468),
        listOf(0.6389, -0.1703, -0.0378, -0.4562, 1.2265, 0.2587, -0.067, 0.1489, 0.655),
    )
    private val rt = RawTherapeeWhiteBalance()
    private fun mired(t: Double) = 1e6 / t

    @Test fun `rawtherapee forward matches the measured values`() {
        for ((t, g, r, b) in listOf(listOf(5500.0, 1.0, 0.3949, 0.6687), listOf(3000.0, 1.0, 0.6002, 0.3991), listOf(2960.0, 2.52, 1.0013, 0.5411), listOf(20000.0, 0.8, 0.2811, 0.9272))) {
            // The measured values are RawTherapee's own; the conversion divides Green by its correction first.
            val n = rt.toNeutral(t, g * RawTherapeeWhiteBalance.GREEN_CORRECTION, camera)
            assertEquals(r, n.r, 0.002, "R at $t/$g")
            assertEquals(b, n.b, 0.002, "B at $t/$g")
        }
    }

    @Test fun `rawtherapee round trip`() {
        for (t in listOf(2000.0, 3000.0, 4500.0, 5500.0, 6500.0, 9000.0, 20000.0, 50000.0)) for (g in listOf(0.3, 0.8, 1.0, 1.5, 3.0)) {
            val s = rt.fromNeutral(rt.toNeutral(t, g, camera), camera)
            assertTrue(abs(mired(s.temperature) - mired(t)) <= 1.0 && abs(s.tint - g) <= 0.01, "$t/$g came back $s")
        }
    }

    @Test fun `unreachable neutrals give in range finite settings`() {
        for (n in listOf(CameraNeutral(0.05, 3.0), CameraNeutral(5.0, 0.05), CameraNeutral(1e-3, 1e-3), CameraNeutral(1e3, 1e3))) {
            val r = rt.fromNeutral(n, camera)
            assertTrue(r.temperature.isFinite() && r.tint.isFinite() && r.temperature in 1500.0..60000.0 && r.tint in 0.02..10.0, "$r")
        }
    }

    @Test fun `a camera with one matrix works`() {
        val one = CameraColour.of(null, listOf(0.6389, -0.1703, -0.0378, -0.4562, 1.2265, 0.2587, -0.067, 0.1489, 0.655))
        val r = rt.fromNeutral(rt.toNeutral(5000.0, 1.2, one), one)
        assertEquals(1.2, r.tint, 0.01)
    }
}
