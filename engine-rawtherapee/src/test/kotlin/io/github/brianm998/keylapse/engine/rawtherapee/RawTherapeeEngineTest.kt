package io.github.brianm998.keylapse.engine.rawtherapee

import io.github.brianm998.keylapse.core.InterpolationKind
import io.github.brianm998.keylapse.core.SettingValue.Numeric
import io.github.brianm998.keylapse.engine.*
import io.github.brianm998.keylapse.platform.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.io.path.extension
import kotlin.test.*

class RawTherapeeEngineTest {
    @TempDir lateinit var dir: Path
    private val source get() = dir.resolve("original photos")
    private val work get() = dir.resolve("work space")
    private val java = Path.of(ProcessHandle.current().info().command().orElseThrow())

    private fun engine(
        banner: String = "RawTherapee, version 5.13",
        root: Path = work,
        installed: Boolean = true,
        program: Path = java,
        counter: Path? = null,
    ): RawTherapeeEngine {
        val host = Platform.current()
        val locator = object : ToolLocator by host.tools {
            override fun executableNames(tool: Tool) = emptyList<String>()
        }
        val platform = Platform(host.os, locator, host.appDirs, host.cloner, host.diskSpace)
        val count = listOfNotNull(counter?.let { "-Dkeylapse.fake.starts=$it" })
        val command = listOf(java.toString()) + count + listOf("-cp", System.getProperty("keylapse.test.classpath"), FakeRawTherapee::class.java.name, banner)
        return RawTherapeeEngine(root, if (installed) program else null, platform, { command }, 2)
    }

    private fun jobs(vararg modes: String): List<FrameJob> {
        Files.createDirectories(source)
        return modes.mapIndexed { i, mode ->
            val raw = Files.writeString(source.resolve("input $i.ARW"), mode)
            val settings = if (mode == "warm") mapOf("Temperature" to Numeric(8000.0)) else emptyMap()
            FrameJob(raw, i + 10, settings)
        }
    }

    @Test fun declaresItsTrackColours() {
        val colours = RawTherapeeControls.entries.associate { it.spec.key to it.spec.trackColour }
        assertEquals(TrackColour.BLUE_YELLOW, colours["Temperature"])
        // Green is a multiplier: more of it means greener, so the track runs magenta to green. [UNTESTED] against a render.
        assertEquals(TrackColour.MAGENTA_GREEN, colours["Green"])
        assertEquals(TrackColour.GREY_MULTICOLOUR, colours["Vibrance/Pastels"])
        assertEquals(TrackColour.GREY_MULTICOLOUR, colours["Exposure/Saturation"])
        val coloured = setOf("Temperature", "Green", "Vibrance/Pastels", "Exposure/Saturation")
        assertTrue(colours.filterKeys { it !in coloured }.values.all { it == TrackColour.NEUTRAL })
    }

    @Test fun detection() = runBlocking {
        assertEquals(Detection.NotInstalled, engine(installed = false).detect())
        assertTrue(assertIs<Detection.Broken>(engine("unrelated 2.0").detect()).reason.isNotBlank())
        assertEquals(Detection.Installed("5.13", java), engine().detect())
    }

    @Test fun controlsAndProfiles() {
        val controls = engine().controls("5.13").associateBy { it.key }
        assertEquals(InterpolationKind.LINEAR, controls.getValue("Compensation").interpolation)
        assertEquals(InterpolationKind.MIRED, controls.getValue("Temperature").interpolation)
        assertEquals(1.0, controls.getValue("Green").default)
        val camera = Pp3Writer.write("5.10", emptyMap(), null)
        assertContains(camera, "Version=349")
        assertContains(camera, "Setting=Camera")
        assertFalse("Temperature=" in camera || "[Resize]" in camera)
        val old = Locale.getDefault(Locale.Category.FORMAT)
        try {
            Locale.setDefault(Locale.Category.FORMAT, Locale.GERMANY)
            val values = mapOf("Compensation" to Numeric(-0.75), "Temperature" to Numeric(4000.6), "Green" to Numeric(1.05))
            val profile = Pp3Writer.write("5.13.1", values, 640)
            for (line in listOf("Version=353", "Compensation=-0.75", "Temperature=4001", "Green=1.05",
                "Setting=Custom", "OutputProfile=RTv4_sRGB", "Width=640", "Height=640")) {
                assertContains(profile.lines(), line)
            }
        } finally {
            Locale.setDefault(Locale.Category.FORMAT, old)
        }
    }

    @Test fun onlyProvenControlsAreExposedButCandidatesAreWritten() {
        val shown = engine().controls("5.13").map { it.key }
        assertEquals(listOf("Compensation", "Temperature", "Green", "Exposure/Brightness", "Exposure/Contrast", "Vibrance/Pastels", "Exposure/Saturation", "Exposure/Black", "Shadows & Highlights/Highlights", "Shadows & Highlights/Shadows"), shown)
        assertEquals(listOf("rt-brightness", "rt-contrast", "rt-black", "rt-highlights", "rt-shadows"), engine().controls("5.13").filter { it.group == "Tone" }.map { it.cliName })
        val candidates = engine().candidateControls("5.13").map { it.key }
        assertContains(candidates, "Exposure/Contrast")
        assertContains(candidates, "Shadows & Highlights/Shadows")
        val pp3 = Pp3Writer.write("5.13", mapOf("Exposure/Contrast" to Numeric(25.0), "Shadows & Highlights/Shadows" to Numeric(40.0)), null).lines()
        val exposure = pp3.indexOf("[Exposure]")
        assertTrue(pp3.indexOf("Contrast=25") > exposure && pp3.indexOf("Contrast=25") < pp3.indexOf("[White Balance]"))
        assertTrue(pp3.indexOf("[Shadows & Highlights]") > 0)
        assertContains(pp3, "Shadows=40")
        assertContains(pp3, "Enabled=true")
        assertFailsWith<IllegalArgumentException> { Pp3Writer.write("5.13", mapOf("Exposure/Contrast" to Numeric(500.0)), null) }
        assertFalse("Contrast=" in Pp3Writer.write("5.13", emptyMap(), null))
    }

    @Test fun colourControlsAreGroupedAndWrittenInTheirSections() {
        val specs = engine().controls("5.13")
        val color = specs.filter { it.group == "Color" }
        assertEquals(listOf("rt-vibrance", "rt-saturation"), color.map { it.cliName })
        assertEquals(listOf("temperature", "tint"), specs.filter { it.group == "White Balance" }.map { it.cliName })
        assertEquals(null, specs.single { it.key == "Compensation" }.group)
        assertTrue(specs.none { it.cliName == "vibrance" || it.cliName == "saturation" })
        val pp3 = Pp3Writer.write("5.13", mapOf("Vibrance/Pastels" to Numeric(30.0), "Exposure/Saturation" to Numeric(-45.0)), null).lines()
        // Saturation belongs to [Exposure] even though the Vibrance section is listed first.
        assertTrue(pp3.indexOf("Saturation=-45") in pp3.indexOf("[Exposure]")..pp3.indexOf("[Vibrance]"), pp3.toString())
        assertTrue(pp3.indexOf("Pastels=30") > pp3.indexOf("[Vibrance]"))
        assertContains(pp3, "Enabled=true")
    }

    @Test fun batchesAndPartialFailures() = runBlocking {
        val jobs = jobs("normal", "warm", "different", "missing", "garbage", "jpeg", "normal", "short")
        val original = Files.writeString(source.resolve("input 0.ARW.pp3"), "keep")
        val results = engine().renderFinals(jobs).toList()
        assertEquals(jobs.map { it.index }, results.map { it.index })
        assertEquals(listOf(10, 11, 16), results.filterIsInstance<FrameResult.Ok>().map { it.index }, results.toString())
        for (ok in results.filterIsInstance<FrameResult.Ok>()) {
            assertFalse(ok.bitsVerified)
            assertEquals(16, TiffReader.readInfo(ok.file).bitsPerSample)
        }
        assertEquals("keep", Files.readString(original))
        assertEquals("normal", Files.readString(jobs.first().source))
        Files.list(source).use { assertEquals(9L, it.count()) }
        Files.walk(work).use { assertFalse(it.anyMatch { path -> path.extension in setOf("ARW", "pp3") }) }
    }

    @Test fun theFinishedCountRisesWithinABatchAndEndsAtTheBatchSize() = runBlocking {
        val seen = CopyOnWriteArrayList<Int>()
        val results = withContext(FinalsProgress { seen += it }) { engine().renderFinals(jobs("slow", "slow", "slow")).toList() }
        assertEquals(3, results.count { it is FrameResult.Ok })
        // Batches are of two: the first photo shows as finished once the second has appeared, before the run ends.
        assertEquals(listOf(1, 2, 3), seen.distinct(), seen.toString())
        assertEquals(seen.sorted(), seen.toList())
    }

    @Test fun withoutTheProgressElementNothingChanges() = runBlocking {
        val results = engine().renderFinals(jobs("slow", "normal")).toList()
        assertEquals(listOf(10, 11), results.filterIsInstance<FrameResult.Ok>().map { it.index })
    }

    @Test fun everyFormatIsWrittenAndChecked() = runBlocking {
        assertEquals(PhotoFormat.entries.toSet(), engine().supportedFormats())
        for (format in PhotoFormat.entries) {
            // A truncated strip only exists in TIFFs; each strip needs 3 bytes per pixel at 8 bits, 6 at 16.
            val modes = if (format == PhotoFormat.JPEG) arrayOf("normal", "different") else arrayOf("normal", "different", "short")
            val results = engine().renderFinals(jobs(*modes), format).toList()
            val ok = results.filterIsInstance<FrameResult.Ok>()
            assertEquals(listOf(10), ok.map { it.index }, "$format: $results")
            assertEquals(modes.size - 1, results.count { it is FrameResult.Failed }, "$format: $results")
            val file = ok.single().file
            assertEquals(format.extension, file.extension)
            if (format.imageFormat == ImageFormat.TIFF) {
                assertEquals(format.bitsPerSample, TiffReader.readInfo(file).bitsPerSample)
            } else {
                assertEquals(ProbeResult.Ok(ImageInfo(ImageFormat.JPEG, 32, 24, 8, 3)), OutputProbe.probe(file))
            }
        }
    }

    @Test fun anOutputOfAnotherDepthOrFormatIsRejected() = runBlocking {
        for (format in PhotoFormat.entries) {
            for (mode in listOf("otherdepth", "otherformat")) {
                if (format == PhotoFormat.JPEG && mode == "otherdepth") continue
                val result = engine().renderFinals(jobs(mode), format).toList().single()
                assertIs<FrameResult.Failed>(result, "$format $mode")
            }
        }
        assertIs<FrameResult.Failed>(engine().renderFinals(jobs("otherdepth")).toList().single())
        assertIs<FrameResult.Failed>(engine().renderFinals(jobs("otherdepth"), PhotoFormat.TIFF8).toList().single())
    }

    @Test fun commandArgumentsPerFormat() {
        val scratch = Files.createDirectories(dir.resolve("args"))
        val command = RawTherapeeCommand(scratch) { listOf("rt") }
        val out = dir.resolve("o")
        fun flags(format: PhotoFormat?) = command.arguments(Path.of("rt"), out, format).drop(3).dropLast(4)
        assertEquals(listOf("-t", "-b16"), flags(PhotoFormat.TIFF16))
        assertEquals(listOf("-t", "-b8"), flags(PhotoFormat.TIFF8))
        assertEquals(listOf("-j95", "-js3"), flags(PhotoFormat.JPEG))
        assertEquals(listOf("-f", "-j90"), flags(null))
        for (format in PhotoFormat.entries) assertFalse("-f" in command.arguments(Path.of("rt"), out, format))
    }

    @Test fun previewLimitAndOpenProbe() = runBlocking {
        val jobs = jobs("normal", "oversized", "missing")
        val engine = engine()
        val results = engine.renderPreviews(jobs, 100).toList()
        val ok = assertIs<FrameResult.Ok>(results.first())
        assertEquals(ProbeResult.Ok(ImageInfo(ImageFormat.JPEG, 50, 100, 8, 3)), OutputProbe.probe(ok.file))
        assertTrue(results.drop(1).all { it is FrameResult.Failed })
        assertEquals(OpenResult.Ok, engine.canOpen(jobs.first().source))
        assertTrue(engine.canOpen(jobs.last().source) is OpenResult.Unsupported)
    }

    @Test fun theVersionIsCheckedOncePerProgramFile() = runBlocking {
        val counter = dir.resolve("version-checks")
        fun checks() = if (Files.exists(counter)) Files.readAllLines(counter).size else 0
        val program = Files.copy(java, dir.resolve("rt-program"))
        assumeTrue(program.toFile().setExecutable(true), "Cannot make the program executable")
        val engine = engine(program = program, counter = counter)
        assertIs<FrameResult.Ok>(engine.renderPreviews(jobs("normal"), 100).toList().single())
        val first = checks()
        assertTrue(first >= 1)
        assertIs<FrameResult.Ok>(engine.renderPreviews(jobs("normal"), 100).toList().single())
        val concurrent = (1..4).map { async(Dispatchers.Default) { engine.renderPreviews(jobs("normal"), 100).toList() } }.awaitAll()
        concurrent.forEach { assertIs<FrameResult.Ok>(it.single()) }
        assertEquals(first, checks())
        // detect() still looks every time.
        engine.detect()
        assertTrue(checks() > first)
        val afterDetect = checks()
        Files.setLastModifiedTime(program, FileTime.fromMillis(Files.getLastModifiedTime(program).toMillis() + 5000))
        assertIs<FrameResult.Ok>(engine.renderPreviews(jobs("normal"), 100).toList().single())
        assertEquals(afterDetect + first, checks())
        assertIs<FrameResult.Ok>(engine.renderPreviews(jobs("normal"), 100).toList().single())
        assertEquals(afterDetect + first, checks())
    }

    @Test fun refusesWorkUnderSourceBeforeCreatingAnything() = runBlocking {
        val jobs = jobs("normal")
        val unsafe = source.resolve("new")
        assertTrue(engine(root = unsafe).renderFinals(jobs).toList().single() is FrameResult.Failed)
        assertFalse(Files.exists(unsafe))
    }

    @Test fun refusesWorkThroughSourceAlias() = runBlocking {
        val jobs = jobs("normal")
        val alias = dir.resolve("alias")
        try {
            Files.createSymbolicLink(alias, source)
        } catch (e: java.io.IOException) {
            assumeTrue(false, "Cannot create symlinks on this host")
        }
        assertTrue(engine(root = alias.resolve("new")).renderFinals(jobs).toList().single() is FrameResult.Failed)
        assertFalse(Files.exists(source.resolve("new")))
    }

    @Test fun realRawTherapee() = runBlocking {
        val folder = System.getenv("KEYLAPSE_TEST_SEQUENCE")
        assumeTrue(!folder.isNullOrBlank(), "KEYLAPSE_TEST_SEQUENCE is not set")
        val engine = RawTherapeeEngine(work)
        val detection = engine.detect()
        assumeTrue(detection !is Detection.NotInstalled, "RawTherapee is not installed")
        assertIs<Detection.Installed>(detection)
        val raw = Files.list(Path.of(folder)).use { files ->
            files.filter { it.extension.lowercase() in setOf("arw", "nef", "cr2", "cr3", "raf", "dng", "rw2", "orf") }
                .findFirst().orElseThrow()
        }
        val jobs = listOf(FrameJob(raw, 0, emptyMap()))
        val preview = assertIs<FrameResult.Ok>(engine.renderPreviews(jobs, 640).toList().single())
        val final = assertIs<FrameResult.Ok>(engine.renderFinals(jobs).toList().single())
        val small = assertIs<ProbeResult.Ok>(OutputProbe.probe(preview.file)).info
        val large = TiffReader.readInfo(final.file)
        assertTrue(maxOf(small.width, small.height) <= 640)
        assertTrue(large.width > small.width && large.height > small.height)
        assertFalse(final.bitsVerified)
    }
}
