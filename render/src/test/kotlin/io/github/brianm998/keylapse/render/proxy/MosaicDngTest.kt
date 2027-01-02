package io.github.brianm998.keylapse.render.proxy

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class MosaicDngTest {
    /** Every directory entry of the first directory and the full-size image, by tag: (type, count, raw value field). */
    private fun tags(bytes: ByteArray): Pair<Map<Int, Long>, Map<Int, Long>> {
        val b = ByteBuffer.wrap(bytes).order(if (bytes[0] == 'I'.code.toByte()) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN)
        fun read(at: Int): Map<Int, Long> {
            val n = b.getShort(at).toInt() and 0xFFFF
            return (0 until n).associate { i ->
                val e = at + 2 + 12 * i
                val tag = b.getShort(e).toInt() and 0xFFFF
                val type = b.getShort(e + 2).toInt() and 0xFFFF
                tag to (if (type == 3) (b.getShort(e + 8).toLong() and 0xFFFF) else (b.getInt(e + 8).toLong() and 0xFFFFFFFFL))
            }
        }
        val first = read(b.getInt(4))
        return first to read(first.getValue(330).toInt())
    }

    private fun shrunk(m: TestMosaic, f: Int): ByteArray = MosaicDng.parse(m.bytes()).shrink(f)

    @Test fun `averages are exact for factors 4 and 8 in both byte orders`() {
        for (little in listOf(true, false)) for (f in listOf(4, 8)) {
            val m = TestMosaic(width = 160, height = 96, little = little)
            val out = shrunk(m, f)
            val (ow, oh, want) = TestMosaic.expected(m.sample, 160, 96, f)
            val info = MosaicDng.parse(out).info
            assertEquals(ow, info.width, "width, factor $f, little=$little")
            assertEquals(oh, info.height)
            assertEquals(little, info.littleEndian)
            val got = TestMosaic.readSamples(out, ow, oh, info.stripOffset.toInt())
            for (y in 0 until oh) for (x in 0 until ow) assertEquals(want(x, y), got(x, y), "sample $x,$y factor $f little=$little")
        }
    }

    @Test fun `the pattern and its phase are unchanged, and a colour never mixes with another`() {
        // The sample value says which of the four positions it came from, so any mixing would show.
        val m = TestMosaic(width = 64, height = 48, pattern = listOf(1, 0, 2, 1)) { x, y -> 1000 * (1 + x % 2 + 2 * (y % 2)) + (x / 2 + y / 2) % 7 }
        val out = shrunk(m, 4)
        val info = MosaicDng.parse(out).info
        assertEquals(listOf(1, 0, 2, 1), info.pattern)
        val got = TestMosaic.readSamples(out, info.width, info.height, info.stripOffset.toInt())
        for (y in 0 until info.height) for (x in 0 until info.width) {
            assertEquals(1 + x % 2 + 2 * (y % 2), got(x, y) / 1000, "position $x,$y")
        }
    }

    @Test fun `tags are rewritten, digests are gone and the file ends after the strip`() {
        val m = TestMosaic(
            width = 160, height = 96, activeArea = listOf(0, 0, 96, 160), cropOrigin = 8 to 4, cropSize = 140 to 80,
        )
        for (f in listOf(4, 8)) {
            val out = shrunk(m, f)
            val (first, raw) = tags(out)
            val ow = 160 / (2 * f) * 2
            val oh = 96 / (2 * f) * 2
            assertEquals(ow.toLong(), raw.getValue(256))
            assertEquals(oh.toLong(), raw.getValue(257))
            assertEquals(oh.toLong(), raw.getValue(278))
            assertEquals(ow.toLong() * oh * 2, raw.getValue(279))
            assertEquals(out.size.toLong(), raw.getValue(273) + raw.getValue(279))
            assertFalse(50972 in first || 51111 in first)
            assertTrue(330 in first)
            val info = MosaicDng.parse(out).info
            assertFalse(info.hasDigests)
            assertEquals(listOf(0, 0, oh, ow), info.activeArea)
            val origin = assertNotNull(info.cropOrigin)
            val size = assertNotNull(info.cropSize)
            assertEquals(0, origin.first % 2)
            assertEquals(0, origin.second % 2)
            assertEquals(8 / f / 2 * 2 to 4 / f / 2 * 2, origin)
            assertTrue(origin.first + size.first <= ow && origin.second + size.second <= oh)
            assertEquals(140 / f, size.first)
            assertEquals(80 / f, size.second)
        }
    }

    @Test fun `an active area that does not start at zero is scaled and keeps even edges`() {
        val m = TestMosaic(
            width = 64, height = 48, activeArea = listOf(8, 16, 44, 60), cropOrigin = 8 to 12, cropSize = 40 to 28,
        )
        val info = MosaicDng.parse(shrunk(m, 4)).info
        assertEquals(listOf(2, 4, 10, 14), info.activeArea)
        assertEquals(2 to 2, info.cropOrigin)
        // The crop would be 10 by 7 but only 8 columns and 6 rows are left after its origin.
        assertEquals(8 to 6, info.cropSize)
    }

    @Test fun `a file without crop tags gets none`() {
        val info = MosaicDng.parse(shrunk(TestMosaic(), 4)).info
        assertEquals(null, info.cropOrigin)
        assertEquals(null, info.cropSize)
        assertEquals(null, info.activeArea)
    }

    @Test fun `a file that is already shrunk by 8 can be opened again`() {
        val once = shrunk(TestMosaic(width = 256, height = 128), 8)
        val info = MosaicDng.parse(once).info
        assertEquals(32, info.width)
        assertEquals(16, info.height)
    }

    private fun refused(bytes: ByteArray, damaged: Boolean? = null): MosaicRefused {
        val e = assertFailsWith<MosaicRefused> { MosaicDng.parse(bytes) }
        if (damaged != null) assertEquals(damaged, e.damaged, e.message)
        return e
    }

    @Test fun `X-Trans, linear, tiled and compressed images are refused as not supported`() {
        refused(TestMosaic(dimension = 6 to 6, pattern = List(36) { it % 3 }).bytes(), damaged = false)
        refused(TestMosaic(photometric = 34892).bytes(), damaged = false)
        refused(TestMosaic(tiled = true).bytes(), damaged = false)
        refused(TestMosaic(compression = 7).bytes(), damaged = false)
        refused(TestMosaic(trailer = 40).bytes(), damaged = false)
    }

    @Test fun `truncated and garbage files are refused without a crash`() {
        val good = TestMosaic().bytes()
        refused(good.copyOf(good.size - 1), damaged = true)
        for (cut in listOf(0, 3, 7, 8, 20, 100, 200, good.size / 2)) refused(good.copyOf(cut))
        refused(ByteArray(64) { 'x'.code.toByte() }, damaged = false)
        refused("MM\u0000+".toByteArray() + ByteArray(32), damaged = false)
        // Every prefix and every single-byte damage of the header area must end in a refusal or a result, never another exception.
        for (cut in 0 until 400) try { MosaicDng.parse(good.copyOf(cut)) } catch (_: MosaicRefused) { }
        for (at in 0 until 400) {
            val bad = good.copyOf()
            bad[at] = (bad[at] + 0x55).toByte()
            try { MosaicDng.parse(bad).shrink(4) } catch (_: MosaicRefused) { }
        }
    }

    @Test fun `an image too small to shrink is refused`() {
        assertFailsWith<MosaicRefused> { MosaicDng.parse(TestMosaic(width = 6, height = 6).bytes()).shrink(4) }
    }

    /** The converter copies it on, and the Adobe engine turns the preview by it. */
    @Test fun `a proxy keeps the camera's orientation`() {
        for (little in listOf(true, false)) for (orientation in 1..8) {
            val out = shrunk(TestMosaic(little = little, orientation = orientation), 4)
            val b = ByteBuffer.wrap(out).order(if (little) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN)
            val at = b.getInt(4)
            val entry = (0 until b.getShort(at)).map { at + 2 + it * 12 }.single { b.getShort(it).toInt() == 274 }
            assertEquals(orientation, b.getShort(entry + 8).toInt())
        }
    }
}
