package io.github.brianm998.keylapse.app.live

import java.util.stream.IntStream

/** An 8-bit sRGB picture as packed ARGB. Only for approximate display, never for finals. */
internal class Argb(val width: Int, val height: Int, val pixels: IntArray) {
    init { require(pixels.size == width * height) { "pixel count does not match size" } }

    /** The picture as a Skia image for the shaders; made on first use and kept, so a slider step uploads nothing. */
    val skia: org.jetbrains.skia.Image by lazy { LiveImages.skiaImage(this) }
}

/** The shader's CPU twin, for offscreen tests and machines without a usable GPU. */
internal object CpuApproximation {
    private val toLinear = FloatArray(256) { i ->
        val c = i / 255.0
        (if (c <= 0.04045) c / 12.92 else Math.pow((c + 0.055) / 1.055, 2.4)).toFloat()
    }
    private const val STEPS = 4096
    private val toSrgb = IntArray(STEPS + 1) { i ->
        val c = i / STEPS.toDouble()
        val v = if (c <= 0.0031308) c * 12.92 else 1.055 * Math.pow(c, 1 / 2.4) - 0.055
        Math.round(v * 255).toInt().coerceIn(0, 255)
    }

    /** A new picture; [source] is never changed. The result is the plain gains, clipped per channel. */
    fun apply(source: Argb, gains: FloatArray): Argb {
        require(gains.size == 3) { "three gains expected" }
        val out = IntArray(source.pixels.size)
        val rows = source.height
        val w = source.width
        IntStream.range(0, rows).parallel().forEach { y ->
            for (x in y * w until (y + 1) * w) {
                val p = source.pixels[x]
                val r = toSrgb[((toLinear[(p shr 16) and 255] * gains[0]).coerceIn(0f, 1f) * STEPS + 0.5f).toInt()]
                val g = toSrgb[((toLinear[(p shr 8) and 255] * gains[1]).coerceIn(0f, 1f) * STEPS + 0.5f).toInt()]
                val b = toSrgb[((toLinear[p and 255] * gains[2]).coerceIn(0f, 1f) * STEPS + 0.5f).toInt()]
                out[x] = (p and (0xFF shl 24)) or (r shl 16) or (g shl 8) or b
            }
        }
        return Argb(w, source.height, out)
    }

    private fun smooth(e0: Float, e1: Float, x: Float): Float {
        val t = ((x - e0) / (e1 - e0)).coerceIn(0f, 1f)
        return t * t * (3 - 2 * t)
    }

    /**
     * One channel (0 to 1) of the sharp picture [s] changed by what the proxy did: [s] + (plain - [p0]), where plain is
     * the blend of the rungs [l] and [h] at [t] and [p0] the proxy at the starting value. Where [s] is clipped (highlights,
     * deep shadows) the sum cannot be right, so the result goes towards the plain rung, only as far as the change is
     * big: with no change the result is [s] itself. Mirrored by [DifferenceShader].
     */
    fun differenceChannel(s: Float, p0: Float, l: Float, h: Float, t: Float): Float {
        val plain = l + (h - l) * t
        val d = plain - p0
        val sum = (s + d).coerceIn(0f, 1f)
        val clip = maxOf(smooth(0.90f, 0.99f, s), 1f - smooth(0.01f, 0.06f, s))
        val m = smooth(0f, 0.03f, Math.abs(d))
        return sum + (plain - sum) * clip * m
    }

    /** [p] as [width] x [height] with the proxy covering [area] of the sharp picture, by bilinear sampling (edges repeat). */
    fun scaled(p: Argb, width: Int, height: Int, area: ProxyArea): Argb {
        if (p.width == width && p.height == height && area == ProxyArea.FULL) return p
        val out = IntArray(width * height)
        IntStream.range(0, height).parallel().forEach { y ->
            val fy = ((((y + 0.5) / height) - area.y) / area.h * p.height - 0.5).coerceIn(0.0, p.height - 1.0)
            val y0 = fy.toInt()
            val y1 = minOf(y0 + 1, p.height - 1)
            val wy = fy - y0
            for (x in 0 until width) {
                val fx = ((((x + 0.5) / width) - area.x) / area.w * p.width - 0.5).coerceIn(0.0, p.width - 1.0)
                val x0 = fx.toInt()
                val x1 = minOf(x0 + 1, p.width - 1)
                val wx = fx - x0
                var px = 0
                for (shift in intArrayOf(24, 16, 8, 0)) {
                    fun c(xx: Int, yy: Int) = (p.pixels[yy * p.width + xx] shr shift) and 255
                    val top = c(x0, y0) * (1 - wx) + c(x1, y0) * wx
                    val bottom = c(x0, y1) * (1 - wx) + c(x1, y1) * wx
                    px = px or (Math.round(top * (1 - wy) + bottom * wy).toInt().coerceIn(0, 255) shl shift)
                }
                out[y * width + x] = px
            }
        }
        return Argb(width, height, out)
    }

    /** The shader's CPU twin: [sharp] changed by the blend of [low] and [high] at [t] minus [start], all proxies scaled to [sharp]. */
    fun difference(sharp: Argb, start: Argb, low: Argb, high: Argb, t: Float, area: ProxyArea = ProxyArea.FULL): Argb {
        val w = sharp.width
        val h = sharp.height
        val p0 = scaled(start, w, h, area)
        val l = scaled(low, w, h, area)
        val hi = scaled(high, w, h, area)
        val out = IntArray(sharp.pixels.size)
        IntStream.range(0, h).parallel().forEach { y ->
            for (x in y * w until (y + 1) * w) {
                var px = sharp.pixels[x] and (0xFF shl 24)
                for (shift in intArrayOf(16, 8, 0)) {
                    fun c(a: Argb) = ((a.pixels[x] shr shift) and 255) / 255f
                    val v = differenceChannel(c(sharp), c(p0), c(l), c(hi), t)
                    px = px or (Math.round(v * 255).coerceIn(0, 255) shl shift)
                }
                out[x] = px
            }
        }
        return Argb(w, h, out)
    }
}
