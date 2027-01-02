package io.github.brianm998.keylapse.core.whitebalance

import kotlin.math.abs
import kotlin.math.ln

/** A 3x3 matrix, row-major. */
class Matrix3(val v: List<Double>) {
    init { require(v.size == 9) { "a 3x3 matrix needs 9 values, not ${v.size}" } }

    operator fun times(x: DoubleArray): DoubleArray =
        DoubleArray(3) { r -> v[r * 3] * x[0] + v[r * 3 + 1] * x[1] + v[r * 3 + 2] * x[2] }

    operator fun times(o: Matrix3) = Matrix3(List(9) { i ->
        val r = i / 3
        val c = i % 3
        (0 until 3).sumOf { k -> v[r * 3 + k] * o.v[k * 3 + c] }
    })

    fun scaled(f: Double) = Matrix3(v.map { it * f })

    operator fun plus(o: Matrix3) = Matrix3(List(9) { v[it] + o.v[it] })

    fun inverse(): Matrix3 {
        val (a, b, c, d, e, f, g, h, i) = v
        val det = a * (e * i - f * h) - b * (d * i - f * g) + c * (d * h - e * g)
        require(abs(det) > 1e-300) { "matrix is singular" }
        return Matrix3(listOf(
            (e * i - f * h), (c * h - b * i), (b * f - c * e),
            (f * g - d * i), (a * i - c * g), (c * d - a * f),
            (d * h - e * g), (b * g - a * h), (a * e - b * d),
        ).map { it / det })
    }

    private operator fun List<Double>.component6() = this[5]
    private operator fun List<Double>.component7() = this[6]
    private operator fun List<Double>.component8() = this[7]
    private operator fun List<Double>.component9() = this[8]
}

/** An XYZ-to-camera matrix measured under an illuminant of [temperature] kelvin (A = 2856, D65 = 6504). */
data class IlluminantMatrix(val temperature: Double, val xyzToCamera: Matrix3) {
    init { require(temperature > 0.0 && temperature.isFinite()) { "illuminant temperature must be positive" } }
}

/** The camera's colour: one or two XYZ-to-camera matrices with their illuminants, as a DNG carries them. */
class CameraColour(matrices: List<IlluminantMatrix>) {
    /** Sorted from the warmest illuminant (lowest temperature) to the coolest. */
    val matrices: List<IlluminantMatrix> = matrices.sortedBy { it.temperature }

    init { require(matrices.size in 1..2) { "a camera has one or two colour matrices, not ${matrices.size}" } }

    /** The matrix whose illuminant is nearest D65 (in 1/T); with one matrix, that one. */
    fun d65(): Matrix3 = matrices.minBy { abs(1 / it.temperature - 1 / D65) }.xyzToCamera

    /** The matrix for light of [temperature] kelvin: the two interpolated in 1/T and held beyond their illuminants. */
    fun interpolated(temperature: Double): Matrix3 {
        if (matrices.size == 1) return matrices[0].xyzToCamera
        val (warm, cool) = matrices
        val w = ((1 / temperature - 1 / cool.temperature) / (1 / warm.temperature - 1 / cool.temperature)).coerceIn(0.0, 1.0)
        return warm.xyzToCamera.scaled(w) + cool.xyzToCamera.scaled(1 - w)
    }

    companion object {
        const val A = 2856.0
        const val D65 = 6504.0

        fun of(a: List<Double>?, d65: List<Double>?): CameraColour = CameraColour(
            listOfNotNull(
                a?.let { IlluminantMatrix(A, Matrix3(it)) },
                d65?.let { IlluminantMatrix(D65, Matrix3(it)) },
            ),
        )

        /**
         * A typical camera, for when the real colour data cannot be read: one D65 matrix taken from the Sony ILCE-9
         * entry of RawTherapee's `camconst.json` (RawTherapee is GPL v3, as Keylapse is). Approximate: against the
         * cameras' own matrices it costs a median of 0.10 stop (at most 0.16) on the ILCE-9 and 0.00 (0.08) on the
         * ILCE-7SM2. There is deliberately no illuminant A matrix: the one known was read from Adobe's files.
         */
        val TYPICAL: CameraColour = of(null, listOf(0.6389, -0.1703, -0.0378, -0.4562, 1.2265, 0.2587, -0.0670, 0.1489, 0.6550))
    }
}

/** The camera's response to a neutral: raw red and blue relative to green (= 1). */
data class CameraNeutral(val r: Double, val b: Double) {
    init { require(r > 0.0 && b > 0.0 && r.isFinite() && b.isFinite()) { "a neutral needs positive finite R and B" } }

    companion object {
        fun of(n: DoubleArray) = CameraNeutral(n[0] / n[1], n[2] / n[1])

        /** R/G and B/G of raw channel values, unchecked: a model's extremes can give a non-positive channel. */
        fun ratios(n: DoubleArray) = doubleArrayOf(n[0] / n[1], n[2] / n[1])
    }
}

/** An engine's temperature (kelvin) and tint, in that engine's own units. */
data class WhiteBalanceSetting(val temperature: Double, val tint: Double)

/**
 * Finds the setting, inside a box, whose neutral is nearest a target. Settings are given as (mired, tint axis);
 * the error is the larger of the R and B log errors. An exact answer inside the box is found by Gauss-Newton;
 * when there is none, the best point lies on the box's edge and each edge is searched along its length.
 */
object NeutralSolver {
    fun solve(
        target: CameraNeutral,
        uMin: Double, uMax: Double, vMin: Double, vMax: Double,
        forward: (u: Double, v: Double) -> DoubleArray,
    ): Pair<Double, Double> {
        val lr = ln(target.r)
        val lb = ln(target.b)
        fun res(s: Double, t: Double, out: DoubleArray) {
            val n = forward(uMin + s * (uMax - uMin), vMin + t * (vMax - vMin))
            // A non-positive channel is not a neutral at all: NaN, which costs infinity.
            out[0] = if (n[0] > 0.0) ln(n[0]) - lr else Double.NaN
            out[1] = if (n[1] > 0.0) ln(n[1]) - lb else Double.NaN
        }
        fun cost(s: Double, t: Double): Double {
            val o = DoubleArray(2)
            res(s, t, o)
            val c = maxOf(abs(o[0]), abs(o[1]))
            return if (c.isNaN() || c.isInfinite()) Double.POSITIVE_INFINITY else c
        }

        // Coarse grid for a start.
        var best = doubleArrayOf(0.5, 0.5, Double.POSITIVE_INFINITY)
        val n = 48
        for (i in 0..n) for (j in 0..n) {
            val s = i / n.toDouble()
            val t = j / n.toDouble()
            val c = cost(s, t)
            if (c < best[2]) best = doubleArrayOf(s, t, c)
        }

        // Gauss-Newton with damping, kept inside the unit box.
        var s = best[0]
        var t = best[1]
        var lambda = 1e-3
        val f = DoubleArray(2)
        val f2 = DoubleArray(2)
        fun ss(a: DoubleArray) = a[0] * a[0] + a[1] * a[1]
        res(s, t, f)
        for (iter in 0 until 100) {
            if (maxOf(abs(f[0]), abs(f[1])) < 1e-13) break
            val h = 1e-6
            val fa = DoubleArray(2); val fb = DoubleArray(2); val fc = DoubleArray(2); val fd = DoubleArray(2)
            res((s + h).coerceAtMost(1.0), t, fa); res((s - h).coerceAtLeast(0.0), t, fb)
            res(s, (t + h).coerceAtMost(1.0), fc); res(s, (t - h).coerceAtLeast(0.0), fd)
            val ds = (s + h).coerceAtMost(1.0) - (s - h).coerceAtLeast(0.0)
            val dt = (t + h).coerceAtMost(1.0) - (t - h).coerceAtLeast(0.0)
            val j00 = (fa[0] - fb[0]) / ds; val j10 = (fa[1] - fb[1]) / ds
            val j01 = (fc[0] - fd[0]) / dt; val j11 = (fc[1] - fd[1]) / dt
            val a00 = j00 * j00 + j10 * j10; val a01 = j00 * j01 + j10 * j11; val a11 = j01 * j01 + j11 * j11
            val g0 = j00 * f[0] + j10 * f[1]; val g1 = j01 * f[0] + j11 * f[1]
            var moved = false
            for (attempt in 0 until 12) {
                val m00 = a00 * (1 + lambda) + 1e-18; val m11 = a11 * (1 + lambda) + 1e-18
                val det = m00 * m11 - a01 * a01
                if (det == 0.0 || det.isNaN()) { lambda *= 10; continue }
                val stepS = -(m11 * g0 - a01 * g1) / det
                val stepT = -(-a01 * g0 + m00 * g1) / det
                val ns = (s + stepS).coerceIn(0.0, 1.0)
                val nt = (t + stepT).coerceIn(0.0, 1.0)
                res(ns, nt, f2)
                if (!ss(f2).isNaN() && ss(f2) < ss(f)) {
                    s = ns; t = nt; f[0] = f2[0]; f[1] = f2[1]
                    lambda = (lambda / 3).coerceAtLeast(1e-12)
                    moved = true
                    break
                }
                lambda *= 5
            }
            if (!moved) break
        }
        var bestS = s
        var bestT = t
        var bestCost = cost(s, t)

        if (bestCost > 1e-9) {
            // No exact answer in the box (or Gauss-Newton stalled): search along each edge.
            for (edge in 0 until 4) {
                fun at(p: Double) = when (edge) { 0 -> 0.0 to p; 1 -> 1.0 to p; 2 -> p to 0.0; else -> p to 1.0 }
                fun c(p: Double): Double = at(p).let { cost(it.first, it.second) }
                val m = 400
                var bi = 0
                var bc = Double.POSITIVE_INFINITY
                for (i in 0..m) { val cc = c(i / m.toDouble()); if (cc < bc) { bc = cc; bi = i } }
                var lo = ((bi - 1).coerceAtLeast(0)) / m.toDouble()
                var hi = ((bi + 1).coerceAtMost(m)) / m.toDouble()
                val phi = 0.6180339887498949
                repeat(80) {
                    val x1 = hi - phi * (hi - lo)
                    val x2 = lo + phi * (hi - lo)
                    if (c(x1) < c(x2)) hi = x2 else lo = x1
                }
                val p = (lo + hi) / 2
                val cp = c(p)
                val (es, et) = if (cp <= bc) at(p) else at(bi / m.toDouble())
                val ec = minOf(cp, bc)
                if (ec < bestCost) { bestCost = ec; bestS = es; bestT = et }
            }
        }
        return Pair(uMin + bestS * (uMax - uMin), vMin + bestT * (vMax - vMin))
    }
}
