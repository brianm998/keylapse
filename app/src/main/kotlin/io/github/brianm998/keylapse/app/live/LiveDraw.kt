package io.github.brianm998.keylapse.app.live

import org.jetbrains.skia.Canvas
import org.jetbrains.skia.FilterMipmap
import org.jetbrains.skia.FilterMode
import org.jetbrains.skia.FilterTileMode
import org.jetbrains.skia.Image
import org.jetbrains.skia.Matrix33
import org.jetbrains.skia.MipmapMode
import org.jetbrains.skia.Paint
import org.jetbrains.skia.Rect
import org.jetbrains.skia.Shader

/**
 * The part of the sharp picture that a proxy picture covers, as fractions of it (x, y, width, height). RawTherapee's
 * proxies cover a slightly different area (see the stage note), so the proxies are laid onto the sharp picture by this.
 */
internal data class ProxyArea(val x: Double, val y: Double, val w: Double, val h: Double) {
    companion object { val FULL = ProxyArea(0.0, 0.0, 1.0, 1.0) }
}

/**
 * What to draw for one step of a drag when the graphics card blends it: the pictures stay the same for a whole drag and
 * only the numbers change, so a step uploads nothing and allocates no picture. [cpu] is the twin for tests and for
 * machines where the shader cannot be made.
 */
internal sealed class LiveDraw {
    abstract val width: Int
    abstract val height: Int

    /** The picture this draws, made on the CPU. Allocates; never call it on the drag's hot path. */
    abstract fun cpu(): Argb

    /** Draws into the rectangle 0,0 to [w],[h] of [canvas]. */
    abstract fun paint(canvas: Canvas, w: Float, h: Float)

    protected fun draw(canvas: Canvas, w: Float, h: Float, shader: Shader) {
        Paint().use { paint ->
            paint.shader = shader
            canvas.drawRect(Rect.makeWH(w, h), paint)
        }
        shader.close()
    }

    protected fun place(image: Image, w: Float, h: Float, area: ProxyArea = ProxyArea.FULL, smooth: Boolean = true): Shader {
        val sx = (w * area.w / image.width).toFloat()
        val sy = (h * area.h / image.height).toFloat()
        val matrix = Matrix33(sx, 0f, (w * area.x).toFloat(), 0f, sy, (h * area.y).toFloat(), 0f, 0f, 1f)
        return image.makeShader(FilterTileMode.CLAMP, FilterTileMode.CLAMP, FilterMipmap(FilterMode.LINEAR, MipmapMode.NONE), matrix)
    }

    /** [base] with per-channel [gains] (the estimate). */
    class Gains(val base: Argb, val gains: FloatArray, private val apply: (Argb, FloatArray) -> Argb = CpuApproximation::apply) : LiveDraw() {
        override val width get() = base.width
        override val height get() = base.height
        override fun cpu() = apply(base, gains)
        override fun paint(canvas: Canvas, w: Float, h: Float) = draw(canvas, w, h, ExposureShader.make(place(base.skia, w, h), gains))
    }

    /**
     * The picture between rungs [low] and [high] at [t]. With a [sharp] picture and the proxy at the starting value
     * ([start]) it is `sharp + blend - start` instead, so detail stays; the result at the starting value is [sharp].
     * [sharp] and [start] are both given or both null.
     */
    class Difference(
        val sharp: Argb?, val start: Argb?, val low: Argb, val high: Argb, val t: Float, val area: ProxyArea = ProxyArea.FULL,
    ) : LiveDraw() {
        init { require((sharp == null) == (start == null)) { "sharp and start go together" } }
        override val width get() = (sharp ?: low).width
        override val height get() = (sharp ?: low).height
        override fun cpu(): Argb =
            if (sharp == null || start == null) SliderLadder.blend(low, high, t.toDouble())
            else CpuApproximation.difference(sharp, start, low, high, t, area)

        override fun paint(canvas: Canvas, w: Float, h: Float) {
            val s = sharp
            val p0 = start
            val shader = if (s == null || p0 == null) {
                DifferenceShader.make(place(low.skia, w, h, area), place(low.skia, w, h, area), place(low.skia, w, h, area), place(high.skia, w, h, area), t, 0f)
            } else {
                DifferenceShader.make(place(s.skia, w, h), place(p0.skia, w, h, area), place(low.skia, w, h, area), place(high.skia, w, h, area), t, 1f)
            }
            draw(canvas, w, h, shader)
        }
    }
}

/** Whether the shaders can be made on this machine; when not, the CPU twins draw. Decided once. */
internal object ShaderSupport {
    val available: Boolean by lazy {
        try {
            ExposureShader.SKSL
            DifferenceShader.compiles() && ExposureShader.compiles()
        } catch (_: Throwable) {
            false
        }
    }
}
