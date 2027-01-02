package io.github.brianm998.keylapse.engine.adobe

import io.github.brianm998.keylapse.engine.AdobeProgram
import io.github.brianm998.keylapse.engine.FrameJob
import io.github.brianm998.keylapse.engine.FrameResult
import io.github.brianm998.keylapse.engine.PhotoFormat
import io.github.brianm998.keylapse.process.JobLog
import io.github.brianm998.keylapse.process.ProcessRunner
import io.github.brianm998.keylapse.process.ProcessSpec
import io.github.brianm998.keylapse.process.Verdict
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.io.TempDir
import java.awt.image.BufferedImage
import java.io.IOException
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

class DngOrientationTest {
    @TempDir lateinit var dir: Path
    private val java = ProcessHandle.current().info().command().orElseThrow()
    private val classpath = System.getProperty("keylapse.test.classpath")

    /**
     * From the EXIF definition: which corners of the sensor's picture (R G over B W) end up top left, top right,
     * bottom left and bottom right. For 6, for example, the sensor's left column is the top of the picture.
     */
    private val corners = mapOf(
        1 to "RGBW", 2 to "GRWB", 3 to "WBGR", 4 to "BWRG", 5 to "RBGW", 6 to "BRWG", 7 to "WGBR", 8 to "GWRB",
    )

    private fun letter(rgb: Int): Char {
        fun on(shift: Int) = (rgb shr shift and 0xFF) > 127
        return when (Triple(on(16), on(8), on(0))) {
            Triple(true, false, false) -> 'R'
            Triple(false, true, false) -> 'G'
            Triple(false, false, true) -> 'B'
            Triple(true, true, true) -> 'W'
            else -> '?'
        }
    }

    private fun corners(image: BufferedImage): String {
        val (x, y) = image.width / 4 to image.height / 4
        return listOf(x to y, image.width - 1 - x to y, x to image.height - 1 - y, image.width - 1 - x to image.height - 1 - y)
            .map { letter(image.getRGB(it.first, it.second)) }.joinToString("")
    }

    private fun render(output: DngOutput, vararg modes: String): List<FrameResult> = runBlocking {
        fun main(cls: Class<*>) = listOf(java, "-cp", classpath, cls.name)
        val scratch = Files.createDirectories(dir.resolve("scratch"))
        val frames = modes.mapIndexed { i, mode -> DngFrame(i, Files.writeString(scratch.resolve("frame-$i.ARW"), mode)) }
        DngConverter(main(FakeDngConverter::class.java), main(FakeExifTool::class.java), stallTimeout = 30.seconds)
            .render(frames, output, scratch, dir.resolve("results"))
    }

    private fun checkAll(output: DngOutput, long: Int, short: Int) {
        val results = render(output, *Array(8) { "turned ${it + 1}" })
        for (orientation in 1..8) {
            val image = ImageIO.read(assertIs<FrameResult.Ok>(results[orientation - 1]).file.toFile())
            val size = if (orientation >= 5) short to long else long to short
            assertEquals(size, image.width to image.height, "orientation $orientation")
            assertEquals(corners.getValue(orientation), corners(image), "orientation $orientation")
        }
    }

    @Test fun `previews are upright for every orientation`() = checkAll(DngOutput.Preview(100), 100, 50)

    @Test fun `8-bit TIFF finals are upright for every orientation`() = checkAll(DngOutput.EightBitFinal, 400, 200)

    @Test fun `JPEG finals are upright for every orientation`() = checkAll(DngOutput.JpegFinal, 400, 200)

    @Test fun `a turned JPEG final keeps its colour at full resolution`() {
        val jpeg = Files.readAllBytes(assertIs<FrameResult.Ok>(render(DngOutput.JpegFinal, "turned 6").single()).file)
        // The frame header (SOF0): marker, length, precision, height, width, 3 components of id, sampling, table.
        val at = (0 until jpeg.size - 1).first { jpeg[it] == 0xFF.toByte() && jpeg[it + 1] == 0xC0.toByte() }
        assertEquals(listOf(0x11, 0x11, 0x11), (0 until 3).map { jpeg[at + 11 + it * 3].toInt() })
    }

    @Test fun `a DNG without the tag is upright and one that cannot be read fails`() {
        val (tagless, broken) = render(DngOutput.Preview(100), "notag", "nottiff")
        assertEquals("RGBW", corners(ImageIO.read(assertIs<FrameResult.Ok>(tagless).file.toFile())))
        val failed = assertIs<FrameResult.Failed>(broken)
        assertTrue("orientation" in failed.reason, failed.reason)
    }

    @Test fun `the tag is read in both byte orders, and unknown values count as upright`() {
        fun read(bytes: ByteArray) = DngOrientation.read(Files.write(dir.resolve("x.dng"), bytes))
        for (order in listOf(ByteOrder.LITTLE_ENDIAN, ByteOrder.BIG_ENDIAN)) {
            for (n in 1..8) assertEquals(n, read(FakeDng.directory(n, order)))
            for (n in listOf(0, 9, 65535)) assertEquals(1, read(FakeDng.directory(n, order)))
            assertEquals(1, read(FakeDng.directory(null, order)))
        }
        for (cut in 0 until 34) assertFailsWith<IOException> { read(FakeDng.directory(6).copyOf(cut)) }
    }

    @Test fun `every pixel moves to its place, with odd sizes too`() {
        val w = 5
        val h = 3
        val image = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
        for (y in 0 until h) for (x in 0 until w) image.setRGB(x, y, y * 16 + x)
        for (orientation in 1..8) {
            val out = DngOrientation.upright(image, orientation)
            assertEquals(if (orientation >= 5) h to w else w to h, out.width to out.height)
            for (y in 0 until out.height) for (x in 0 until out.width) {
                val (sx, sy) = when (orientation) {
                    1 -> x to y
                    2 -> w - 1 - x to y
                    3 -> w - 1 - x to h - 1 - y
                    4 -> x to h - 1 - y
                    5 -> y to x
                    6 -> y to h - 1 - x
                    7 -> w - 1 - y to h - 1 - x
                    else -> w - 1 - y to x
                }
                assertEquals(sy * 16 + sx, out.getRGB(x, y) and 0xFFFFFF, "orientation $orientation at $x,$y")
            }
        }
    }

    /**
     * The real converter on copies of one raw, each with another orientation written by ExifTool. Every output must be
     * the picture of orientation 1, moved as EXIF says. Skipped without the program or a sequence folder.
     */
    @Test fun `real converter pictures are upright for every orientation`() = runBlocking {
        val folder = System.getenv("KEYLAPSE_TEST_SEQUENCE")
        val app = Path.of("/Applications/Adobe DNG Converter.app")
        assumeTrue(folder != null && Files.isRegularFile(app.resolve("Contents/MacOS/Adobe DNG Converter")), "needs KEYLAPSE_TEST_SEQUENCE and Adobe DNG Converter")
        val raw = Files.list(Path.of(folder!!)).use { s ->
            s.filter { !it.fileName.toString().startsWith("._") && it.fileName.toString().lowercase().endsWith(".arw") }.sorted().findFirst().orElse(null)
        }
        assumeTrue(raw != null, "no ARW in KEYLAPSE_TEST_SEQUENCE")
        val photos = Files.createDirectories(dir.resolve("photos"))
        val jobs = (1..8).map { orientation ->
            val copy = Files.copy(raw!!, photos.resolve("turned-$orientation.ARW"))
            val spec = ProcessSpec(listOf("exiftool", "-q", "-overwrite_original", "-n", "-IFD0:Orientation=$orientation", copy.toString()), photos, totalTimeout = 1.minutes)
            val run = JobLog(dir.resolve("exiftool-$orientation.log")).use { ProcessRunner().run(spec, it) { Verdict.Accepted } }
            assertTrue(run.accepted, "ExifTool could not write the orientation")
            FrameJob(copy, orientation, emptyMap())
        }
        val install = AdobeInstall(AdobeProgram.DNG_CONVERTER, app, "unknown", null, AdobeSource.APPLICATIONS_FOLDER)
        val engine = AdobeEngine(install, dir.resolve("work"))
        check("preview", engine.renderPreviews(jobs, 1600).toList(), 1.5)
        check("8-bit TIFF", engine.renderFinals(jobs, PhotoFormat.TIFF8).toList(), 0.0)
        check("JPEG", engine.renderFinals(jobs, PhotoFormat.JPEG).toList(), 1.5)
    }

    private fun check(what: String, results: List<FrameResult>, limit: Double) {
        // One picture at a time: eight full-size ones do not fit in a test's memory.
        fun picture(r: FrameResult): BufferedImage =
            if (r is FrameResult.Failed) error("$what ${r.index}: ${r.reason}") else ImageIO.read((r as FrameResult.Ok).file.toFile())
        val first = picture(results[0]).let { image ->
            BufferedImage(image.width, image.height, BufferedImage.TYPE_INT_RGB).also {
                for (y in 0 until it.height) for (x in 0 until it.width) it.setRGB(x, y, image.getRGB(x, y))
            }
        }
        assertTrue(first.width > first.height, "the sample must be a landscape photo")
        for (orientation in 1..8) {
            val expected = DngOrientation.upright(first, orientation)
            val image = picture(results[orientation - 1])
            assertEquals(expected.width to expected.height, image.width to image.height, "$what, orientation $orientation")
            var sum = 0L
            for (y in 0 until image.height) for (x in 0 until image.width) {
                val a = expected.getRGB(x, y)
                val b = image.getRGB(x, y)
                for (shift in listOf(0, 8, 16)) sum += abs((a shr shift and 0xFF) - (b shr shift and 0xFF))
            }
            val mean = sum / (3.0 * image.width * image.height)
            println("$what, orientation $orientation: ${image.width}x${image.height}, mean difference %.3f of 255".format(mean))
            assertTrue(mean <= limit, "$what, orientation $orientation differs by $mean")
        }
    }
}
