package io.github.brianm998.keylapse.core

/** Converts a colour temperature in kelvin to mired (micro reciprocal degrees). */
fun kelvinToMired(kelvin: Double): Double {
    require(kelvin > 0.0) { "kelvin must be positive: $kelvin" }
    return 1_000_000.0 / kelvin
}
