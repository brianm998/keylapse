package io.github.brianm998.keylapse.core.deflicker

import kotlin.math.sqrt

/** New deflicker layer (EV per frame) and the RMS of the error that was measured. */
data class StepResult(val layer: DoubleArray, val rmsError: Double)

/**
 * One deflicker pass: error = target - measured; layer += error / gain.
 * [gain] is per frame. Inputs are not changed. The RMS is of the error before correction.
 */
fun deflickerStep(
    target: DoubleArray,
    measured: DoubleArray,
    gain: DoubleArray,
    layer: DoubleArray,
): StepResult {
    require(target.size == measured.size && target.size == gain.size && target.size == layer.size) {
        "arrays differ in length"
    }
    val out = DoubleArray(layer.size)
    var sum = 0.0
    for (i in layer.indices) {
        val e = target[i] - measured[i]
        sum += e * e
        out[i] = layer[i] + e / gain[i].coerceIn(GAIN_MIN, GAIN_MAX)
    }
    return StepResult(out, if (layer.isEmpty()) 0.0 else sqrt(sum / layer.size))
}

/** Same with one gain for every frame. */
fun deflickerStep(
    target: DoubleArray,
    measured: DoubleArray,
    gain: Double,
    layer: DoubleArray,
): StepResult = deflickerStep(target, measured, DoubleArray(layer.size) { gain }, layer)
