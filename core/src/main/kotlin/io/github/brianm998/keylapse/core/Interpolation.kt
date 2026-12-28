package io.github.brianm998.keylapse.core

import kotlin.math.sqrt

/** Value of the control at [frame]; holds outside the keyframes and uses the default when there are none. */
fun Keyframes.valueAt(frame: Int, curve: Curve = Curve.MONOTONE_CUBIC): SettingValue {
    if (frames.isEmpty()) return control.default
    if (frame <= frames.first().frame) return frames.first().value
    if (frame >= frames.last().frame) return frames.last().value
    val next = frames.indexOfFirst { it.frame > frame }
    val prev = next - 1
    if (frames[prev].frame == frame) return frames[prev].value

    val hold = control.kind == InterpolationKind.HOLD || curve == Curve.HOLD
    if (hold) return frames[prev].value

    val mired = control.kind == InterpolationKind.MIRED
    val xs = DoubleArray(frames.size) { frames[it].frame.toDouble() }
    val ys = DoubleArray(frames.size) {
        val v = (frames[it].value as SettingValue.Numeric).value
        if (mired) kelvinToMired(v) else v
    }
    val y = when (curve) {
        Curve.LINEAR -> lerp(xs, ys, prev, frame.toDouble())
        Curve.EASE -> {
            val t = (frame - xs[prev]) / (xs[next] - xs[prev])
            ys[prev] + (ys[next] - ys[prev]) * t * t * (3 - 2 * t)
        }
        Curve.MONOTONE_CUBIC -> monotoneCubic(xs, ys, prev, frame.toDouble())
        Curve.HOLD -> ys[prev]
    }
    return SettingValue.Numeric(if (mired) 1_000_000.0 / y else y)
}

private fun lerp(xs: DoubleArray, ys: DoubleArray, i: Int, x: Double): Double {
    val t = (x - xs[i]) / (xs[i + 1] - xs[i])
    return ys[i] + (ys[i + 1] - ys[i]) * t
}

/** Fritsch-Carlson tangents. */
internal fun fritschCarlsonTangents(xs: DoubleArray, ys: DoubleArray): DoubleArray {
    val n = xs.size
    val d = DoubleArray(n - 1) { (ys[it + 1] - ys[it]) / (xs[it + 1] - xs[it]) }
    val m = DoubleArray(n)
    m[0] = d[0]
    m[n - 1] = d[n - 2]
    for (k in 1 until n - 1) {
        m[k] = if (d[k - 1] * d[k] <= 0.0) 0.0 else (d[k - 1] + d[k]) / 2
    }
    for (k in 0 until n - 1) {
        if (d[k] == 0.0) {
            m[k] = 0.0
            m[k + 1] = 0.0
        } else {
            val a = m[k] / d[k]
            val b = m[k + 1] / d[k]
            val s = a * a + b * b
            if (s > 9.0) {
                val tau = 3.0 / sqrt(s)
                m[k] = tau * a * d[k]
                m[k + 1] = tau * b * d[k]
            }
        }
    }
    return m
}

private fun monotoneCubic(xs: DoubleArray, ys: DoubleArray, i: Int, x: Double): Double {
    val m = fritschCarlsonTangents(xs, ys)
    val h = xs[i + 1] - xs[i]
    val t = (x - xs[i]) / h
    val t2 = t * t
    val t3 = t2 * t
    val v = (2 * t3 - 3 * t2 + 1) * ys[i] + (t3 - 2 * t2 + t) * h * m[i] +
        (-2 * t3 + 3 * t2) * ys[i + 1] + (t3 - t2) * h * m[i + 1]
    // Guard against rounding pushing the result a hair outside the neighbours.
    return v.coerceIn(minOf(ys[i], ys[i + 1]), maxOf(ys[i], ys[i + 1]))
}
