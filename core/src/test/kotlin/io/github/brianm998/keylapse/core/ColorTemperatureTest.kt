package io.github.brianm998.keylapse.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ColorTemperatureTest {
    @Test
    fun `5000 kelvin is 200 mired`() {
        assertEquals(200.0, kelvinToMired(5000.0), 1e-9)
    }

    @Test
    fun `non-positive kelvin is rejected`() {
        assertFailsWith<IllegalArgumentException> { kelvinToMired(0.0) }
    }
}
