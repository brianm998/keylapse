package io.github.brianm998.keylapse.engine.adobe

import io.github.brianm998.keylapse.engine.Detection
import io.github.brianm998.keylapse.engine.FrameJob
import io.github.brianm998.keylapse.engine.FrameResult
import io.github.brianm998.keylapse.engine.PhotoFormat
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import io.github.brianm998.keylapse.engine.FinalsProgress
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.io.TempDir
import java.awt.image.BufferedImage
import java.util.concurrent.CopyOnWriteArrayList
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class DngConverterTest {
    @TempDir lateinit var dir: Path
    private val java = ProcessHandle.current().info().command().orElseThrow()
    private val classpath = System.getProperty("keylapse.test.classpath")

    private fun main(cls: Class<*>) = listOf(java, "-cp", classpath, cls.name)

    private fun converter(batch: Int = 2) =
        DngConverter(main(FakeDngConverter::class.java), main(FakeExifTool::class.java), batchSize = batch, stallTimeout = 2.seconds)

    private val starts get() = dir.resolve("exiftool-starts.txt")

    // Counts ExifTool starts, so nothing may be ended for being slow: a loaded machine can take over 2 s to start a JVM.
    private fun countingConverter(batch: Int) = DngConverter(
        main(FakeDngConverter::class.java),
        listOf(java, "-Dkeylapse.fake.starts=$starts", "-cp", classpath, FakeExifTool::class.java.name),
        batchSize = batch, stallTimeout = 30.seconds,
    )

    private fun exifToolStarts() = if (Files.exists(starts)) Files.readAllLines(starts).map { it.toInt() } else emptyList()

    private fun frames(vararg modes: String): List<DngFrame> {
        val scratch = Files.createDirectories(dir.resolve("scratch"))
        return modes.mapIndexed { i, mode -> DngFrame(i, Files.writeString(scratch.resolve("frame-$i.ARW"), mode)) }
    }

    private fun run(vararg modes: String, output: DngOutput = DngOutput.Preview(100)): List<FrameResult> = runBlocking {
        val f = frames(*modes)
        converter().render(f, output, dir.resolve("scratch"), dir.resolve("results"))
    }

    @Test fun `previews succeed in chunks and are shrunk, and the intermediate DNG goes`() {
        val results = run("ok", "ok", "ok")
        val oks = results.map { assertIs<FrameResult.Ok>(it) }
        for (ok in oks) {
            val image = ImageIO.read(ok.file.toFile())
            assertEquals(100, maxOf(image.width, image.height))
            assertEquals(null, ok.label)
        }
        assertEquals(2, Files.list(dir.resolve("scratch")).use { s -> s.filter { Regex("attempt1-batch\\d\\.log").matches(it.fileName.toString()) }.count() }.toInt())
        assertFalse(Files.list(dir.resolve("scratch/dng")).use { it.findAny().isPresent })
    }

    @Test fun `a good batch costs one ExifTool start`() {
        val f = frames("ok", "ok", "ok", "ok")
        val results = runBlocking { countingConverter(4).render(f, DngOutput.Preview(100), dir.resolve("scratch"), dir.resolve("results")) }
        results.forEach { assertIs<FrameResult.Ok>(it) }
        assertEquals(listOf(4), exifToolStarts())
    }

    @Test fun `a DNG without a JPEG fails alone after one extra call`() {
        val f = frames("ok", "nopreview", "ok")
        val results = runBlocking { countingConverter(3).render(f, DngOutput.Preview(100), dir.resolve("scratch"), dir.resolve("results")) }
        assertIs<FrameResult.Ok>(results[0])
        val failed = assertIs<FrameResult.Failed>(results[1])
        assertTrue("No usable preview" in failed.reason, failed.reason)
        assertIs<FrameResult.Ok>(results[2])
        assertEquals(listOf(3, 1), exifToolStarts())
    }

    @Test fun `an error line fails the frame despite exit code 0, and others still succeed`() {
        val results = run("ok", "fail", "ok")
        assertIs<FrameResult.Ok>(results[0])
        val failed = assertIs<FrameResult.Failed>(results[1])
        assertTrue("Failed to convert" in failed.reason)
        assertIs<FrameResult.Ok>(results[2])
    }

    @Test fun `a proxy without JpgFromRaw gives its preview from PreviewImage, a full raw does not`() = runBlocking {
        val scratch = Files.createDirectories(dir.resolve("scratch"))
        val proxy = DngFrame(0, Files.writeString(scratch.resolve("frame-0.dng"), "previewonly"), fromProxy = true)
        val full = DngFrame(1, Files.writeString(scratch.resolve("frame-1.ARW"), "previewonly"))
        val results = converter().render(listOf(proxy, full), DngOutput.Preview(100), scratch, dir.resolve("results"))
        assertIs<FrameResult.Ok>(results[0])
        assertIs<FrameResult.Failed>(results[1])
        // The 8-bit final route never uses PreviewImage, proxy or not.
        val final = DngFrame(2, Files.writeString(scratch.resolve("frame-2.dng"), "previewonly"), fromProxy = true)
        assertIs<FrameResult.Failed>(converter().render(listOf(final), DngOutput.EightBitFinal, scratch, dir.resolve("finals")).single())
    }

    @Test fun `a batch of 8x proxies without JpgFromRaw costs two ExifTool starts`() = runBlocking {
        val scratch = Files.createDirectories(dir.resolve("scratch"))
        val f = (0 until 4).map { DngFrame(it, Files.writeString(scratch.resolve("frame-$it.dng"), "previewonly"), fromProxy = true) }
        val results = countingConverter(4).render(f, DngOutput.Preview(100), scratch, dir.resolve("results"))
        results.forEach { assertIs<FrameResult.Ok>(it) }
        assertEquals(listOf(4, 4), exifToolStarts())
    }

    @Test fun `missing, empty and previewless outputs fail the frame`() {
        val results = run("empty", "nopreview")
        assertTrue(results.all { it is FrameResult.Failed })
    }

    @Test fun `a stalled converter is ended and the unfinished frame is retried once`() {
        val started = System.nanoTime()
        val results = run("ok", "hang")
        assertIs<FrameResult.Ok>(results[0])
        assertIs<FrameResult.Ok>(results[1])
        assertTrue((System.nanoTime() - started) / 1e9 < 60)
    }

    @Test fun `a frame that hangs again fails after one retry`() {
        val results = run("hangalways")
        assertIs<FrameResult.Failed>(results[0])
    }

    @Test fun `files the converter refuses do not fail their neighbours`() {
        val f = frames("ok", "refuse", "ok", "refuse", "ok")
        val results = runBlocking { converter(batch = 5).render(f, DngOutput.Preview(100), dir.resolve("scratch"), dir.resolve("results")) }
        for (i in listOf(0, 2, 4)) assertIs<FrameResult.Ok>(results[i])
        for (i in listOf(1, 3)) {
            val failed = assertIs<FrameResult.Failed>(results[i])
            assertTrue("does not accept" in failed.reason && !failed.retryable, failed.reason)
        }
    }

    @Test fun `a frame that always hangs does not fail its neighbours`() {
        val f = frames("hangalways", "ok", "ok")
        val results = runBlocking { converter(batch = 3).render(f, DngOutput.Preview(100), dir.resolve("scratch"), dir.resolve("results")) }
        assertIs<FrameResult.Failed>(results[0])
        assertIs<FrameResult.Ok>(results[1])
        assertIs<FrameResult.Ok>(results[2])
    }

    @Test fun `a converter that hangs on every frame is given up on`() {
        val f = frames(*Array(6) { "hangalways" })
        val results = runBlocking { converter(batch = 6).render(f, DngOutput.Preview(100), dir.resolve("scratch"), dir.resolve("results")) }
        assertTrue(results.all { it is FrameResult.Failed })
        val retries = Files.list(dir.resolve("scratch")).use { s -> s.filter { Regex("attempt2-batch\\d+\\.log").matches(it.fileName.toString()) }.count() }
        assertEquals(3, retries)
    }

    @Test fun `the 8-bit final is a full-size TIFF with its label`() {
        val ok = assertIs<FrameResult.Ok>(run("ok", output = DngOutput.EightBitFinal)[0])
        assertEquals("8-bit final", ok.label)
        assertTrue(ok.file.toString().endsWith(".tif"))
        val image = ImageIO.read(ok.file.toFile())
        assertEquals(400, image.width)
        assertFalse(ok.bitsVerified)
    }

    @Test fun `the finished count rises within a batch, counts each frame once and the 8-bit route still makes 8-bit files`() {
        val seen = CopyOnWriteArrayList<Int>()
        val f = frames("slow", "slow", "fail", "slow")
        val results = runBlocking {
            withContext(FinalsProgress { seen += it }) {
                converter().render(f, DngOutput.EightBitFinal, dir.resolve("scratch"), dir.resolve("results"))
            }
        }
        assertEquals(listOf(true, true, false, true), results.map { it is FrameResult.Ok })
        // The first batch (two frames) shows one finished before its program ends; the count never exceeds the
        // frames the converter made a DNG for, and a frame that is run again is not counted twice.
        assertEquals(1, seen.first(), seen.toString())
        assertEquals(seen.sorted(), seen.toList())
        assertEquals(seen.distinct(), seen.toList())
        assertTrue(seen.last() <= 3, seen.toString())
        for (ok in results.filterIsInstance<FrameResult.Ok>()) {
            assertEquals("8-bit final", ok.label)
            assertEquals(8, ImageIO.read(ok.file.toFile()).colorModel.getComponentSize(0))
        }
    }

    @Test fun `the JPEG final is the extracted JPEG, byte for byte`() {
        val ok = assertIs<FrameResult.Ok>(run("ok", output = DngOutput.JpegFinal)[0])
        assertEquals("8-bit final", ok.label)
        assertTrue(ok.file.toString().endsWith(".jpg"))
        val expected = ByteArrayOutputStream().also { ImageIO.write(BufferedImage(400, 200, BufferedImage.TYPE_INT_RGB), "jpg", it) }
        assertTrue(expected.toByteArray().contentEquals(Files.readAllBytes(ok.file)))
        assertFalse(Files.list(dir.resolve("scratch/jpg")).use { it.findAny().isPresent })
    }

    @Test fun `without Photoshop the engine makes both 8-bit formats and refuses 16-bit`() = runBlocking {
        val app = dir.resolve("Adobe DNG Converter.app")
        Files.writeString(Files.createDirectories(app.resolve("Contents/MacOS")).resolve("Adobe DNG Converter"), "")
        val install = AdobeInstall(io.github.brianm998.keylapse.engine.AdobeProgram.DNG_CONVERTER, app, "16.0", null, AdobeSource.USER_PATH)
        val engine = AdobeEngine(install, dir.resolve("work"), converterFactory = { converter() })
        assertEquals(setOf(PhotoFormat.TIFF8, PhotoFormat.JPEG), engine.supportedFormats())
        val source = Files.createDirectories(dir.resolve("photos"))
        val job = FrameJob(Files.writeString(source.resolve("a.ARW"), "ok"), 7, emptyMap())
        val jpeg = assertIs<FrameResult.Ok>(engine.renderFinals(listOf(job), PhotoFormat.JPEG).toList().single())
        assertTrue(jpeg.file.toString().endsWith(".jpg"))
        assertEquals("8-bit final", jpeg.label)
        val refused = assertIs<FrameResult.Failed>(engine.renderFinals(listOf(job), PhotoFormat.TIFF16).toList().single())
        assertFalse(refused.retryable)
    }

    @Test fun `the engine never gives 16-bit finals and never reuses previews for 8-bit finals`() = runBlocking {
        val app = dir.resolve("Adobe DNG Converter.app")
        val exe = Files.createDirectories(app.resolve("Contents/MacOS")).resolve("Adobe DNG Converter")
        Files.writeString(exe, "")
        val install = AdobeInstall(io.github.brianm998.keylapse.engine.AdobeProgram.DNG_CONVERTER, app, "16.0", null, AdobeSource.USER_PATH)
        val engine = AdobeEngine(install, dir.resolve("work"), converterFactory = { converter() })
        assertEquals(Detection.Installed("16.0", exe), engine.detect())
        val source = Files.createDirectories(dir.resolve("photos"))
        val job = FrameJob(Files.writeString(source.resolve("a.ARW"), "ok"), 7, emptyMap())
        assertIs<FrameResult.Failed>(engine.renderFinals(listOf(job)).toList().single())
        val preview = assertIs<FrameResult.Ok>(engine.renderPreviews(listOf(job), 100).toList().single())
        val final = assertIs<FrameResult.Ok>(engine.renderFinals(listOf(job), PhotoFormat.TIFF8).toList().single())
        assertEquals(7, final.index)
        assertEquals("8-bit final", final.label)
        assertTrue(preview.file != final.file)
        assertEquals(400, ImageIO.read(final.file.toFile()).width)
        assertEquals(listOf("a.ARW"), Files.list(source).use { s -> s.map { it.fileName.toString() }.toList() })
    }

    /** Sequence folders also hold sidecars and checksums. The import's own list is in `metadata`, which engines may not depend on. */
    private fun isRaw(file: Path): Boolean {
        val name = file.fileName.toString()
        return !name.startsWith("._") && name.substringAfterLast('.', "").lowercase() in setOf("arw", "cr2", "cr3", "dng", "nef", "orf", "raf", "rw2")
    }

    /** Needs the real program, ExifTool and a sequence folder; skipped otherwise. */
    @Test fun `real converter renders 500 previews`() = runBlocking {
        val folder = System.getenv("KEYLAPSE_TEST_SEQUENCE")
        val app = Path.of("/Applications/Adobe DNG Converter.app")
        val exe = app.resolve("Contents/MacOS/Adobe DNG Converter")
        assumeTrue(folder != null && Files.isRegularFile(exe), "needs KEYLAPSE_TEST_SEQUENCE and Adobe DNG Converter")
        val raws = Files.list(Path.of(folder!!)).use { s -> s.filter { Files.isRegularFile(it) && isRaw(it) }.sorted().toList() }
        assumeTrue(raws.isNotEmpty(), "no supported raws in KEYLAPSE_TEST_SEQUENCE")
        val jobs = (0 until 500).map { FrameJob(raws[it % raws.size], it, emptyMap()) }
        val install = AdobeInstall(io.github.brianm998.keylapse.engine.AdobeProgram.DNG_CONVERTER, app, "unknown", null, AdobeSource.APPLICATIONS_FOLDER)
        val results = AdobeEngine(install, dir.resolve("real")).renderPreviews(jobs, 1600).toList()
        assertEquals(500, results.size)
        assertEquals(emptyList(), results.filterIsInstance<FrameResult.Failed>().map { it.reason }.take(5))
    }
}
