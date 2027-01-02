package io.github.brianm998.keylapse.engine.rawtherapee

import io.github.brianm998.keylapse.core.whitebalance.CameraColour
import io.github.brianm998.keylapse.core.whitebalance.CameraNeutral
import io.github.brianm998.keylapse.core.whitebalance.Matrix3
import io.github.brianm998.keylapse.core.whitebalance.NeutralSolver
import io.github.brianm998.keylapse.core.whitebalance.WhiteBalanceSetting
import io.github.brianm998.keylapse.engine.WhiteBalanceScale
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.pow

/**
 * RawTherapee's white balance: the light colour of a temperature (a blackbody up to 4000 K, the CIE daylight locus above,
 * extended over 25000 K), to linear sRGB with G divided by Green, back to XYZ, then the camera's D65 matrix.
 * Only the D65 matrix is used.
 */
class RawTherapeeWhiteBalance : WhiteBalanceScale {
    private val temperature = RawTherapeeControls.entries.first { it.spec.key == "Temperature" }.spec
    private val green = RawTherapeeControls.entries.first { it.spec.key == "Green" }.spec

    override fun toNeutral(temperature: Double, tint: Double, camera: CameraColour): CameraNeutral {
        val n = ratios(temperature, tint / GREEN_CORRECTION, camera)
        return CameraNeutral(n[0], n[1])
    }

    private fun ratios(temperature: Double, tint: Double, camera: CameraColour): DoubleArray {
        val c = SRGB * lightXyz(temperature)
        c[1] /= tint
        return CameraNeutral.ratios(camera.d65() * (SRGB_INV * c))
    }

    override fun fromNeutral(neutral: CameraNeutral, camera: CameraColour): WhiteBalanceSetting {
        val (mired, lnGreen) = NeutralSolver.solve(
            neutral, 1e6 / temperature.max, 1e6 / temperature.min, ln(green.min), ln(green.max),
        ) { u, v -> ratios(1e6 / u, exp(v), camera) }
        return WhiteBalanceSetting(
            (1e6 / mired).coerceIn(temperature.min, temperature.max),
            (exp(lnGreen) * GREEN_CORRECTION).coerceIn(green.min, green.max),
        )
    }

    companion object {
        /**
         * Small correction to Green in the conversion: [fromNeutral] multiplies the calculated Green by it and [toNeutral]
         * divides the Green it is given by it, so that there and back changes nothing. It belongs to RawTherapee's scale only.
         * Fitted on previews against the Adobe preview (11 to 16 frames from a Sony ILCE-9 and a Sony ILCE-7SM2 sequence,
         * RawTherapee 5.13): the Green sweep of docs/results/white-balance.md, smallest median worst-channel error at 1.04
         * (1.00 gives 0.07 and 0.09 on the two sequences, 1.04 gives 0.05 and 0.05, 1.087 gives 0.12 and 0.08).
         */
        const val GREEN_CORRECTION = 1.04

        private val SRGB = Matrix3(listOf(3.2404542, -1.5371385, -.4985314, -.9692660, 1.8760108, .0415560, .0556434, -.2040259, 1.0572252))
        private val SRGB_INV = SRGB.inverse()

        private fun lobe(x: Double, m: Double, a: Double, b: Double): Double {
            val t = (x - m) / (if (x < m) a else b)
            return exp(-.5 * t * t)
        }

        private val WAVELENGTHS = DoubleArray(95) { 360.0 + 5 * it }
        private val CX = DoubleArray(95) { val l = WAVELENGTHS[it]; 1.056 * lobe(l, 599.8, 37.9, 31.0) + .362 * lobe(l, 442.0, 16.0, 26.7) - .065 * lobe(l, 501.1, 20.4, 26.2) }
        private val CY = DoubleArray(95) { val l = WAVELENGTHS[it]; .821 * lobe(l, 568.8, 46.9, 40.5) + .286 * lobe(l, 530.9, 16.3, 31.1) }
        private val CZ = DoubleArray(95) { val l = WAVELENGTHS[it]; 1.217 * lobe(l, 437.0, 11.8, 36.0) + .681 * lobe(l, 459.0, 26.0, 13.8) }

        private fun xyz(x: Double, y: Double) = doubleArrayOf(x / y, 1.0, (1 - x - y) / y)

        /** XYZ with Y = 1 of the light RawTherapee takes for [t] kelvin. */
        fun lightXyz(t: Double): DoubleArray {
            if (t <= 4000.0) {
                var sx = 0.0; var sy = 0.0; var sz = 0.0
                for (i in WAVELENGTHS.indices) {
                    val l = WAVELENGTHS[i] * 1e-9
                    val s = l.pow(-5) / (exp(1.438775e-2 / (l * t)) - 1)
                    sx += s * CX[i]; sy += s * CY[i]; sz += s * CZ[i]
                }
                return doubleArrayOf(sx / sy, 1.0, sz / sy)
            }
            val x = when {
                t <= 7000 -> -4.6070e9 / t.pow(3) + 2.9678e6 / t.pow(2) + .09911e3 / t + .244063
                t <= 25000 -> -2.0064e9 / t.pow(3) + 1.9018e6 / t.pow(2) + .24748e3 / t + .237040
                else -> -2.0064e9 / t.pow(3) + 1.9018e6 / t.pow(2) + .24748e3 / t + .237040 - ((t - 25000) / 25000) * .025
            }
            return xyz(x, -3 * x * x + 2.87 * x - .275)
        }
    }
}
