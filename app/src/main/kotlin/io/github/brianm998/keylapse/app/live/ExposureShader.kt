package io.github.brianm998.keylapse.app.live

import io.github.brianm998.keylapse.engine.BoostModel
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

    /** The same with Boost: gains without clipping, then saturation and vibrance as in [CpuApproximation], then clip. */
    val SKSL_BOOST = """
        uniform shader image;
        uniform float3 gain;
        uniform float2 boost;
        float3 toLinear(float3 c) {
            return mix(c / 12.92, pow((c + 0.055) / 1.055, float3(2.4)), step(0.04045, c));
        }
        float3 toSrgb(float3 c) {
            c = clamp(c, 0.0, 1.0);
            return mix(c * 12.92, 1.055 * pow(c, float3(1.0 / 2.4)) - 0.055, step(0.0031308, c));
        }
        half4 main(float2 xy) {
            half4 p = image.eval(xy);
            float3 c = toLinear(float3(p.rgb)) * gain;
            float hi = max(c.r, max(c.g, c.b));
            float lo = min(c.r, min(c.g, c.b));
            float chroma = hi > 0.0 ? clamp((hi - lo) / hi, 0.0, 1.0) : 0.0;
            float k = (1.0 + boost.x) * (1.0 + boost.y * (1.0 - chroma));
            float l = dot(c, float3(0.2126, 0.7152, 0.0722));
            return half4(half3(toSrgb(float3(l) + (c - float3(l)) * k)), p.a);
        }
    """.trimIndent()

    private val effect: RuntimeEffect by lazy { RuntimeEffect.makeForShader(SKSL) }
    private val boostEffect: RuntimeEffect by lazy { RuntimeEffect.makeForShader(SKSL_BOOST) }

    /** A shader that applies [gains] and then [boost] to [image]; without [boost] it is the plain one. */
    fun make(image: Shader, gains: FloatArray, boost: BoostModel?): Shader {
        if (boost == null) return make(image, gains)
        require(gains.size == 3) { "three gains expected" }
        return RuntimeShaderBuilder(boostEffect).apply {
            child("image", image)
            uniform("gain", gains[0], gains[1], gains[2])
            uniform("boost", boost.saturation.toFloat(), boost.vibrance.toFloat())
        }.makeShader()
    }

    /** A shader that applies [gains] (red, green, blue, linear) to [image]. */
    fun make(image: Shader, gains: FloatArray): Shader {
        require(gains.size == 3) { "three gains expected" }
        return RuntimeShaderBuilder(effect).apply {
            child("image", image)
            uniform("gain", gains[0], gains[1], gains[2])
        }.makeShader()
    }
}
