package io.github.brianm998.keylapse.app.live

import org.jetbrains.skia.RuntimeEffect
import org.jetbrains.skia.RuntimeShaderBuilder
import org.jetbrains.skia.Shader

/** The live-slider approximation as a Skia runtime shader: sRGB to linear, per-channel gains, back to sRGB. */
internal object ExposureShader {
    val SKSL = """
        uniform shader image;
        uniform float3 gain;
        half3 toLinear(half3 c) {
            return mix(c / 12.92, pow((c + 0.055) / 1.055, half3(2.4)), step(0.04045, c));
        }
        half3 toSrgb(half3 c) {
            c = clamp(c, 0.0, 1.0);
            return mix(c * 12.92, 1.055 * pow(c, half3(1.0 / 2.4)) - 0.055, step(0.0031308, c));
        }
        half4 main(float2 xy) {
            half4 p = image.eval(xy);
            return half4(toSrgb(toLinear(p.rgb) * half3(gain)), p.a);
        }
    """.trimIndent()

    private val effect: RuntimeEffect by lazy { RuntimeEffect.makeForShader(SKSL) }

    fun compiles(): Boolean = effect != null

    /** A shader that applies [gains] (red, green, blue, linear) to [image]. */
    fun make(image: Shader, gains: FloatArray): Shader {
        require(gains.size == 3) { "three gains expected" }
        return RuntimeShaderBuilder(effect).apply {
            child("image", image)
            uniform("gain", gains[0], gains[1], gains[2])
        }.makeShader()
    }
}
