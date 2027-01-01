package io.github.brianm998.keylapse.cli

import io.github.brianm998.keylapse.core.SettingValue
import io.github.brianm998.keylapse.engine.AdobeProgram
import io.github.brianm998.keylapse.engine.Detection
import io.github.brianm998.keylapse.engine.FrameJob
import io.github.brianm998.keylapse.engine.FrameResult
import io.github.brianm998.keylapse.engine.OutputProbe
import io.github.brianm998.keylapse.engine.PhotoFormat
import io.github.brianm998.keylapse.engine.ProbeResult
import io.github.brianm998.keylapse.engine.TiffReader
import io.github.brianm998.keylapse.engine.TiffWriter
import io.github.brianm998.keylapse.engine.adobe.AdobeApps
import io.github.brianm998.keylapse.engine.adobe.AdobeEngine
import io.github.brianm998.keylapse.engine.adobe.AdobeInstall
import io.github.brianm998.keylapse.engine.adobe.AdobeLookupResult
import io.github.brianm998.keylapse.engine.adobe.AdobeSource
import io.github.brianm998.keylapse.engine.adobe.PhotoshopFinals
import io.github.brianm998.keylapse.platform.OperatingSystem
import io.github.brianm998.keylapse.platform.Platform
import io.github.brianm998.keylapse.render.ProResEncoder
import io.github.brianm998.keylapse.video.ExpectedVideo
import io.github.brianm998.keylapse.video.FrameRate
import io.github.brianm998.keylapse.video.ImageSequence
import io.github.brianm998.keylapse.video.VideoOutcome
import io.github.brianm998.keylapse.video.VideoProfile
import io.github.brianm998.keylapse.verify.BitDepthCheck
import io.github.brianm998.keylapse.verify.SettingsCheck
import io.github.brianm998.keylapse.verify.SettingsVerdict
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import io.github.brianm998.keylapse.engine.FinalsProgress
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.io.TempDir
import java.awt.image.BufferedImage
import java.net.URI
import java.util.concurrent.CopyOnWriteArrayList
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.APPEND
import java.nio.file.StandardOpenOption.CREATE
import javax.imageio.ImageIO
import kotlin.io.path.extension
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private fun probes(raw: Path) = listOf(0.0 to 5000, 1.0 to 5000, 0.0 to 3500, 0.0 to 7500).mapIndexed { i, (ev, k) ->
    FrameJob(raw, i, mapOf("Exposure2012" to SettingValue.Numeric(ev), "Temperature" to SettingValue.Numeric(k.toDouble())))
}

private fun followsXmp(script: String) =
    "CameraRAWSettingsType.CAMERA" !in script && !Regex("""\bo\s*\.\s*settings\s*=""").containsMatchIn(script)

object FakeOsascript {
    @JvmStatic fun main(args: Array<String>) {
        check(Files.exists(Path.of(args.first()))) // notification preceded launch
        val jsx = Path.of(args[args.lastIndex - 1])
        check(Files.isSameFile(jsx, Path.of("render.jsx")))
        check(args.any { "do javascript file jsxFile" in it })
        check(followsXmp(Files.readString(jsx)))
        val jobs = Files.readAllLines(Path.of("jobs.json"))
        check(jobs.first() == "[" && jobs.last() == "]")
        jobs.drop(1).dropLast(1).forEachIndexed { i, line ->
            val (rawUri, outUri, format) = line.removeSuffix(",").removeSurrounding("[\"", "\"]").split("\",\"")
            val raw = Path.of(URI(rawUri))
            val out = Path.of(URI(outUri))
            val xmp = raw.resolveSibling(raw.fileName.toString().substringBeforeLast('.') + ".xmp")
            check("Exposure2012" in Files.readString(xmp))
            val mode = Files.readString(raw)
            when (mode) {
                "deny" -> { System.err.println("Apple event error (-1743)"); return }
                "stall" -> Thread.sleep(60_000)
                "missing" -> Unit
                "broken" -> Files.writeString(out, "broken")
                // A wrong depth: 16-bit samples whatever was asked for.
                "shallow" -> TiffWriter.write8(out, 160, 160, 3, IntArray(160 * 160 * 3) { it % 200 })
                "deep" -> TiffWriter.write16(out, 160, 160, 3, IntArray(160 * 160 * 3) { 1000 + it / 3 }, bigEndian = true)
                else -> when (format) {
                    // Photoshop on macOS writes big-endian TIFFs (rgb48be once FFmpeg reads them).
                    "TIFF16" -> TiffWriter.write16(out, 160, 160, 3, IntArray(160 * 160 * 3) { 1000 + it / 3 }, bigEndian = true)
                    "TIFF8" -> TiffWriter.write8(out, 160, 160, 3, IntArray(160 * 160 * 3) { it % 200 })
                    "JPEG" -> ImageIO.write(BufferedImage(160, 160, BufferedImage.TYPE_INT_RGB), "jpg", out.toFile())
                    else -> error("unknown format $format")
                }
            }
            val lineOut = when (mode) {
                "silent" -> return@forEachIndexed
                "wrong" -> "OK 160 159"
                "error" -> "ERROR save failed"
                else -> "OK 160 160"
            }
            Files.writeString(Path.of("results.log"), "$i $lineOut\n", CREATE, APPEND)
            if (mode == "slow") Thread.sleep(700)
        }
    }
}

class PhotoshopFinalsTest {
    @TempDir lateinit var dir: Path
    private val quote = if (Platform.current().os == OperatingSystem.WINDOWS) "'" else "\""
    private val work get() = dir.resolve("résultats $quote test")
    private val source get() = dir.resolve("photos")
    private fun raw(mode: String) = Files.writeString(Files.createDirectories(source).resolve("été $quote $mode.ARW"), mode)

    private fun engine(root: Path = work): AdobeEngine {
        val install = AdobeInstall(AdobeProgram.PHOTOSHOP, dir, "27", null, AdobeSource.USER_PATH)
        val notice = dir.resolve("notice")
        val fake = listOf(
            ProcessHandle.current().info().command().orElseThrow(), "-cp", System.getProperty("keylapse.test.classpath"),
            FakeOsascript::class.java.name, notice.toString(),
        )
        val bridge = PhotoshopFinals(install, { Files.writeString(notice, it, CREATE, APPEND) }, fake, 4, 3.seconds)
        return AdobeEngine(null, root, photoshop = bridge)
    }

    @Test fun theFinishedCountFollowsTheCompleteLinesOfTheLog() = runBlocking {
        val seen = CopyOnWriteArrayList<Int>()
        val jobs = listOf("slow", "slow", "slow").mapIndexed { i, mode -> FrameJob(raw(mode), i + 7, emptyMap()) }
        val results = withContext(FinalsProgress { seen += it }) { engine().renderFinals(jobs).toList() }
        assertEquals(3, results.count { it is FrameResult.Ok }, results.toString())
        // More than one photo of the run has been counted before it ended, one at a time.
        assertEquals(listOf(1, 2, 3), seen.distinct(), seen.toString())
        assertEquals(seen.sorted(), seen.toList())
    }

    @Test fun scriptGuardsDocumentsAndDialogs() {
        val script = checkNotNull(javaClass.getResourceAsStream("/render.jsx")).bufferedReader().use { it.readText() }
        assertTrue(followsXmp(script))
        assertFalse(followsXmp(script.replace("var doc =", "o.settings = CameraRAWSettingsType.CAMERA; var doc =")))
        assertTrue("JPEGSaveOptions" in script && "BitsPerChannelType.EIGHT" in script && "TIFF8|JPEG" in script)
        assertTrue("BitsPerChannelType.SIXTEEN" in script && "ColorSpaceType.SRGB" in script && "embedColorProfile = true" in script)
        assertTrue("existing[app.documents[i].id]" in script && "if (existing[doc.id]) throw" in script)
        assertTrue(Regex("""finally\s*\{\s*doc.close""").containsMatchIn(script))
        assertTrue(Regex("""finally\s*\{\s*app.displayDialogs = old""").containsMatchIn(script))
        assertFalse("quit(" in script)
    }

    @Test fun checksBothLogAndFileAcrossChunks() = runBlocking {
        val engine = engine()
        assertFalse(engine.hasFastPreviews)
        assertIs<Detection.Installed>(engine.detect())
        val modes = listOf("ok", "missing", "broken", "error", "wrong", "silent", "last")
        val jobs = modes.mapIndexed { i, mode -> FrameJob(raw(mode), i + 40, emptyMap()) }
        val results = engine.renderFinals(jobs).toList()
        assertEquals(jobs.map { it.index }, results.map { it.index })
        assertEquals(listOf(40, 46), results.filterIsInstance<FrameResult.Ok>().map { it.index }, results.toString())
        assertEquals("save failed", assertIs<FrameResult.Failed>(results[3]).reason)
        assertEquals(1, Files.readString(dir.resolve("notice")).split("Keylapse").size - 1)
        assertEquals(modes.size.toLong(), Files.list(source).use { it.count() })
    }

    @Test fun everyFormatIsProducedAndChecked() = runBlocking {
        val engine = engine()
        assertEquals(PhotoFormat.entries.toSet(), engine.supportedFormats())
        for (format in PhotoFormat.entries) {
            val ok = assertIs<FrameResult.Ok>(engine.renderFinals(listOf(FrameJob(raw("ok$format"), 0, emptyMap())), format).toList().single())
            assertTrue(ok.file.toString().endsWith("." + format.extension))
            assertEquals(null, ok.label)
            val info = assertIs<ProbeResult.Ok>(OutputProbe.probe(ok.file)).info
            assertEquals(format.imageFormat, info.format)
            assertEquals(format.bitsPerSample, info.bitsPerSample)
            assertEquals(160 to 160, info.width to info.height)
            // A wrong size is rejected for every format.
            assertIs<FrameResult.Failed>(engine.renderFinals(listOf(FrameJob(raw("wrong"), 1, emptyMap())), format).toList().single())
        }
        // 16-bit samples in a file asked to be 8-bit are rejected; a broken JPEG too.
        for (format in listOf(PhotoFormat.TIFF8, PhotoFormat.JPEG)) {
            assertIs<FrameResult.Failed>(engine.renderFinals(listOf(FrameJob(raw("deep"), 2, emptyMap())), format).toList().single())
            assertIs<FrameResult.Failed>(engine.renderFinals(listOf(FrameJob(raw("broken"), 3, emptyMap())), format).toList().single())
        }
        // An 8-bit TIFF where 16-bit was asked for is rejected, too.
        assertIs<FrameResult.Failed>(
            engine.renderFinals(listOf(FrameJob(raw("shallow"), 4, emptyMap())), PhotoFormat.TIFF16).toList().single(),
        )
    }

    @Test fun photoshopFinalsEncodeToProRes() = runBlocking {
        val ffmpeg = System.getProperty("keylapse.ffmpeg", "ffmpeg")
        val ffprobe = System.getProperty("keylapse.ffprobe", "ffprobe")
        val available = listOf(ffmpeg, ffprobe).all {
            try {
                val p = ProcessBuilder(it, "-version").redirectErrorStream(true).start()
                p.inputStream.readAllBytes()
                p.waitFor() == 0
            } catch (e: Exception) {
                false
            }
        }
        assumeTrue(available, "ffmpeg and ffprobe are not installed")
        val jobs = (0 until 3).map { FrameJob(raw("ok$it"), it, emptyMap()) }
        val files = engine().renderFinals(jobs).toList().map { assertIs<FrameResult.Ok>(it).file }
        assertEquals(3, files.size)
        files.forEach { assertTrue(TiffReader.readInfo(it).bigEndian, "${it.fileName} is not big-endian") }
        val numbered = Files.createDirectories(dir.resolve("numbered"))
        files.forEachIndexed { i, f -> Files.copy(f, numbered.resolve("f%03d.tif".format(i))) }
        val expected = ExpectedVideo(VideoProfile.PRORES_422_HQ, 160, 160, FrameRate(24), files.size)
        val target = dir.resolve("out.mov")
        val outcome = ProResEncoder(ffmpeg, ffprobe).encode(ImageSequence(numbered, "f%03d.tif", 0, files.size), expected, target)
        val info = assertIs<VideoOutcome.Done>(outcome).info
        assertTrue(Files.size(target) > 0)
        assertEquals("prores", info.codecName)
        assertEquals("yuv422p10le", info.pixelFormat)
        assertEquals(160 to 160, info.width to info.height)
        assertEquals(files.size, info.decodedFrames)
    }

    @Test fun rejectsCameraOutputEvenWhenDepthPasses() = runBlocking {
        val files = engine().renderFinals(probes(raw("ignore"))).toList().map {
            val ok = assertIs<FrameResult.Ok>(it)
            assertFalse(ok.bitsVerified)
            ok.file
        }
        assertTrue(BitDepthCheck.check(files.first()).passed)
        assertEquals(SettingsVerdict.FAIL, SettingsCheck.check(files[0], files[1], files[2], files[3]).verdict)
    }

    @Test fun handlesRefusalAndStalls() = runBlocking {
        suspend fun failure(mode: String) = assertIs<FrameResult.Failed>(
            engine().renderFinals(listOf(FrameJob(raw(mode), 0, emptyMap()))).toList().single(),
        )
        assertTrue("System Settings > Privacy & Security > Automation" in failure("deny").reason)
        assertTrue("STALLED" in failure("stall").reason)
    }

    @Test fun refusesWorkInsidePhotosBeforeCreatingIt() = runBlocking {
        val root = source.resolve("work")
        val job = FrameJob(raw("ok"), 1, emptyMap())
        assertIs<FrameResult.Failed>(engine(root).renderFinals(listOf(job)).toList().single())
        assertFalse(Files.exists(root))
    }

    @Tag("photoshop-real")
    @Test fun realPhotoshopFollowsXmp() = runBlocking {
        val folder = System.getenv("KEYLAPSE_TEST_SEQUENCE")
        assumeTrue(folder != null, "needs KEYLAPSE_TEST_SEQUENCE")
        val found = AdobeApps.find(AdobeProgram.PHOTOSHOP, Platform.current().apps)
        assumeTrue(found is AdobeLookupResult.Found, "needs Photoshop on macOS")
        val raw = Files.list(Path.of(folder!!)).use { files ->
            files.filter { Files.isRegularFile(it) && it.extension.lowercase() in setOf("arw", "cr2", "cr3", "nef", "raf", "orf", "rw2") }
                .sorted().findFirst().orElseThrow()
        }
        val bridge = PhotoshopFinals((found as AdobeLookupResult.Found).selected, ::println)
        val files = AdobeEngine(null, work, photoshop = bridge).renderFinals(probes(raw)).toList().map { assertIs<FrameResult.Ok>(it).file }
        val depth = BitDepthCheck.check(files.first())
        assertTrue(depth.passed, depth.message)
        val settings = SettingsCheck.check(files[0], files[1], files[2], files[3])
        assertTrue(settings.passed, settings.message)
    }
}
