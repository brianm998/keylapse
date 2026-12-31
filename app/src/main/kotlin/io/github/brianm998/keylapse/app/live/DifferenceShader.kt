package io.github.brianm998.keylapse.app.live

import org.jetbrains.skia.RuntimeEffect
import org.jetbrains.skia.RuntimeShaderBuilder
import org.jetbrains.skia.Shader

/**
 * `sharp + blend(low, high, t) - start` as a Skia runtime shader (see [CpuApproximation.differenceChannel], which it
 * mirrors). With [k] 0 it draws the plain blend of the rungs. The children are placed by the caller, so each may have its own size.
 */
internal object DifferenceShader {
    val SKSL = """
        uniform shader sharp;
        uniform shader start;
        uniform shader low;
        uniform shader high;
        uniform float t;
        uniform float k;
        half4 main(float2 xy) {
            half3 s = sharp.eval(xy).rgb;
            half3 p0 = start.eval(xy).rgb;
            half3 l = low.eval(xy).rgb;
            half3 h = high.eval(xy).rgb;
            half3 plain = mix(l, h, half(t));
            if (k < 0.5) return half4(plain, 1.0);
            half3 d = plain - p0;
            half3 sum = clamp(s + d, 0.0, 1.0);
            half3 clip = max(smoothstep(0.90, 0.99, s), 1.0 - smoothstep(0.01, 0.06, s));
            half3 m = smoothstep(0.0, 0.03, abs(d));
            return half4(sum + (plain - sum) * clip * m, 1.0);
        }
    """.trimIndent()

    private val effect: RuntimeEffect by lazy { RuntimeEffect.makeForShader(SKSL) }

    fun compiles(): Boolean = effect != null

    fun make(sharp: Shader, start: Shader, low: Shader, high: Shader, t: Float, k: Float): Shader =
        RuntimeShaderBuilder(effect).apply {
            child("sharp", sharp)
            child("start", start)
            child("low", low)
            child("high", high)
            uniform("t", t)
            uniform("k", k)
        }.makeShader()
}
