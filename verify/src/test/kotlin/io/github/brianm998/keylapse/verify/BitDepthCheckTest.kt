package io.github.brianm998.keylapse.verify

import io.github.brianm998.keylapse.engine.TiffWriter
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BitDepthCheckTest {
    private val dir: Path = createTempDirectory("keylapse-bitdepth")

    @AfterTest fun cleanup() { dir.toFile().deleteRecursively() }

    /** [value] gets x, y and channel and returns a 0..65535 sample. */
    private fun tiff(w: Int, h: Int, ch: Int = 3, bigEndian: Boolean = false, value: (Int, Int, Int) -> Int): Path {
        val s = IntArray(w * h * ch)
        for (y in 0 until h) for (x in 0 until w) for (c in 0 until ch) s[(y * w + x) * ch + c] = value(x, y, c)
        val p = dir.resolve("t${System.nanoTime()}.tif")
        TiffWriter.write16(p, w, h, ch, s, bigEndian, rowsPerStrip = 7)
        return p
    }

    private fun gradient(w: Int, x: Int, c: Int) = ((x * 65535L) / (w - 1)).toInt().let { if (c == 1) (it * 9 / 10 + 3) else it }

    @Test fun acceptsGenuine16BitGradient() {
        val w = 2000
        val r = BitDepthCheck.check(tiff(w, 100) { x, y, c -> (gradient(w, x, c) + y * 3 % 5).coerceIn(0, 65535) })
        assertEquals(BitDepthVerdict.PASS, r.verdict, r.message)
        assertTrue(r.passed)
        assertFalse(r.allMultiplesOf257)
        assertTrue(r.levels.all { it > 1024 }, "${r.levels}")
        assertEquals(16, r.bitsPerSample)
    }

    @Test fun acceptsPhotoshopSixteenBitScale() {
        // Photoshop's 16-bit mode has 32,769 levels (0..32768), written scaled to 0..65535.
        val w = 2000
        val r = BitDepthCheck.check(tiff(w, 100) { x, y, c ->
            val level = ((gradient(w, x, c) + y % 3).coerceIn(0, 65535) * 32768L / 65535).toInt()
            (level * 65535L / 32768).toInt()
        })
        assertEquals(BitDepthVerdict.PASS, r.verdict, r.message)
        assertTrue(r.levels.all { it in 1025..32769 }, "${r.levels}")
    }

    @Test fun acceptsBigEndian() {
        val w = 2000
        val r = BitDepthCheck.check(tiff(w, 100, bigEndian = true) { x, y, c -> (gradient(w, x, c) + y % 3).coerceIn(0, 65535) })
        assertTrue(r.passed, r.message)
    }

    @Test fun rejectsPadded8Bit() {
        val w = 600
        val r = BitDepthCheck.check(tiff(w, 200) { x, _, _ -> (x * 255 / (w - 1)) * 257 })
        assertEquals(BitDepthVerdict.FAIL, r.verdict)
        assertTrue(r.allMultiplesOf257)
        assertTrue(r.levels.all { it <= 256 })
    }

    @Test fun rejectsTooFewLevelsThatAreNotPadded() {
        val w = 1200
        val r = BitDepthCheck.check(tiff(w, 150) { x, _, _ -> x * 65535 / (w - 1) / 64 * 64 + 1 })
        assertEquals(BitDepthVerdict.FAIL, r.verdict, r.message)
        assertFalse(r.allMultiplesOf257)
    }

    @Test fun rejects8BitTiff() {
        val p = dir.resolve("eight.tif")
        // Minimal 8-bit grey TIFF, 4x4.
        val b = java.nio.ByteBuffer.allocate(8 + 16 + 2 + 9 * 12 + 4).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        b.put('I'.code.toByte()).put('I'.code.toByte()).putShort(42).putInt(24)
        b.position(24); b.putShort(9)
        fun e(tag: Int, type: Int, v: Int) { b.putShort(tag.toShort()).putShort(type.toShort()).putInt(1); b.putInt(v) }
        e(256, 4, 4); e(257, 4, 4); e(258, 3, 8); e(259, 3, 1); e(262, 3, 1)
        e(273, 4, 8); e(277, 3, 1); e(278, 4, 4); e(279, 4, 16)
        java.nio.file.Files.write(p, b.array())
        val r = BitDepthCheck.check(p)
        assertEquals(BitDepthVerdict.FAIL, r.verdict)
        assertEquals(8, r.bitsPerSample)
        assertFalse(r.passed)
    }

    @Test fun tooSmallIsNotAPass() {
        val r = BitDepthCheck.check(tiff(80, 80) { x, y, _ -> x * 800 + y })
        assertFalse(r.passed)
        assertEquals(BitDepthVerdict.INCONCLUSIVE, r.verdict)
        assertTrue(r.levels.isEmpty())
    }

    @Test fun borderIsIgnored() {
        // Smooth gradient only in the 40-pixel border; the inside is flat.
        val r = BitDepthCheck.check(tiff(300, 300, 1) { x, y, _ ->
            if (x < 40 || y < 40 || x >= 260 || y >= 260) x * 200 + y + 1 else 12345
        })
        assertEquals(BitDepthVerdict.INCONCLUSIVE, r.verdict)
        assertEquals(listOf(1), r.levels)
    }

    @Test fun flatOrDarkIsInconclusiveWithAdvice() {
        val flat = BitDepthCheck.check(tiff(300, 300) { _, _, _ -> 1000 })
        assertEquals(BitDepthVerdict.INCONCLUSIVE, flat.verdict)
        assertTrue(flat.message.contains("brighter"))
        val black = BitDepthCheck.check(tiff(300, 300) { _, _, _ -> 0 })
        assertEquals(BitDepthVerdict.INCONCLUSIVE, black.verdict)
        val dark = BitDepthCheck.check(tiff(500, 300) { x, y, _ -> 100 + (x + y) % 40 })
        assertEquals(BitDepthVerdict.INCONCLUSIVE, dark.verdict)
        assertTrue(dark.message.contains("brighter"))
    }

    @Test fun reportsEachChannelSeparately() {
        val w = 2000
        // Channel 2 is flat, so the weakest channel decides.
        val r = BitDepthCheck.check(tiff(w, 100) { x, y, c -> if (c == 2) 5000 else (gradient(w, x, c) + y % 5).coerceIn(0, 65535) })
        assertEquals(3, r.levels.size)
        assertEquals(1, r.levels[2])
        assertFalse(r.passed)
    }

    @Test fun twelveMegapixelFileStreams() {
        val w = 4000
        val h = 3000
        val p = dir.resolve("big.tif")
        val s = IntArray(w * h * 3)
        for (y in 0 until h) for (x in 0 until w) {
            val v = (x * 65535L / (w - 1)).toInt()
            val i = (y * w + x) * 3
            s[i] = v; s[i + 1] = (v + y % 7).coerceAtMost(65535); s[i + 2] = (v + y % 11).coerceAtMost(65535)
        }
        TiffWriter.write16(p, w, h, 3, s, rowsPerStrip = 16)
        val r = BitDepthCheck.check(p)
        assertTrue(r.passed, r.message)
        assertEquals(w, r.width)
    }
}
