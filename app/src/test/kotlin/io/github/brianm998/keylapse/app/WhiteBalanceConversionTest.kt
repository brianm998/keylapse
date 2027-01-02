package io.github.brianm998.keylapse.app

import io.github.brianm998.keylapse.core.whitebalance.CameraColour
import io.github.brianm998.keylapse.core.whitebalance.CameraNeutral
import org.junit.jupiter.api.Test
import kotlin.math.abs
import kotlin.math.ln
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import io.github.brianm998.keylapse.engine.adobe.AdobeWhiteBalance
import io.github.brianm998.keylapse.engine.rawtherapee.RawTherapeeWhiteBalance

class WhiteBalanceConversionTest {
    private val camera = CameraColour.of(
        listOf(0.6886, -0.2314, -0.0094, -0.5285, 1.2967, 0.258, -0.0681, 0.129, 0.7468),
        listOf(0.6389, -0.1703, -0.0378, -0.4562, 1.2265, 0.2587, -0.067, 0.1489, 0.655),
    )
    private val adobe = AdobeWhiteBalance()
    private val rt = RawTherapeeWhiteBalance()
    private fun mired(t: Double) = 1e6 / t

    private data class Row(val t: Double, val tint: Double, val r: Double, val b: Double, val rtT: Double, val green: Double)

    private val rows = listOf(
        Row(5500.0, 0.0, 0.4066, 0.7004, 5565.0, 1.124),
        Row(8500.0, -95.0, 0.4577, 1.0310, 7057.0, 1.918),
        Row(2000.0, -45.0, 0.9988, 0.4549, 2750.0, 2.242),
        Row(4500.0, -104.0, 0.5580, 0.9101, 5299.0, 2.152),
        Row(2550.0, -84.0, 0.7881, 0.7065, 3667.0, 2.428),
        Row(50000.0, 56.0, 0.2433, 1.0533, 48309.0, 0.680),
    )

    @Test fun `adobe settings convert to rawtherapee`() {
        for (row in rows) {
            val s = rt.fromNeutral(adobe.toNeutral(row.t, row.tint, camera), camera)
            assertTrue(abs(mired(s.temperature) - mired(row.rtT)) <= 2.0, "T ${s.temperature} vs ${row.rtT}")
            assertEquals(row.green, s.tint, 0.02, "Green for ${row.t}")
        }
    }

    @Test fun `typical camera stays within 0_2 stop of the own matrices in R and B`() {
        for (row in rows) {
            val own = adobe.toNeutral(row.t, row.tint, camera)
            val typical = adobe.toNeutral(row.t, row.tint, CameraColour.TYPICAL)
            assertTrue(abs(ln(typical.r / own.r) / ln(2.0)) <= 0.2, "R at ${row.t}: ${typical.r} vs ${own.r}")
            assertTrue(abs(ln(typical.b / own.b) / ln(2.0)) <= 0.2, "B at ${row.t}: ${typical.b} vs ${own.b}")
        }
    }
}
