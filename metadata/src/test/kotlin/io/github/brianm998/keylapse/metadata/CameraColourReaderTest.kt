package io.github.brianm998.keylapse.metadata

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CameraColourReaderTest {
    private val m1 = "0.6886 -0.2314 -0.0094 -0.5285 1.2967 0.258 -0.0681 0.129 0.7468"
    private val m2 = "0.6389 -0.1703 -0.0378 -0.4562 1.2265 0.2587 -0.067 0.1489 0.655"

    private fun json(body: String) = """[{"SourceFile":"x.dng",$body}]"""

    @Test
    fun `two matrices`() {
        val r = CameraColourJson.parse(json(""""ColorMatrix1":"$m1","ColorMatrix2":"$m2","CalibrationIlluminant1":17,"CalibrationIlluminant2":21"""))
        val c = assertNotNull(r.colour)
        assertEquals(2, c.matrices.size)
        assertEquals(2856.0, c.matrices[0].temperature)
        assertEquals(0.6389, c.d65().v[0])
    }

    @Test
    fun `order of the illuminants does not matter`() {
        val r = CameraColourJson.parse(json(""""ColorMatrix1":"$m2","ColorMatrix2":"$m1","CalibrationIlluminant1":21,"CalibrationIlluminant2":17"""))
        assertEquals(0.6389, assertNotNull(r.colour).d65().v[0])
    }

    @Test
    fun `one D65 matrix`() {
        val r = CameraColourJson.parse(json(""""ColorMatrix1":"$m2","CalibrationIlluminant1":21"""))
        assertEquals(1, assertNotNull(r.colour).matrices.size)
    }

    @Test
    fun `missing tags`() {
        assertNull(CameraColourJson.parse(json(""""Make":"x"""")).colour)
        assertNull(CameraColourJson.parse("[{}]").colour)
        assertNull(CameraColourJson.parse("[]").colour)
        assertNull(CameraColourJson.parse("nonsense").colour)
        assertNull(CameraColourJson.parse(json(""""ColorMatrix1":"$m2"""")).colour) // no illuminant
    }

    @Test
    fun `bad numbers`() {
        for (bad in listOf("1 2 3", "a b c d e f g h i", "1 2 3 4 5 6 7 8 NaN", "1 2 3 4 5 6 7 8 Infinity", "1 2 3 4 5 6 7 8 9", "0 0 0 0 0 0 0 0 0", "")) {
            val r = CameraColourJson.parse(json(""""ColorMatrix1":"$bad","CalibrationIlluminant1":21"""))
            assertNull(r.colour, bad)
            assertTrue(r.reason!!.isNotBlank())
        }
    }

    @Test
    fun `a bad second matrix refuses the lot`() {
        assertNull(CameraColourJson.parse(json(""""ColorMatrix1":"$m1","ColorMatrix2":"1 2","CalibrationIlluminant1":17,"CalibrationIlluminant2":21""")).colour)
    }

    @Test
    fun `no D65`() {
        assertNull(CameraColourJson.parse(json(""""ColorMatrix1":"$m1","ColorMatrix2":"$m2","CalibrationIlluminant1":17,"CalibrationIlluminant2":23""")).colour)
        assertNull(CameraColourJson.parse(json(""""ColorMatrix1":"$m1","CalibrationIlluminant1":17""")).colour)
    }

    @Test
    fun `an ExifTool error gives nothing`() {
        assertNull(CameraColourJson.parse(json(""""Error":"File format error"""")).colour)
    }

    @Test
    fun `arguments only read`() {
        val c = CameraColourArguments.command("exiftool", java.nio.file.Path.of("a.dng"))
        assertTrue("-json" in c && "-n" in c)
    }
}
