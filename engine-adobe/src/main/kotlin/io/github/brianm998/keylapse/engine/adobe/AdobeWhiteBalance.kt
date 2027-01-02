package io.github.brianm998.keylapse.engine.adobe

import io.github.brianm998.keylapse.core.whitebalance.CameraColour
import io.github.brianm998.keylapse.core.whitebalance.CameraNeutral
import io.github.brianm998.keylapse.core.whitebalance.NeutralSolver
import io.github.brianm998.keylapse.core.whitebalance.WhiteBalanceSetting
import io.github.brianm998.keylapse.engine.WhiteBalanceScale
import kotlin.math.hypot

/**
 * Adobe's white balance as the published DNG model: temperature and tint to xy with the Robertson isotherm table
 * (tint scale -3000), the camera's two matrices interpolated in 1/T, neutral = matrix x XYZ.
 * The DNG CameraCalibration tags are not applied: the measurements behind this were made without them.
 */
class AdobeWhiteBalance : WhiteBalanceScale {
    private val temperature = AdobeControls.entries.first { it.spec.key == "Temperature" }.spec
    private val tint = AdobeControls.entries.first { it.spec.key == "Tint" }.spec

    override fun toNeutral(temperature: Double, tint: Double, camera: CameraColour): CameraNeutral {
        val n = ratios(temperature, tint, camera)
        return CameraNeutral(n[0], n[1])
    }

    private fun ratios(temperature: Double, tint: Double, camera: CameraColour): DoubleArray {
        val xy = xy(temperature, tint)
        val xyz = doubleArrayOf(xy.first / xy.second, 1.0, (1 - xy.first - xy.second) / xy.second)
        return CameraNeutral.ratios(camera.interpolated(temperature) * xyz)
    }

    override fun fromNeutral(neutral: CameraNeutral, camera: CameraColour): WhiteBalanceSetting {
        val (mired, t) = NeutralSolver.solve(
            neutral, 1e6 / temperature.max, 1e6 / temperature.min, tint.min, tint.max,
        ) { u, v -> ratios(1e6 / u, v, camera) }
        return WhiteBalanceSetting((1e6 / mired).coerceIn(temperature.min, temperature.max), t.coerceIn(tint.min, tint.max))
    }

    companion object {
        /** Robertson's isotherms: mired, u, v, slope. */
        private val RUVT = arrayOf(
            doubleArrayOf(0.0, .18006, .26352, -.24341), doubleArrayOf(10.0, .18066, .26589, -.25479),
            doubleArrayOf(20.0, .18133, .26846, -.26876), doubleArrayOf(30.0, .18208, .27119, -.28539),
            doubleArrayOf(40.0, .18293, .27407, -.30470), doubleArrayOf(50.0, .18388, .27709, -.32675),
            doubleArrayOf(60.0, .18494, .28021, -.35156), doubleArrayOf(70.0, .18611, .28342, -.37915),
            doubleArrayOf(80.0, .18740, .28668, -.40955), doubleArrayOf(90.0, .18880, .28997, -.44278),
            doubleArrayOf(100.0, .19032, .29326, -.47888), doubleArrayOf(125.0, .19462, .30141, -.58204),
            doubleArrayOf(150.0, .19962, .30921, -.70471), doubleArrayOf(175.0, .20525, .31647, -.84901),
            doubleArrayOf(200.0, .21142, .32312, -1.0182), doubleArrayOf(225.0, .21807, .32909, -1.2168),
            doubleArrayOf(250.0, .22511, .33439, -1.4512), doubleArrayOf(275.0, .23247, .33904, -1.7298),
            doubleArrayOf(300.0, .24010, .34308, -2.0637), doubleArrayOf(325.0, .24702, .34655, -2.4681),
            doubleArrayOf(350.0, .25591, .34951, -2.9641), doubleArrayOf(375.0, .26400, .35200, -3.5814),
            doubleArrayOf(400.0, .27218, .35407, -4.3633), doubleArrayOf(425.0, .28039, .35577, -5.3762),
            doubleArrayOf(450.0, .28863, .35714, -6.7262), doubleArrayOf(475.0, .29685, .35823, -8.5955),
            doubleArrayOf(500.0, .30505, .35907, -11.324), doubleArrayOf(525.0, .31320, .35968, -15.628),
            doubleArrayOf(550.0, .32129, .36011, -23.325), doubleArrayOf(575.0, .32931, .36038, -40.770),
            doubleArrayOf(600.0, .33724, .36051, -116.45),
        )

        /** The chromaticity x, y of [temperature] kelvin moved [tint] along the isotherm. */
        fun xy(temperature: Double, tint: Double): Pair<Double, Double> {
            val r = 1e6 / temperature
            val off = tint / -3000.0
            var i = 0
            while (i < 29 && r >= RUVT[i + 1][0]) i++
            val a = RUVT[i]
            val b = RUVT[i + 1]
            val f = (b[0] - r) / (b[0] - a[0])
            var u = a[1] * f + b[1] * (1 - f)
            var v = a[2] * f + b[2] * (1 - f)
            val l1 = hypot(1.0, a[3])
            val l2 = hypot(1.0, b[3])
            val uu = 1 / l1 * f + 1 / l2 * (1 - f)
            val vv = a[3] / l1 * f + b[3] / l2 * (1 - f)
            val l = hypot(uu, vv)
            u += uu / l * off
            v += vv / l * off
            val d = u - 4 * v + 2
            return Pair(1.5 * u / d, v / d)
        }
    }
}
