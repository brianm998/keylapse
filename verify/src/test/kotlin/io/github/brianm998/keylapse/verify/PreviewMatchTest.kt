package io.github.brianm998.keylapse.verify

import io.github.brianm998.keylapse.engine.TiffWriter
import java.awt.image.BufferedImage
import java.nio.file.Path
import javax.imageio.ImageIO
import kotlin.io.path.createTempDirectory
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PreviewMatchTest {
    private val dir: Path = createTempDirectory("keylapse-previewmatch")
    private val w = 400
    private val h = 200

    @AfterTest fun cleanup() { dir.toFile().deleteRecursively() }

    /** Smooth 16-bit picture; [gain] scales each channel in linear light. */
    private fun value(x: Int, y: Int, c: Int): Double = (0.1 + 0.6 * x / w + 0.2 * y / h) * (0.9 + 0.1 * c)

    private fun encode16(linear: Double): Int {
        val v = linear.coerceIn(0.0, 1.0)
        val s = if (v <= 0.0031308) v * 12.92 else 1.055 * v.pow(1 / 2.4) - 0.055
        return (s * 65535).roundToInt()
    }

    private fun final(gain: DoubleArray = doubleArrayOf(1.0, 1.0, 1.0)): Path {
        val s = IntArray(w * h * 3)
        for (y in 0 until h) for (x in 0 until w) for (c in 0..2) s[(y * w + x) * 3 + c] = encode16(value(x, y, c) * gain[c])
        val p = dir.resolve("final${System.nanoTime()}.tif")
        TiffWriter.write16(p, w, h, 3, s, rowsPerStrip = 20)
        return p
    }

    /** A preview of size pw x ph made independently: samples the same picture at pixel centres, 8-bit sRGB. */
    private fun preview(pw: Int, ph: Int, gain: DoubleArray = doubleArrayOf(1.0, 1.0, 1.0)): Path {
        val img = BufferedImage(pw, ph, BufferedImage.TYPE_INT_RGB)
        for (y in 0 until ph) for (x in 0 until pw) {
            var rgb = 0
            for (c in 0..2) {
                val fx = ((x + 0.5) * w / pw).toInt().coerceAtMost(w - 1)
                val fy = ((y + 0.5) * h / ph).toInt().coerceAtMost(h - 1)
                rgb = rgb or ((encode16(value(fx, fy, c) * gain[c]) / 257.0).roundToInt() shl (16 - 8 * c))
            }
            img.setRGB(x, y, rgb)
        }
        val p = dir.resolve("preview${System.nanoTime()}.png")
        ImageIO.write(img, "png", p.toFile())
        return p
    }

    @Test fun matchingImagesPass() {
        val r = PreviewMatch.compare(final(), preview(100, 50))
        assertEquals(PreviewVerdict.PASS, r.verdict, r.message)
        assertTrue(r.median <= PreviewMatch.MAX_MEDIAN_DIFFERENCE)
        assertTrue(r.bias.all { kotlin.math.abs(it) < PreviewMatch.MAX_CHANNEL_BIAS }, "${r.bias}")
        assertEquals(3, r.bias.size)
        assertTrue(r.p99ok())
    }

    private fun PreviewMatchReport.p99ok() = percentile99 >= median && mean >= 0.0

    @Test fun shiftedWhiteBalanceFailsOnBias() {
        val r = PreviewMatch.compare(final(), preview(100, 50, doubleArrayOf(1.25, 1.0, 0.8)))
        assertEquals(PreviewVerdict.FAIL, r.verdict, r.message)
        assertTrue(r.message.contains("bias"), r.message)
    }

    @Test fun onePixelSizeDifferenceStillAligns() {
        for ((pw, ph) in listOf(101 to 50, 100 to 51, 99 to 49)) {
            val r = PreviewMatch.compare(final(), preview(pw, ph))
            assertEquals(PreviewVerdict.PASS, r.verdict, "${pw}x$ph: ${r.message}")
            assertEquals(pw, r.width)
        }
    }

    @Test fun previewThatIgnoredTheSettingsFails() {
        // The final was rendered two stops brighter; the preview was not.
        val r = PreviewMatch.compare(final(DoubleArray(3) { 4.0 }), preview(100, 50))
        assertEquals(PreviewVerdict.FAIL, r.verdict, r.message)
        assertTrue(r.message.contains("median"), r.message)
        assertFalse(r.passed)
    }

    @Test fun wrongShapeFails() {
        val r = PreviewMatch.compare(final(), preview(100, 80))
        assertEquals(PreviewVerdict.FAIL, r.verdict, r.message)
    }

    @Test fun unreadablePreviewFails() {
        val bad = dir.resolve("bad.png").also { java.nio.file.Files.writeString(it, "nope") }
        assertEquals(PreviewVerdict.FAIL, PreviewMatch.compare(final(), bad).verdict)
    }

    @Test fun twoPreviewsOfTheSamePictureMatchAtAnotherSize() {
        val r = PreviewMatch.comparePreviews(preview(200, 100), preview(100, 50))
        assertEquals(PreviewVerdict.PASS, r.verdict, r.message)
        assertEquals(PreviewVerdict.PASS, PreviewMatch.comparePreviews(preview(100, 50), preview(100, 50)).verdict)
    }

    @Test fun twoPreviewsWithAColourShiftFail() {
        val r = PreviewMatch.comparePreviews(preview(200, 100), preview(100, 50, doubleArrayOf(1.25, 1.0, 0.8)))
        assertEquals(PreviewVerdict.FAIL, r.verdict, r.message)
        assertTrue(r.message.contains("bias"), r.message)
    }

    @Test fun aPreviewLargerThanItsReferenceFails() {
        assertEquals(PreviewVerdict.FAIL, PreviewMatch.comparePreviews(preview(100, 50), preview(200, 100)).verdict)
    }

    @Test fun aPreviewThatTrimmedAThinBorderStillMatchesTheSameArea() {
        // 200x100 reference against a 200x98 preview of the same picture, 1 px trimmed top and bottom.
        val ref = preview(200, 100)
        val trimmed = BufferedImage(200, 98, BufferedImage.TYPE_INT_RGB)
        val src = ImageIO.read(ref.toFile())
        for (y in 0 until 98) for (x in 0 until 200) trimmed.setRGB(x, y, src.getRGB(x, y + 1))
        val p = dir.resolve("trimmed.png")
        ImageIO.write(trimmed, "png", p.toFile())
        val r = PreviewMatch.comparePreviews(ref, p)
        assertEquals(PreviewVerdict.PASS, r.verdict, r.message)
    }

    @Test fun aTrulyDifferentShapeIsStillRejected() {
        assertEquals(PreviewVerdict.FAIL, PreviewMatch.comparePreviews(preview(200, 100), preview(200, 80)).verdict)
    }
}
