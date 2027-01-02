package io.github.brianm998.keylapse.engine.adobe

import io.github.brianm998.keylapse.core.whitebalance.CameraColour
import io.github.brianm998.keylapse.core.whitebalance.CameraNeutral
import org.junit.jupiter.api.Test
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import io.github.brianm998.keylapse.engine.RawEngine

class AdobeWhiteBalanceTest {
    private val camera = CameraColour.of(
        listOf(0.6886, -0.2314, -0.0094, -0.5285, 1.2967, 0.258, -0.0681, 0.129, 0.7468),
        listOf(0.6389, -0.1703, -0.0378, -0.4562, 1.2265, 0.2587, -0.067, 0.1489, 0.655),
    )
    private val adobe = AdobeWhiteBalance()
    private fun mired(t: Double) = 1e6 / t

    private data class Row(val t: Double, val tint: Double, val r: Double, val b: Double, val rtT: Double, val green: Double)

    private val rows = listOf(
        Row(5500.0, 0.0, 0.4066, 0.7004, 5565.0, 1.081),
        Row(8500.0, -95.0, 0.4577, 1.0310, 7057.0, 1.844),
        Row(2000.0, -45.0, 0.9988, 0.4549, 2750.0, 2.156),
        Row(4500.0, -104.0, 0.5580, 0.9101, 5299.0, 2.069),
        Row(2550.0, -84.0, 0.7881, 0.7065, 3667.0, 2.335),
        Row(50000.0, 56.0, 0.2433, 1.0533, 48309.0, 0.654),
    )

    @Test fun `adobe forward matches the measured table`() {
        for (row in rows) {
            val n = adobe.toNeutral(row.t, row.tint, camera)
            assertEquals(row.r, n.r, 0.002, "R at ${row.t}")
            assertEquals(row.b, n.b, 0.002, "B at ${row.t}")
        }
    }

    @Test fun `adobe round trip`() {
        for (t in listOf(2500.0, 3200.0, 4500.0, 5500.0, 6500.0, 9000.0, 20000.0, 45000.0)) for (tint in listOf(-140.0, -60.0, 0.0, 40.0, 140.0)) {
            // Some extreme corners are no neutral at all (a channel goes negative): not reachable, so not tested.
            val n = runCatching { adobe.toNeutral(t, tint, camera) }.getOrNull() ?: continue
            val s = adobe.fromNeutral(n, camera)
            assertTrue(abs(mired(s.temperature) - mired(t)) <= 1.0 && abs(s.tint - tint) <= 1.0, "$t/$tint came back ${s}")
        }
    }

    @Test fun `unreachable neutrals give in range finite settings`() {
        for (n in listOf(CameraNeutral(0.05, 3.0), CameraNeutral(5.0, 0.05), CameraNeutral(1e-3, 1e-3), CameraNeutral(1e3, 1e3))) {
            val a = adobe.fromNeutral(n, camera)
            assertTrue(a.temperature.isFinite() && a.tint.isFinite() && a.temperature in 2000.0..50000.0 && a.tint in -150.0..150.0, "$a")
        }
        // A neutral warmer than 2000 K sits at Adobe's warm end.
        val beyond = adobe.toNeutral(1700.0, 0.0, camera)
        assertEquals(2000.0, adobe.fromNeutral(beyond, camera).temperature, 1.0)
    }

    @Test fun `a camera with one matrix works`() {
        val one = CameraColour.of(null, listOf(0.6389, -0.1703, -0.0378, -0.4562, 1.2265, 0.2587, -0.067, 0.1489, 0.655))
        val s = adobe.fromNeutral(adobe.toNeutral(5000.0, 10.0, one), one)
        assertEquals(5000.0, s.temperature, 20.0)
        assertEquals(10.0, s.tint, 1.0)
    }

    @Test fun `an engine without a scale returns null`() {
        val engine = object : RawEngine {
            override val id = "none"
            override suspend fun detect() = throw UnsupportedOperationException()
            override fun controls(version: String) = emptyList<io.github.brianm998.keylapse.engine.ControlSpec>()
            override suspend fun canOpen(sample: java.nio.file.Path) = throw UnsupportedOperationException()
            override suspend fun renderPreviews(jobs: List<io.github.brianm998.keylapse.engine.FrameJob>, longEdge: Int) = throw UnsupportedOperationException()
            override suspend fun renderFinals(jobs: List<io.github.brianm998.keylapse.engine.FrameJob>, format: io.github.brianm998.keylapse.engine.PhotoFormat) = throw UnsupportedOperationException()
        }
        assertEquals(null, engine.whiteBalanceScale())
    }
}
