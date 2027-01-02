package io.github.brianm998.keylapse.cli

import io.github.brianm998.keylapse.core.deflicker.Area
import io.github.brianm998.keylapse.project.ProjectFile
import io.github.brianm998.keylapse.engine.Detection
import io.github.brianm998.keylapse.engine.FakeEngine
import io.github.brianm998.keylapse.engine.FinalsMaker
import io.github.brianm998.keylapse.engine.FrameJob
import io.github.brianm998.keylapse.engine.FrameResult
import io.github.brianm998.keylapse.engine.PhotoFormat
import io.github.brianm998.keylapse.engine.RawEngine
import io.github.brianm998.keylapse.engine.TiffWriter
import io.github.brianm998.keylapse.metadata.ExifRecord
import io.github.brianm998.keylapse.metadata.MetadataSource
import io.github.brianm998.keylapse.render.DiskSpace
import io.github.brianm998.keylapse.render.JournalChunk
import io.github.brianm998.keylapse.render.RenderEncoder
import io.github.brianm998.keylapse.render.RenderFingerprint
import io.github.brianm998.keylapse.render.RenderJournal
import io.github.brianm998.keylapse.video.*
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.name
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Wraps the fake engine; a four-job check batch (indices from 0) gets 2000x100 gradients so the 16-bit check has levels to count. */
private class CheckableEngine(
    private val dir: Path,
    private val fake: FakeEngine,
    private val renders: AtomicInteger,
    private val obeys: Boolean,
    private val blownOut: (Path) -> Boolean = { false },
    private val formats: Set<PhotoFormat> = PhotoFormat.entries.toSet(),
    private val maker: FinalsMaker? = null,
) : RawEngine by fake {
    override suspend fun separateFinalsMaker() = maker

    override fun supportedFormats(): Set<PhotoFormat> = formats

    override suspend fun renderFinals(jobs: List<FrameJob>, format: PhotoFormat): Flow<FrameResult> {
        renders.incrementAndGet()
        if (format !in formats) return flowOf(*jobs.map { FrameResult.Failed(it.index, "$format is not offered", false) as FrameResult }.toTypedArray())
        if (jobs.first().index != 0) return fake.renderFinals(jobs, format)
        Files.createDirectories(dir)
        return flowOf(
            *jobs.map { job ->
                val ev = (job.settings[FakeEngine.EXPOSURE_KEY] as io.github.brianm998.keylapse.core.SettingValue.Numeric).value
                val k = (job.settings[FakeEngine.TEMPERATURE_KEY] as io.github.brianm998.keylapse.core.SettingValue.Numeric).value
                val gain = if (obeys) Math.pow(2.0, ev) else 1.0
                val warm = if (obeys) Math.sqrt(k / 5500.0) else 1.0
                val g = doubleArrayOf(gain * warm, gain, gain / warm)
                val w = 2000
                val h = 100
                val s = IntArray(w * h * 3)
                for (y in 0 until h) for (x in 0 until w) for (c in 0..2) {
                    s[(y * w + x) * 3 + c] = if (blownOut(job.source)) 65535 else ((6000.0 + x * 8.0 + y) * g[c]).toInt().coerceIn(1, 65534)
                }
                val f = dir.resolve("check${job.index}.tif")
                val eight = format == PhotoFormat.TIFF8
                if (eight) TiffWriter.write8(f, w, h, 3, IntArray(s.size) { s[it] / 257 }, rowsPerStrip = 10)
                else TiffWriter.write16(f, w, h, 3, s, rowsPerStrip = 10)
                FrameResult.Ok(job.index, f, !eight) as FrameResult
            }.toTypedArray(),
        )
    }
}

class RenderCommandTest {
    private val root = Files.createTempDirectory("keylapse render cli ")
    private val source = Files.createDirectory(root.resolve("photos"))
    private val outFolder = Files.createDirectory(root.resolve("movies"))
    private val state = Files.createDirectory(root.resolve("state"))
    private val renders = AtomicInteger()
    private val faults = mutableMapOf<Int, FakeEngine.Fault>()
    private var obeys = true
    private var blownOut: (Path) -> Boolean = { false }
    private var joined: ExpectedVideo? = null
    private var engineFormats: Set<PhotoFormat> = PhotoFormat.entries.toSet()
    private var encoderFails = false
    private var maker: FinalsMaker? = null
    private var hevcReady = false
    private var onEncode: () -> Unit = {}
    private val log = StringBuilder()

    init {
        for (i in 1..6) Files.write(source.resolve("IMG_%03d.ARW".format(i)), ByteArray(64) { (it * i).toByte() })
        Files.write(source.resolve("notes.txt"), "hello".toByteArray())
    }

    @AfterTest fun cleanup() { root.toFile().deleteRecursively() }

    private val encoder = object : RenderEncoder {
        private fun done(target: Path, frames: Int, expected: ExpectedVideo): VideoOutcome {
            onEncode()
            if (encoderFails) return VideoOutcome.Failed("injected encoder failure")
            return VideoOutcome.Done(
                Files.writeString(target, "video"),
                StreamInfo("prores", expected.profile.pixelFormat, expected.width, expected.height, expected.rate, frames, "bt709", "bt709", "bt709", "tv"),
            )
        }

        override suspend fun encode(images: ImageSequence, expected: ExpectedVideo, target: Path, sourceFormats: Set<String>) = done(target, images.count, expected)
        override suspend fun join(segments: List<Segment>, expected: ExpectedVideo, target: Path) =
            done(target, segments.sumOf { it.frames }, expected).also { joined = expected }
        override suspend fun hevcUnavailableReason(): String? = if (hevcReady) null else super.hevcUnavailableReason()
        override suspend fun transcode(master: Path, expected: ExpectedVideo, target: Path) =
            VideoOutcome.Done(
                Files.writeString(target, "hevc"),
                StreamInfo("hevc", expected.profile.pixelFormat, expected.width, expected.height, expected.rate, expected.frames, "bt709", "bt709", "bt709", "tv", "hvc1"),
            )
    }

    private var facts: io.github.brianm998.keylapse.verify.EngineFacts? = null
    private var environment = emptyMap<String, String>()
    private val chosen = mutableListOf<io.github.brianm998.keylapse.verify.EngineOption>()
    private val runs = mutableListOf<String>()

    private fun wiring() = Wiring(
        engines = facts?.let { f ->
            EngineSet(
                facts = { f },
                asOneRun = { work -> runs += "start"; work().also { runs += "end" } },
                engineFor = { option, dir ->
                    chosen += option
                    val fake = FakeEngine(dir)
                    CheckableEngine(dir, fake, renders, obeys, formats = engineFormats).also { check(!option.isEightBitFinal) }
                },
            )
        },
        engineFor = { dir ->
            val fake = FakeEngine(dir)
            faults.forEach { (i, f) -> fake.inject(i, f) }
            CheckableEngine(dir, fake, renders, obeys, blownOut, engineFormats, maker)
        },
        encoder = encoder,
        metadata = {
            MetadataSource { files ->
                files.filter { it.name.endsWith(".ARW") }.map {
                    if (Files.size(it) < 16) return@map ExifRecord(it.name, error = "File format error")
                    ExifRecord(it.name, dateTime = "2024:05:01 20:00:" + it.name.substring(4, 6), make = "Sony", model = "FX3", width = 32, height = 24)
                }
            }
        },
        verificationFolder = state.resolve("verification"),
        defaultWorkBase = state.resolve("cache"),
        disk = DiskSpace { Long.MAX_VALUE },
        environment = environment,
    )

    private fun cli(vararg args: String): Pair<Int, String> {
        val text = StringBuilder()
        val code = runCli(
            listOf("render") + args, out = { text.appendLine(it) }, err = { text.appendLine(it) },
            command = buildCli(render = RenderCommand(::wiring, { text.appendLine(it) }, { text.appendLine(it) })),
        )
        return code to text.toString()
    }

    private fun movie() = outFolder.resolve("out.mov")

    private val base get() = arrayOf(source.toString(), "--out", movie().toString(), "--keyframe", "1:exposure=0,temperature=5200", "--keyframe", "6:exposure=1,temperature=4200")

    /** Names, sizes, modification times and checksums of everything under the folder. */
    private fun snapshot(): Map<String, List<Any>> = Files.walk(source).use { s ->
        s.toList().associate { p ->
            val relative = source.relativize(p).toString()
            relative to if (Files.isRegularFile(p)) {
                listOf(Files.size(p), Files.getLastModifiedTime(p).toMillis(), MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(p)).toList())
            } else {
                listOf("folder", Files.getLastModifiedTime(p).toMillis())
            }
        }
    }

    private fun leftovers() = Files.list(outFolder).use { s -> s.map { it.name }.toList() }

    @Test fun deflickerMeasuresBeforeFinalsAndProtectsTheSource() {
        val before = snapshot()
        val (code, text) = cli(
            source.toString(), "--out", movie().toString(), "--deflicker", "--deflicker-window", "9",
            "--deflicker-area", "0,0,64,64", "--deflicker-tolerance", "0.02",
        )
        assertEquals(0, code, text)
        val file = text.lineSequence().single { it.startsWith("Saved deflicker project to ") }.substringAfter("project to ")
        val saved = ProjectFile.load(Path.of(file))
        assertEquals(Area(0, 0, 64, 64), saved.analysis?.area)
        assertEquals(6, saved.analysis?.target?.size)
        assertTrue(saved.keyframes.byControl.isEmpty())
        assertTrue("window 9" in text && "tolerance 0.02" in text, text)
        assertTrue("Final render budget: 36864 bytes, 25 frames per chunk" in text, text)
        assertTrue(text.indexOf("Deflicker after") in 0 until text.indexOf("Frames 6 of 6"), text)
        assertEquals(before, snapshot())
    }

    @Test fun deflickerWindowDefaultsToAutoAndAcceptsAutoExplicitly() {
        for ((n, args) in listOf(arrayOf("--deflicker"), arrayOf("--deflicker", "--deflicker-window", "auto")).withIndex()) {
            val (code, text) = cli(source.toString(), "--out", outFolder.resolve("auto$n.mov").toString(), *args)
            assertEquals(0, code, text)
            assertTrue("smoothing auto" in text, text)
        }
    }

    @Test fun invalidDeflickerArgumentsStopBeforeRendering() {
        for ((option, value) in listOf("--deflicker-window" to "0", "--deflicker-area" to "0,1,-2,3", "--deflicker-tolerance" to "NaN")) {
            val (code, text) = cli(*base, "--deflicker", option, value)
            assertEquals(2, code, text)
            assertTrue(option in text, text)
        }
        assertEquals(0, renders.get())
    }

    @Test fun rendersAndLeavesTheSourceAlone() {
        val before = snapshot()
        val (code, text) = cli(*base)
        assertEquals(0, code, text)
        assertTrue(Files.isRegularFile(movie()))
        assertEquals(listOf("out.mov"), leftovers())
        assertEquals(before, snapshot())
        assertTrue("first time" in text)
        assertTrue("Frames 6 of 6 (100%)" in text, text)
        // The result is stored: the second render does not check again.
        Files.delete(movie())
        val (code2, text2) = cli(*base)
        assertEquals(0, code2, text2)
        assertFalse("first time" in text2)
        assertEquals(before, snapshot())
    }

    @Test fun aSeparateFinalsProgramIsCheckedAndNamedOnItsOwn() {
        assertEquals(0, cli(*base).first)
        Files.delete(movie())
        // The engine has passed, but that says nothing about another program making the finals.
        maker = FinalsMaker("other-finals", Detection.Installed("16.1", Path.of("other")))
        val (code, text) = cli(*base)
        assertEquals(0, code, text)
        assertTrue("Checking other-finals 16.1 for the first time" in text, text)
        assertTrue("Engine: other-finals 16.1; final bit depth: 16-bit" in text, text)
        Files.delete(movie())
        // Going back needs no new check.
        maker = null
        val (code2, text2) = cli(*base)
        assertEquals(0, code2, text2)
        assertFalse("first time" in text2, text2)
        maker = FinalsMaker("other-finals", Detection.NotInstalled)
        Files.delete(movie())
        val (code3, text3) = cli(*base)
        assertEquals(EXIT_FAILED, code3, text3)
        assertTrue("other-finals" in text3 && "not installed" in text3, text3)
    }

    @Test fun aBlownOutFirstFrameDoesNotStopTheEngineCheck() {
        // Frames 1 and 2 of the real FX3 sequence are clipped white: the check on them is inconclusive.
        blownOut = { it.name == "IMG_001.ARW" }
        val (code, text) = cli(*base)
        assertEquals(0, code, text)
        assertTrue(Files.isRegularFile(movie()))
        assertFalse("did not pass" in text, text)
    }

    @Test fun anEngineCheckThatStaysInconclusiveOnEverySampleStillStops() {
        blownOut = { true }
        val (code, text) = cli(*base)
        assertEquals(EXIT_FAILED, code, text)
        assertTrue("did not pass" in text, text)
        assertFalse(Files.exists(movie()))
    }

    @Test fun rejectsUnavailableFormatsAndInvalidWidthsBeforeRendering() {
        assertEquals(EXIT_USAGE, cli(*base, "--format", "unknown").first)
        assertEquals(EXIT_USAGE, cli(*base, "--width", "1919").first)
        val (code, text) = cli(*base, "--format", "hevc")
        assertEquals(EXIT_FAILED, code)
        assertTrue("libx265" in text, text)
        assertEquals(0, renders.get())
    }

    @Test fun selects4444AndScalesTheActualFrames() {
        val (code, text) = cli(*base, "--format", "prores-4444", "--width", "1920")
        assertEquals(EXIT_OK, code, text)
        assertEquals(ExpectedVideo(VideoProfile.PRORES_4444, 1920, 1440, FrameRate(24), 6), joined)
    }

    @Test fun sayOnceWhenJoiningStartsAndOnceWhenCompressionStartsAndNothingPerFrame() {
        val (code, text) = cli(*base)
        assertEquals(0, code, text)
        assertEquals(1, Regex("Joining the segments").findAll(text).count(), text)
        assertFalse("Compressing" in text, text)
        assertTrue(text.indexOf("Frames 6 of 6") < text.indexOf("Joining the segments"), text)
        Files.delete(movie())
        hevcReady = true
        val (code2, text2) = cli(*base, "--format", "hevc")
        assertEquals(0, code2, text2)
        assertEquals(1, Regex("Joining the segments").findAll(text2).count(), text2)
        assertEquals(1, Regex("Compressing the video to HEVC").findAll(text2).count(), text2)
        assertTrue(text2.indexOf("Joining the segments") < text2.indexOf("Compressing the video"), text2)
        // Per-frame lines are not added: one progress line for the single chunk of six frames.
        assertEquals(1, Regex("Frames \\d+ of 6").findAll(text2).count(), text2)
    }

    @Test fun rendersARange() {
        val (code, text) = cli(*base, "--frames", "2-4", "--fps", "25")
        assertEquals(0, code, text)
        assertTrue("frames 2-4 (3)" in text)
    }

    @Test fun missingFramesGiveTheirOwnExitCode() {
        faults[3] = FakeEngine.Fault.FAIL_ALWAYS
        val before = snapshot()
        val (code, text) = cli(*base)
        assertEquals(EXIT_INCOMPLETE, code, text)
        assertTrue("frame 3 IMG_003.ARW" in text, text)
        assertFalse(Files.exists(movie()))
        assertEquals(before, snapshot())
    }

    @Test fun anEncoderFailureStopsAndLeavesTheSourceAlone() {
        encoderFails = true
        val before = snapshot()
        val (code, text) = cli(*base)
        assertEquals(EXIT_FAILED, code, text)
        assertTrue("injected encoder failure" in text)
        assertFalse(Files.exists(movie()))
        assertEquals(before, snapshot())
    }

    @Test fun cancellingCleansUpAndLeavesTheSourceAlone() = runBlocking {
        val before = snapshot()
        val request = RenderRequest.parse(source.toString(), movie().toString(), null, "24", listOf("1:exposure=0"), null)
        val text = StringBuilder()
        val runner = RenderRunner(::wiring, { text.appendLine(it) }, { text.appendLine(it) })
        lateinit var job: Deferred<Int>
        onEncode = { job.cancel() }
        var runnerCode = -1
        job = async { runner.run(request).also { runnerCode = it } }
        assertEquals(EXIT_CANCELLED, job.awaitRenderExit(), text.toString())
        assertEquals(EXIT_CANCELLED, runnerCode, text.toString())
        assertTrue("Cancelled" in text)
        assertFalse(Files.exists(movie()))
        assertEquals(emptyList(), leftovers())
        assertEquals(before, snapshot())
    }

    @Test fun finishedChunksAreKeptPerEngineAndOldWorkContinuesWithItsOwnEngine() {
        val segments = Files.createDirectories(outFolder.resolve("segments"))
        val src = source.toRealPath()
        val a = RenderJournal.runDirectory(segments, src, "rawtherapee")
        val b = RenderJournal.runDirectory(segments, src, "adobe")
        assertTrue(a != b, "each engine has its own directory")

        // Work the old scheme left, with finished chunks of rawtherapee.
        val legacy = Files.createDirectories(RenderJournal.legacyRunDirectory(segments, src))
        val fingerprint = RenderFingerprint("rawtherapee", "1", "s", "f", "e")
        RenderJournal(fingerprint, 2, 25, null, listOf(JournalChunk(0, 25, 10, "x", null, emptyList()))).write(legacy)
        assertEquals(legacy, RenderJournal.runDirectory(segments, src, "rawtherapee"))
        assertEquals(b, RenderJournal.runDirectory(segments, src, "adobe"), "the other engine never touches it")
        assertTrue(Files.exists(legacy.resolve(RenderJournal.FILE)))
    }

    @Test fun refusesOutputAndWorkFolderInsideTheSource() {
        val before = snapshot()
        val (code, text) = cli(source.toString(), "--out", source.resolve("out.mov").toString())
        assertEquals(EXIT_USAGE, code)
        assertTrue("inside the source folder" in text, text)
        val link = Files.createSymbolicLink(root.resolve("link"), source)
        val (code2, text2) = cli(source.toString(), "--out", link.resolve("out.mov").toString())
        assertEquals(EXIT_USAGE, code2)
        assertTrue("inside the source folder" in text2, text2)
        val (code3, text3) = cli(*base, "--work-dir", source.resolve("work").toString())
        assertEquals(EXIT_USAGE, code3)
        assertTrue("inside the source folder" in text3, text3)
        assertEquals(before, snapshot())
        assertEquals(0, renders.get())
    }

    @Test fun badInputIsRefusedBeforeAnyRendering() {
        val cases = mapOf(
            listOf("--frames", "0-3") to "start at 1",
            listOf("--frames", "5-2") to "before the start",
            listOf("--frames", "1-99") to "outside the sequence of 6",
            listOf("--keyframe", "2:sharpness=1") to "unknown control",
            listOf("--keyframe", "2:contrast=1") to "has no 'contrast' control",
            listOf("--keyframe", "2:rt-contrast=1") to "has no 'rt-contrast' control",
            listOf("--keyframe", "2:exposure=9") to "outside the range",
            listOf("--keyframe", "2:temperature=500") to "outside the range",
            listOf("--keyframe", "9:exposure=1") to "outside the sequence",
            listOf("--keyframe", "1:exposure=1") to "more than one --keyframe",
            listOf("--fps", "0") to "not a frame rate",
        )
        for ((extra, message) in cases) {
            val (code, text) = cli(*base, *extra.toTypedArray())
            assertEquals(EXIT_USAGE, code, text)
            assertTrue(message in text, "$extra: $text")
        }
        assertEquals(0, renders.get())
        assertEquals(emptyList(), leftovers())
        val (code, text) = cli(*base.copyOfRange(0, 3), "--out", "no-such-folder/x.mov")
        assertEquals(EXIT_USAGE, code, text)
    }

    @Test fun anEngineThatIgnoresSettingsIsStoppedWithAnExplanation() {
        obeys = false
        val before = snapshot()
        val (code, text) = cli(*base)
        assertEquals(EXIT_FAILED, code, text)
        assertTrue("did not pass its checks" in text, text)
        assertFalse(Files.exists(movie()))
        assertEquals(emptyList(), leftovers())
        assertEquals(before, snapshot())
    }

    @Test fun reportsUnreadableFilesAndFlaggedMetadata() {
        Files.write(source.resolve("IMG_007.ARW"), ByteArray(8))
        val before = snapshot()
        val (code, text) = cli(*base)
        assertEquals(EXIT_INCOMPLETE, code, text)
        assertTrue("could not be read" in text)
        assertTrue("IMG_007.ARW" in text)
        assertTrue(Files.isRegularFile(movie()))
        assertEquals(before, snapshot())
    }

    private fun machine(rt: Boolean = false, dng: Boolean = false) = io.github.brianm998.keylapse.verify.EngineFacts(
        io.github.brianm998.keylapse.engine.HostSystem.MACOS, rawTherapeeInstalled = rt, dngConverterInstalled = dng,
        photoshopInstalled = false, photoshopWorking = false,
    )

    @Test fun printsTheEngineVersionAndFinalDepthBeforeRendering() {
        facts = machine(rt = true, dng = true)
        val (code, text) = cli(*base)
        assertEquals(0, code, text)
        val line = text.indexOf("Engine: fake 1.0; final bit depth: 16-bit")
        assertTrue(line >= 0, text)
        assertTrue(line < text.indexOf("Frames 6 of 6"), text)
        assertTrue(Files.isRegularFile(movie()))
    }

    private fun savedDepth(text: String): Int =
        ProjectFile.load(Path.of(text.lineSequence().single { it.startsWith("Saved deflicker project to ") }.substringAfter("project to "))).export.bitDepth

    @Test fun photoFormatDefaultsToSixteenBitTiffAndEachValueIsReported() {
        val (code, text) = cli(*base, "--deflicker", "--deflicker-area", "0,0,64,64")
        assertEquals(0, code, text)
        assertTrue("Photo format: tiff16 (TIFF, 16-bit)" in text, text)
        assertFalse("banding" in text, text)
        assertTrue("final bit depth: 16-bit" in text, text)
        assertEquals(16, savedDepth(text))
        for ((value, depth) in listOf("tiff16" to 16, "tiff8" to 8, "jpeg" to 8)) {
            Files.deleteIfExists(movie())
            val (c, t) = cli(*base, "--photo-format", value, "--deflicker", "--deflicker-area", "0,0,64,64")
            assertEquals(0, c, t)
            assertTrue("Photo format: $value" in t, t)
            assertEquals(depth, savedDepth(t), t)
            if (depth == 8) {
                assertTrue("banding in skies" in t, t)
                assertFalse("16-bit (checked" in t, t)
                assertTrue("final bit depth: 8-bit" in t, t)
            }
            assertTrue(Files.isRegularFile(movie()))
        }
    }

    @Test fun photoFormatDefaultsToEightBitWhenTheEngineCannotMakeSixteen() {
        engineFormats = setOf(PhotoFormat.TIFF8, PhotoFormat.JPEG)
        val (code, text) = cli(*base)
        assertEquals(0, code, text)
        assertTrue("Photo format: tiff8 (TIFF, 8-bit)" in text, text)
        assertTrue("banding in skies" in text, text)
        assertFalse("16-bit (checked" in text, text)
    }

    @Test fun aBadPhotoFormatIsAnInputError() {
        val (code, text) = cli(*base, "--photo-format", "png")
        assertEquals(EXIT_USAGE, code, text)
        assertTrue("--photo-format" in text && "tiff16, tiff8, jpeg" in text, text)
        assertEquals(0, renders.get())
    }

    @Test fun aPhotoFormatTheEngineCannotMakeNamesWhatItCan() {
        engineFormats = setOf(PhotoFormat.TIFF8, PhotoFormat.JPEG)
        val (code, text) = cli(*base, "--photo-format", "tiff16")
        assertEquals(EXIT_USAGE, code, text)
        assertTrue("cannot produce --photo-format tiff16" in text && "tiff8, jpeg" in text, text)
        assertEquals(0, renders.get())
        assertFalse(Files.exists(movie()))
    }

    @Test fun theHelpSaysWhichFormatOptionIsWhich() {
        val (_, text) = cli("--help")
        assertTrue("--photo-format" in text, text)
        assertTrue("VIDEO codec" in text && "developed PHOTOS" in text, text)
    }

    @Test fun engineOptionRefusesAnEngineThatIsNotOffered() {
        facts = machine(dng = true)
        val (code, text) = cli(*base, "--engine", "rawtherapee")
        assertEquals(EXIT_USAGE, code, text)
        assertTrue("RawTherapee is not installed" in text, text)
        assertFalse(Files.exists(movie()))
        assertEquals(EXIT_USAGE, cli(*base, "--engine", "darktable").first)
    }

    private fun verify(vararg args: String): Pair<Int, String> {
        val text = StringBuilder()
        val code = runCli(
            listOf("verify") + args, out = { text.appendLine(it) }, err = { text.appendLine(it) },
            command = buildCli(verify = VerifyCommand(::wiring, { text.appendLine(it) }, { text.appendLine(it) })),
        )
        return code to text.toString()
    }

    @Test fun finalsOptionChoosesLightroomForTheCheckAndTheRenderInOneRun() {
        facts = machine(rt = true, dng = true).copy(lightroomInstalled = true)
        val (code, text) = cli(*base, "--finals", "lightroom")
        assertEquals(0, code, text)
        assertTrue("Checking" in text, text)
        assertEquals(setOf(io.github.brianm998.keylapse.verify.FinalsProgram.LIGHTROOM), chosen.map { it.finalsProgram }.toSet())
        assertEquals(listOf("start", "end"), runs)
        val (verified, t) = verify(source.toString(), "--finals", "lightroom")
        assertEquals(0, verified, t)
        chosen.clear()
        Files.delete(movie())
        assertEquals(0, cli(*base).first)
        assertTrue(chosen.none { it.finalsProgram != null }, "without --finals the default has not changed")
    }

    @Test fun lightroomNeverStartsInAnAutomatedRun() {
        facts = machine(rt = true, dng = true).copy(lightroomInstalled = true)
        for (name in listOf("CI", "MASON_TASK")) {
            environment = mapOf(name to "1")
            for ((code, text) in listOf(cli(*base, "--finals", "lightroom"), verify(source.toString(), "--finals", "lightroom"))) {
                assertEquals(EXIT_USAGE, code, text)
                assertTrue("automated run" in text, text)
            }
        }
        assertTrue(chosen.isEmpty(), "no engine was even built")
    }

    @Test fun finalsOptionIsRefusedWhereItCannotWork() {
        facts = machine(rt = true, dng = true).copy(lightroomInstalled = true)
        fun refused(part: String, vararg extra: String) = cli(*base, *extra).let { (code, text) ->
            assertEquals(EXIT_USAGE, code, text)
            assertTrue(part in text, text)
        }
        refused("RawTherapee makes its own", "--engine", "rawtherapee", "--finals", "lightroom")
        refused("use photoshop or lightroom", "--finals", "darktable")
        refused("Photoshop is not installed", "--finals", "photoshop")
        facts = null
        refused("--finals is not available", "--finals", "lightroom")
        assertEquals(0, renders.get())
    }

    @Test fun engineOptionNeedsAnEngineSet() {
        val (code, text) = cli(*base, "--engine", "adobe")
        assertEquals(EXIT_USAGE, code, text)
        assertEquals(0, renders.get())
    }

    @Test fun noEngineAtAllIsAClearFailure() {
        facts = machine()
        val (code, text) = cli(*base)
        assertEquals(EXIT_FAILED, code, text)
        assertTrue("No engine is available" in text, text)
    }

    // ---- --save and --photos-dir ----

    private fun photosDir() = outFolder.resolve("shots")

    private val common get() = arrayOf("--keyframe", "1:exposure=0,temperature=5200", "--keyframe", "6:exposure=1,temperature=4200")

    private fun photoNames(folder: Path) = Files.list(folder).use { s -> s.map { it.name }.sorted().toList() }

    @Test fun eachSaveChoiceWorksInEveryPhotoFormat() {
        val before = snapshot()
        for (format in PhotoFormat.entries) for (save in listOf("video", "photos", "both")) {
            val folder = outFolder.resolve("shots-${format.cliName}-$save")
            val movie = outFolder.resolve("out-${format.cliName}-$save.mov")
            val args = mutableListOf(source.toString(), "--photo-format", format.cliName, "--save", save, *common)
            if (save != "photos") args += listOf("--out", movie.toString())
            if (save != "video") args += listOf("--photos-dir", folder.toString())
            val (code, text) = cli(*args.toTypedArray())
            assertEquals(0, code, "$format $save: $text")
            assertEquals(save != "photos", Files.isRegularFile(movie), "$format $save")
            assertEquals(save != "video", Files.isDirectory(folder), "$format $save")
            if (save != "video") {
                assertEquals((1..6).map { "shots-${format.cliName}-${save}_0000$it.${format.extension}" }, photoNames(folder), "$format $save")
                assertTrue("Wrote 6 photos to" in text, text)
            }
        }
        assertEquals(before, snapshot())
    }

    @Test fun photosAloneNeedNeitherOutNorFfmpeg() {
        val missing = Wiring(
            engineFor = wiring().engineFor, encoder = MissingEncoder("ffmpeg and ffprobe were not found; save only the photos with --save photos"), metadata = wiring().metadata,
            verificationFolder = state.resolve("verification"), defaultWorkBase = state.resolve("cache"), disk = DiskSpace { Long.MAX_VALUE },
        )
        fun run(vararg args: String): Pair<Int, String> {
            val text = StringBuilder()
            val code = runCli(
                listOf("render") + args, out = { text.appendLine(it) }, err = { text.appendLine(it) },
                command = buildCli(render = RenderCommand({ missing }, { text.appendLine(it) }, { text.appendLine(it) })),
            )
            return code to text.toString()
        }
        val (code, text) = run(source.toString(), "--save", "photos", "--photos-dir", photosDir().toString(), *common)
        assertEquals(0, code, text)
        assertEquals(6, photoNames(photosDir()).size)
        val (videoCode, videoText) = run(source.toString(), "--out", movie().toString(), *common)
        assertEquals(1, videoCode, videoText)
        assertTrue("ffmpeg" in videoText && "--save photos" in videoText, videoText)
        assertFalse(Files.exists(movie()))
    }

    @Test fun theFlagsMustFitTheChoice() {
        val folder = source.toString()
        for ((args, mention) in listOf(
            listOf("--save", "photos") to "--photos-dir",
            listOf("--save", "both", "--out", movie().toString()) to "--photos-dir",
            listOf("--save", "both", "--photos-dir", photosDir().toString()) to "--out",
            listOf("--save", "video") to "--out",
            listOf("--out", movie().toString(), "--photos-dir", photosDir().toString()) to "--photos-dir",
            listOf("--save", "photos", "--photos-dir", photosDir().toString(), "--out", movie().toString()) to "--out",
            listOf("--save", "photos", "--photos-dir", photosDir().toString(), "--width", "1920") to "--width",
            listOf("--save", "everything", "--out", movie().toString()) to "--save",
        )) {
            val (code, text) = cli(folder, *args.toTypedArray())
            assertEquals(2, code, "$args: $text")
            assertTrue(mention in text, "$args: $text")
        }
        assertEquals(0, renders.get())
        assertEquals(emptyList(), leftovers())
    }

    @Test fun anExistingOrInsideOrLinkedPhotoFolderIsRefusedAndNothingIsTouched() {
        val before = snapshot()
        Files.createDirectory(photosDir())
        Files.writeString(photosDir().resolve("mine.txt"), "mine")
        val (existing, existingText) = cli(source.toString(), "--save", "photos", "--photos-dir", photosDir().toString(), *common)
        assertEquals(2, existing, existingText)
        assertTrue("already exists" in existingText, existingText)
        assertEquals(listOf("mine.txt"), photoNames(photosDir()))
        val (inside, insideText) = cli(source.toString(), "--save", "both", "--out", movie().toString(), "--photos-dir", source.resolve("shots").toString(), *common)
        assertEquals(2, inside, insideText)
        assertTrue("inside the source folder" in insideText, insideText)
        val link = root.resolve("link")
        val linked = try { Files.createSymbolicLink(link, source); true } catch (_: Exception) { false }
        if (linked) {
            val (code, text) = cli(source.toString(), "--save", "photos", "--photos-dir", link.resolve("shots").toString(), *common)
            assertEquals(2, code, text)
            assertTrue("inside the source folder" in text, text)
        }
        assertEquals(0, renders.get())
        assertFalse(Files.exists(movie()))
        assertEquals(before, snapshot())
    }

    @Test fun aFailedFrameMakesAnIncompletePhotoSetThatKeepsItsTemporaryName() {
        faults[3] = FakeEngine.Fault.FAIL_ALWAYS
        val before = snapshot()
        val (code, text) = cli(source.toString(), "--save", "photos", "--photos-dir", photosDir().toString(), *common)
        assertEquals(3, code, text)
        assertTrue("photo set is incomplete" in text && "shots.unfinished" in text, text)
        assertFalse(Files.exists(photosDir()))
        assertEquals((1..6).filter { it != 3 }.map { "shots_0000$it.tif" }, photoNames(outFolder.resolve("shots.unfinished")))
        assertEquals(before, snapshot())
    }

    @Test fun theHelpDescribesTheSaveChoice() {
        val (_, text) = cli("--help")
        assertTrue("--save" in text && "--photos-dir" in text, text)
    }
}
