package io.github.brianm998.keylapse.core.suggest

import io.github.brianm998.keylapse.core.FrameInfo
import kotlin.math.log2

/** Exposure value at ISO 100 from metadata: log2(N^2 / t) - log2(ISO / 100). NaN when a field is missing. */
fun cameraExposure(info: FrameInfo?): Double {
    val t = info?.shutterSeconds?.takeIf { it > 0 }
    val n = info?.aperture?.takeIf { it > 0 }
    val iso = info?.iso?.takeIf { it > 0 }
    return if (t == null || n == null || iso == null) Double.NaN else log2(n * n / t) - log2(iso / 100.0)
}

/** Camera exposure per frame for the planner; NaN where metadata is missing. */
fun cameraExposures(infos: List<FrameInfo?>): DoubleArray = DoubleArray(infos.size) { cameraExposure(infos[it]) }
