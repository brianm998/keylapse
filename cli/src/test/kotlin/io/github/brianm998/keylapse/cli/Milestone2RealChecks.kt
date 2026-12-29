package io.github.brianm998.keylapse.cli

import io.github.brianm998.keylapse.engine.AdobeProgram
import io.github.brianm998.keylapse.engine.FrameJob
import io.github.brianm998.keylapse.engine.FrameResult
import io.github.brianm998.keylapse.engine.adobe.AdobeApps
import io.github.brianm998.keylapse.engine.adobe.AdobeEngine
import io.github.brianm998.keylapse.engine.adobe.AdobeInstall
import io.github.brianm998.keylapse.engine.adobe.AdobeLookupResult
import io.github.brianm998.keylapse.engine.adobe.DngConverter
import io.github.brianm998.keylapse.engine.adobe.PhotoshopFinals
import io.github.brianm998.keylapse.platform.OperatingSystem
import io.github.brianm998.keylapse.platform.Platform
import io.github.brianm998.keylapse.platform.Tool
import io.github.brianm998.keylapse.platform.ToolDiscovery
import io.github.brianm998.keylapse.platform.ToolResult
import io.github.brianm998.keylapse.verify.BitDepthVerdict
import io.github.brianm998.keylapse.verify.PreviewVerdict
import io.github.brianm998.keylapse.verify.SettingsVerdict
import io.github.brianm998.keylapse.verify.VerificationStore
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.MethodOrderer
import org.junit.jupiter.api.Order
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.TestMethodOrder
import java.awt.image.BufferedImage
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.time.LocalDate
import java.util.concurrent.TimeUnit
import javax.imageio.ImageIO
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.io.path.extension
import kotlin.io.path.fileSize
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** A check that cannot run here; recorded as "not run" with this text, never as a pass. */
class NotRun(message: String) : Exception(message)

/**
 * The real Milestone 2 checks (task 4378). They need the coordinator Mac's programs and a folder of raws, and some of
 * them bring Photoshop onto the screen, so they are outside `check`: run `scripts/real-checks.sh`.
 * Every outcome goes to [Milestone2Report]; the methods never throw for a failed check, so one failure does not hide the rest.
 */
@Tag("milestone2-real")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
@OptIn(ExperimentalPathApi::class)
class Milestone2RealChecks {
    private val sequence: Path? = System.getenv("KEYLAPSE_TEST_SEQUENCE")?.takeIf { it.isNotBlank() }?.let { Path.of(it).toAbsolutePath().normalize() }
    private val refusedMode = System.getenv("KEYLAPSE_M2_REFUSED") == "1"
    private val photoshopAllowed = System.getenv("KEYLAPSE_M2_PHOTOSHOP") == "1"
    private val platform = Platform.current()
    private val tools = ToolDiscovery(platform.os, platform.tools).findAll(pathVariable = System.getenv("PATH"))
    private val apps = AdobeApps.findAll(platform.apps)
    private lateinit var scratch: Path
    private lateinit var report: Milestone2Report
    private var before: Map<String, String>? = null
    private val today = LocalDate.now().toString()

    private fun tool(t: Tool) = tools.firstOrNull { it.tool == t } as? ToolResult.Found
    private fun install(p: AdobeProgram) = (apps.firstOrNull { it.program == p } as? AdobeLookupResult.Found)?.selected
    private fun need(ok: Boolean, why: String) { if (!ok) throw NotRun(why) }
    private fun ensure(ok: Boolean, why: () -> String) { if (!ok) throw AssertionError(why()) }

    @BeforeAll fun start() {
        scratch = Files.createTempDirectory("keylapse-m2-")
        val state = Path.of(System.getProperty("keylapse.real.state") ?: scratch.resolve("state.tsv").toString())
        val hidden = buildMap {
            put(System.getProperty("user.home"), "<home>")
            sequence?.let { put(it.toString(), "<sequence>") }
            put(scratch.toString(), "<scratch>")
            put(scratch.toRealPath().toString(), "<scratch>")
        }
        report = Milestone2Report(state, hidden)
        before = sequence?.takeIf { Files.isDirectory(it) }?.let(::snapshot)
    }

    @AfterAll fun finish() {
        record("source-unchanged") {
            val b = before ?: throw NotRun("KEYLAPSE_TEST_SEQUENCE is not set to a folder")
            val a = snapshot(sequence!!)
            need(a.values.any { !it.endsWith("/dir") }, "the sequence folder holds no files, so there is nothing to compare")
            val changed = (b.keys + a.keys).filter { b[it] != a[it] }
            ensure(changed.isEmpty()) { "Source folder differs in ${changed.size} entries, first: ${changed.first()}" }
            "${a.size} entries identical before and after the run"
        }
        val machine = machine()
        val markdown = report.markdown(machine)
        val target = Path.of(System.getProperty("keylapse.real.report") ?: scratch.resolve("milestone-2.md").toString())
        Files.createDirectories(target.toAbsolutePath().parent)
        Files.writeString(target, markdown)
        println(markdown)
        runCatching { scratch.deleteRecursively() }
    }

    /** Runs [body], and records passed (its text is the detail), not run, or failed. */
    private fun record(id: String, versions: String = "", body: suspend () -> String) {
        val (status, detail) = try {
            CheckStatus.PASSED to runBlocking { body() }
        } catch (e: NotRun) {
            CheckStatus.NOT_RUN to ("Not run: " + e.message)
        } catch (e: Throwable) {
            CheckStatus.FAILED to (e.message ?: e.javaClass.simpleName)
        }
        put(id, status, detail, versions)
        println("[$id] ${status.word}: ${report.clean(detail)}")
    }

    // ---- DNG Converter ----

    private val rawExtensions = setOf("arw", "cr2", "cr3", "nef", "raf", "orf", "rw2", "dng")

    private fun raws(): List<Path> {
        val folder = sequence ?: throw NotRun("KEYLAPSE_TEST_SEQUENCE is not set")
        need(Files.isDirectory(folder), "KEYLAPSE_TEST_SEQUENCE is not a folder")
        val list = Files.list(folder).use { s -> s.filter { Files.isRegularFile(it) && it.extension.lowercase() in rawExtensions }.sorted().toList() }
        need(list.isNotEmpty(), "no raw files in the sequence folder")
        return list
    }

    private fun dng(): AdobeInstall {
        val i = install(AdobeProgram.DNG_CONVERTER) ?: throw NotRun("Adobe DNG Converter is not installed")
        need(Files.isRegularFile(i.app.resolve("Contents/MacOS/Adobe DNG Converter")), "DNG Converter has no program inside its app")
        return i
    }

    private fun exiftool() = (tool(Tool.EXIFTOOL) ?: throw NotRun("ExifTool was not found")).path.toString()

    private fun dngVersions() = "DNG Converter ${install(AdobeProgram.DNG_CONVERTER)?.version}, ExifTool ${tool(Tool.EXIFTOOL)?.version}"

    @Test @Order(1) fun previews500() = record("previews-500", dngVersions()) {
        val sources = raws()
        val engine = AdobeEngine(dng(), scratch.resolve("previews"), listOf(exiftool()))
        val chunk = 25
        val times = ArrayList<Double>()
        var good = 0
        val total = TimeSource.Monotonic.markNow()
        for (start in 0 until 500 step chunk) {
            val jobs = (start until start + chunk).map { FrameJob(sources[it % sources.size], it, emptyMap()) }
            val mark = TimeSource.Monotonic.markNow()
            val results = engine.renderPreviews(jobs, 1600).toList()
            times += mark.elapsedNow().inWholeMilliseconds / 1000.0
            ensure(results.size == jobs.size) { "chunk at $start gave ${results.size} results for ${jobs.size} frames" }
            val bad = results.filterIsInstance<FrameResult.Failed>()
            ensure(bad.isEmpty()) { "${bad.size} of ${jobs.size} frames failed in the chunk at $start, first: ${bad.first().reason}" }
            for (r in results.filterIsInstance<FrameResult.Ok>()) {
                ensure(Files.isRegularFile(r.file) && r.file.fileSize() > 0) { "result file missing or empty for frame ${r.index}" }
                good++
                Files.delete(r.file)
            }
        }
        val seconds = total.elapsedNow().inWholeMilliseconds / 1000.0
        val sorted = times.sorted()
        "%d previews in %d chunks of %d, %d distinct source frames. Total %.0f s (%.2f s per frame); chunk time min %.1f, median %.1f, max %.1f s."
            .format(good, times.size, chunk, sources.size.coerceAtMost(500), seconds, seconds / good, sorted.first(), sorted[sorted.size / 2], sorted.last())
    }

    @Test @Order(2) fun damagedRaw() = record("damaged-raw", dngVersions()) {
        val sources = raws()
        val app = dng()
        val folder = Files.createDirectories(scratch.resolve("damaged"))
        val ext = sources.first().extension
        val good = folder.resolve("good.$ext").also { Files.copy(sources.first(), it) }
        val bad = folder.resolve("damaged.$ext")
        val bytes = Files.readAllBytes(sources.first())
        // Keep the start, lose the rest: a typical interrupted copy.
        Files.write(bad, bytes.copyOf((bytes.size / 8).coerceAtLeast(4096)))
        val exit = runDirect(app.app.resolve("Contents/MacOS/Adobe DNG Converter").toString(), bad)
        val engine = AdobeEngine(app, scratch.resolve("damaged-work"), listOf(exiftool()))
        val results = engine.renderPreviews(listOf(FrameJob(bad, 0, emptyMap()), FrameJob(good, 1, emptyMap())), 800).toList()
        ensure(results.firstOrNull { it.index == 0 } is FrameResult.Failed) { "the damaged copy was not reported as failed: ${results.firstOrNull { it.index == 0 }}" }
        ensure(results.firstOrNull { it.index == 1 } is FrameResult.Ok) { "the good copy beside it did not render: ${results.firstOrNull { it.index == 1 }}" }
        val reason = (results.first { it.index == 0 } as FrameResult.Failed).reason
        "Damaged copy (first eighth of a raw) reported as failed (\"$reason\"); the good copy rendered. Converter run directly on the damaged copy: $exit."
    }

    /** Runs the converter by hand on [raw] to see what exit code it gives. Arguments are a list; the output goes to a scratch folder. */
    private fun runDirect(exe: String, raw: Path): String {
        val out = Files.createDirectories(scratch.resolve("direct-out"))
        val p = ProcessBuilder(listOf(exe, "-c", "-p2", "-d", out.toString(), raw.toString())).redirectErrorStream(true)
            .redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
        if (!p.waitFor(180, TimeUnit.SECONDS)) {
            p.destroyForcibly()
            return "no exit within 180 s (ended by this check)"
        }
        val produced = Files.list(out).use { s -> s.anyMatch { it.extension == "dng" && it.fileSize() > 0 } }
        return "exit code ${p.exitValue()}, ${if (produced) "a DNG was produced" else "no usable DNG produced"}"
    }

    @Test @Order(3) fun hangRecovers() = record("hang-recovery", dngVersions()) {
        val sources = raws()
        val app = dng()
        val folder = Files.createDirectories(scratch.resolve("hang"))
        val marker = folder.resolve("calls")
        val wrapper = folder.resolve("hang-once.sh")
        // The first call never ends (it becomes `sleep`); later calls run the real converter. Arguments stay a list.
        Files.writeString(
            wrapper,
            "#!/bin/sh\nmarker=\"\$1\"; shift\nn=\$(cat \"\$marker\" 2>/dev/null || echo 0)\necho \$((n+1)) > \"\$marker\"\n" +
                "if [ \"\$n\" = 0 ]; then exec sleep 3600; fi\nexec \"\$@\"\n",
        )
        Files.setPosixFilePermissions(wrapper, PosixFilePermissions.fromString("rwx------"))
        val exe = app.app.resolve("Contents/MacOS/Adobe DNG Converter").toString()
        val engine = AdobeEngine(
            app, scratch.resolve("hang-work"), listOf(exiftool()),
            converterFactory = { DngConverter(listOf(wrapper.toString(), marker.toString(), it.toString()), listOf(exiftool()), stallTimeout = 20.seconds) },
        )
        ensure(exe.isNotEmpty()) { "no converter" }
        val jobs = (0 until 3).map { FrameJob(sources[it % sources.size], it, emptyMap()) }
        val started = TimeSource.Monotonic.markNow()
        val results = engine.renderPreviews(jobs, 800).toList()
        val calls = Files.readString(marker).trim()
        val bad = results.filterIsInstance<FrameResult.Failed>()
        ensure(bad.isEmpty()) { "${bad.size} frames failed after the simulated hang, first: ${bad.first().reason}" }
        ensure((calls.toIntOrNull() ?: 0) >= 2) { "the converter was started $calls time(s); the hang was not retried" }
        "First converter start hung and was ended after the 20 s stall limit; $calls starts in all; ${results.size} of ${jobs.size} frames rendered; %.0f s in all.".format(started.elapsedNow().inWholeSeconds.toDouble())
    }

    // ---- Photoshop ----

    private fun photoshopNeeds(): AdobeInstall {
        need(platform.os == OperatingSystem.MACOS, "Photoshop is driven on macOS only")
        need(photoshopAllowed, "Photoshop is brought onto the screen by this check; run scripts/real-checks.sh --photoshop at a time that suits the owner")
        need(!refusedMode, "this run only checks the refused-permission guidance")
        return install(AdobeProgram.PHOTOSHOP) ?: throw NotRun("Adobe Photoshop is not installed")
    }

    private fun osascript(vararg args: String, timeoutSeconds: Long = 300): String {
        val p = ProcessBuilder(listOf("/usr/bin/osascript") + args).redirectErrorStream(true).start()
        val text = p.inputStream.bufferedReader().readText()
        if (!p.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
            p.destroyForcibly()
            throw AssertionError("osascript did not finish in $timeoutSeconds s")
        }
        ensure(p.exitValue() == 0) { "osascript failed (${p.exitValue()}): ${text.trim()}" }
        return text.trim()
    }

    private val stateScript = """
        var s = [];
        for (var i = 0; i < app.documents.length; i++) {
            var d = app.documents[i];
            s.push([d.id, d.name, d.width.value, d.height.value, d.saved, d.historyStates.length].join(":"));
        }
        s.join("|") + "#active=" + (app.documents.length ? app.activeDocument.id : "none");
    """.trimIndent()

    private fun photoshopState(): String =
        osascript("-e", "on run argv", "-e", """tell application id "${AdobeApps.PHOTOSHOP_BUNDLE_ID}" to do javascript (item 1 of argv)""", "-e", "end run", stateScript)

    private val thisRun = HashSet<String>()

    private fun put(id: String, status: CheckStatus, detail: String, versions: String, date: String = today) {
        thisRun += id
        report.record(id, status, detail, versions, date)
    }

    @Test @Order(4) fun photoshopFrames() {
        val versions = "Photoshop ${install(AdobeProgram.PHOTOSHOP)?.version}, ${dngVersions()}, FFmpeg ${tool(Tool.FFMPEG)?.version}"
        val ids = listOf("ps-bitdepth", "ps-settings", "ps-preview-match", "ps-frames-prores", "ps-open-documents")
        try {
            runBlocking { photoshopBody(versions) }
        } catch (e: NotRun) {
            for (id in ids - thisRun) put(id, CheckStatus.NOT_RUN, "Not run: ${e.message}", versions)
        } catch (e: Throwable) {
            for (id in ids - thisRun) put(id, CheckStatus.FAILED, e.message ?: e.javaClass.simpleName, versions)
        }
        for (id in ids) println("[$id] ${report.row(id)?.status?.word}: ${report.row(id)?.detail}")
    }

    private suspend fun photoshopBody(versions: String) {
        val ps = photoshopNeeds()
        val sources = raws()
        val ffprobe = tool(Tool.FFPROBE)?.path ?: throw NotRun("ffprobe was not found")
        val ffmpeg = tool(Tool.FFMPEG)?.path ?: throw NotRun("ffmpeg was not found")
        need(sources.size >= 25, "the sequence has ${sources.size} frames; 25 are needed")
        val wiring = realWiring()

        // A document open before the run. It is a small scratch image; the owner's own documents are included in the snapshot.
        val prior = scratch.resolve("prior-document.png")
        ImageIO.write(BufferedImage(64, 64, BufferedImage.TYPE_INT_RGB).also { for (x in 0 until 64) for (y in 0 until 64) it.setRGB(x, y, x * 4 shl 16 or (y * 4)) }, "png", prior.toFile())
        val stateBefore = run {
            var state = ""
            PhotoshopScratchOpen.prepare {
                osascript(*PhotoshopScratchOpen.arguments(AdobeApps.PHOTOSHOP_BUNDLE_ID, prior.toString()).toTypedArray())
                state = photoshopState()
                ensure("prior-document.png" in state) { "the scratch document did not open in Photoshop: $state" }
            }
            state
        }

        val log = StringBuilder()
        val store = VerificationStore(wiring.verificationFolder)
        try {
            val code = runCli(
                listOf("verify", sequence.toString(), "--engine", "adobe", "--work-dir", scratch.resolve("verify-work").toString()),
                out = { log.appendLine(it) }, err = { log.appendLine(it) },
                command = buildCli(verify = VerifyCommand(wiring = { wiring }, print = { log.appendLine(it) }, printError = { log.appendLine(it) })),
            )
            log.appendLine("verify exit code $code")
            val rec = store.lookup("adobe", ps.version)
            if (rec == null) {
                for (id in listOf("ps-bitdepth", "ps-settings", "ps-preview-match")) put(id, CheckStatus.FAILED, "No stored result for Photoshop ${ps.version}: ${log.toString().trim().takeLast(400)}", versions)
            } else {
                put("ps-bitdepth", if (rec.bitDepth == BitDepthVerdict.PASS) CheckStatus.PASSED else CheckStatus.FAILED, "${rec.bitDepth}: ${rec.bitDepthMessage}", versions)
                put("ps-settings", if (rec.settings == SettingsVerdict.PASS) CheckStatus.PASSED else CheckStatus.FAILED, "${rec.settings}: ${rec.settingsMessage}", versions)
                put("ps-preview-match", if (rec.previewMatch == PreviewVerdict.PASS) CheckStatus.PASSED else CheckStatus.FAILED, "${rec.previewMatch}: ${rec.previewMatchMessage}", versions)
            }
            if (rec?.passed != true) {
                put("ps-frames-prores", CheckStatus.NOT_RUN, "Not run: the bit-depth and settings checks did not pass, so the render would not be called 16-bit.", versions)
            } else {
                val mov = Files.createDirectories(scratch.resolve("movie")).resolve("frames-1-25.mov")
                val out = StringBuilder()
                val mark = TimeSource.Monotonic.markNow()
                val code = runCli(
                    listOf("render", sequence.toString(), "--out", mov.toString(), "--frames", "1-25", "--engine", "adobe", "--work-dir", scratch.resolve("render-work").toString()),
                    out = { out.appendLine(it) }, err = { out.appendLine(it) },
                    command = buildCli(render = RenderCommand(wiring = { wiring }, print = { out.appendLine(it) }, printError = { out.appendLine(it) })),
                )
                val seconds = mark.elapsedNow().inWholeSeconds
                val status = try {
                    ensure(code == 0) { "render exit code $code: ${out.toString().trim().takeLast(400)}" }
                    ensure(!out.contains("8-bit final")) { "the render used the 8-bit route" }
                    ensure(Files.isRegularFile(mov) && mov.fileSize() > 0) { "no movie was written" }
                    val probe = runTool(ffprobe.toString(), "-v", "error", "-select_streams", "v:0", "-count_frames", "-show_entries", "stream=codec_name,pix_fmt,nb_read_frames", "-of", "default=nw=1", mov.toString())
                    val facts = probe.lines().mapNotNull { l -> l.split('=', limit = 2).takeIf { it.size == 2 }?.let { it[0] to it[1] } }.toMap()
                    ensure(facts["codec_name"] == "prores") { "codec is ${facts["codec_name"]}, not prores" }
                    ensure(facts["pix_fmt"]?.startsWith("yuv422p10") == true) { "pixel format is ${facts["pix_fmt"]}" }
                    ensure(facts["nb_read_frames"] == "25") { "the movie has ${facts["nb_read_frames"]} frames, not 25" }
                    val decode = runTool(ffmpeg.toString(), "-v", "error", "-i", mov.toString(), "-f", "null", "-")
                    ensure(decode.isBlank()) { "decoding the movie reported errors: ${decode.take(300)}" }
                    CheckStatus.PASSED to "Frames 1-25 through Photoshop in $seconds s; ${mov.fileSize() / 1_000_000} MB ProRes ${facts["pix_fmt"]}, 25 frames decoded without errors."
                } catch (e: AssertionError) {
                    CheckStatus.FAILED to (e.message ?: "failed")
                }
                put("ps-frames-prores", status.first, status.second, versions)
            }
        } finally {
            val stateAfter = try { photoshopState() } catch (e: AssertionError) { "unreadable: ${e.message}" }
            // Close only the scratch document this check opened, without saving.
            runCatching {
                osascript(
                    "-e", "on run argv", "-e", """tell application id "${AdobeApps.PHOTOSHOP_BUNDLE_ID}" to do javascript (item 1 of argv)""", "-e", "end run",
                    "for (var i = app.documents.length - 1; i >= 0; i--) { if (app.documents[i].name == 'prior-document.png') app.documents[i].close(SaveOptions.DONOTSAVECHANGES); }",
                )
            }
            val same = stateAfter == stateBefore
            put(
                "ps-open-documents", if (same) CheckStatus.PASSED else CheckStatus.FAILED,
                if (same) "Documents before and after were identical (ids, names, sizes, saved flags, history length, active document): $stateBefore"
                else "Document state changed. Before: $stateBefore. After: $stateAfter", versions, today,
            )
        }
    }

    private fun runTool(vararg command: String): String {
        val p = ProcessBuilder(command.toList()).redirectErrorStream(true).start()
        val text = p.inputStream.bufferedReader().readText()
        ensure(p.waitFor(300, TimeUnit.SECONDS)) { "${Path.of(command[0]).fileName} did not finish" }
        return text.trim()
    }

    /** Owner step: revoke Automation for the calling app first (System Settings > Privacy & Security > Automation). */
    @Test @Order(5) fun refusedGuidance() = record("automation-refused", "Photoshop ${install(AdobeProgram.PHOTOSHOP)?.version ?: "not found"}") {
        need(refusedMode, "an owner step: revoke Automation for the terminal, then run scripts/real-checks.sh --refused (nothing was changed on the owner's settings)")
        need(platform.os == OperatingSystem.MACOS, "macOS only")
        val ps = install(AdobeProgram.PHOTOSHOP) ?: throw NotRun("Photoshop is not installed")
        val bridge = PhotoshopFinals(ps, { println(it) })
        val engine = AdobeEngine(null, scratch.resolve("refused-work"), photoshop = bridge)
        val results = try {
            engine.renderFinals(listOf(FrameJob(raws().first(), 0, emptyMap()))).toList()
        } catch (e: IllegalArgumentException) {
            val message = e.message.orEmpty()
            ensure("System Settings" in message && "Automation" in message) { "refusal gave no guidance: $message" }
            return@record "macOS refused; the guidance was: $message"
        }
        val r = results.single()
        if (r is FrameResult.Ok) throw NotRun("permission was not refused, the render succeeded; revoke Automation for the calling app and run again")
        val reason = (r as FrameResult.Failed).reason
        ensure("System Settings" in reason && "Automation" in reason) { "refusal gave no guidance: $reason" }
        "macOS refused; the guidance was: $reason"
    }

    // ---- RawTherapee ----

    @Test @Order(6) fun rawTherapeeVerify() = record("rawtherapee-verify", "RawTherapee ${tool(Tool.RAWTHERAPEE)?.version ?: "not found"}") {
        need(!refusedMode, "this run only checks the refused-permission guidance")
        val folder = sequence ?: throw NotRun("KEYLAPSE_TEST_SEQUENCE is not set")
        need(tool(Tool.RAWTHERAPEE) != null, "RawTherapee was not found")
        val log = StringBuilder()
        val wiring = realWiring()
        val code = runCli(
            listOf("verify", folder.toString(), "--engine", "rawtherapee", "--work-dir", scratch.resolve("rt-work").toString()),
            out = { log.appendLine(it) }, err = { log.appendLine(it) },
            command = buildCli(verify = VerifyCommand(wiring = { wiring }, print = { log.appendLine(it) }, printError = { log.appendLine(it) })),
        )
        ensure(code == 0) { "verify exit code $code: ${log.toString().trim().takeLast(500)}" }
        log.toString().trim()
    }

    // ---- Criteria the ordinary test suite settles ----

    @Test @Order(7) fun unitCriteria() {
        val suite = System.getenv("KEYLAPSE_UNIT_SUITE")
        val covering = mapOf(
            "default-table" to "EngineChoiceTest",
            "camera-regression" to "PhotoshopFinalsTest.scriptGuardsDocumentsAndDialogs, PhotoshopFinalsTest.rejectsCameraOutputEvenWhenDepthPasses",
            "xmp-roundtrip" to "XmpWriterTest",
            "eight-bit-label" to "DngConverterTest, EngineChoiceTest",
            "version-warning" to "AdobeAppsTest.cameraRawVersionsAreReadAndDifferencesWarned, FinalRenderTest (versions never mixed)",
        )
        for ((id, tests) in covering) {
            when (suite) {
                "passed" -> put(id, CheckStatus.PASSED, "Settled by fakes, not by real programs: $tests passed in ./scripts/test.sh on this machine.", "JDK ${System.getProperty("java.version")}", today)
                "failed" -> put(id, CheckStatus.FAILED, "./scripts/test.sh failed on this machine; see its output. Covering tests: $tests.", "JDK ${System.getProperty("java.version")}", today)
                else -> put(id, CheckStatus.NOT_RUN, "Not run: scripts/real-checks.sh was started without the unit suite.", "", today)
            }
        }
        put("windows-spike", CheckStatus.NOT_RUN, "Not run: needs a Windows machine; see docs/spikes/adobe-windows.md. Adobe is not offered on Windows until proven.", "", today)
        val sliders = PhotoshopSliders.read(System.getProperty("keylapse.real.sliderOutcome")?.let { Path.of(it) })
        if (sliders != null) put("sliders-real", sliders.status, sliders.detail, sliders.versions, sliders.date)
        else put("sliders-real", CheckStatus.NOT_RUN, "Not run: the Photoshop slider check has not been run; use scripts/real-checks.sh --sliders --photoshop at a time that suits the owner (see docs/results/controls.md).", "", today)
    }

    // ---- helpers ----

    /** Name, size, time and SHA-256 of every file below [folder]. Only reads. */
    private fun snapshot(folder: Path): Map<String, String> = Files.walk(folder).use { s ->
        s.sorted().toList().associate { p ->
            val rel = folder.relativize(p).toString()
            val digest = if (Files.isRegularFile(p)) {
                val md = MessageDigest.getInstance("SHA-256")
                Files.newInputStream(p).use { input ->
                    val buf = ByteArray(1 shl 20)
                    while (true) { val n = input.read(buf); if (n < 0) break; md.update(buf, 0, n) }
                }
                md.digest().joinToString("") { "%02x".format(it) }
            } else "dir"
            rel to "${if (Files.isRegularFile(p)) Files.size(p) else 0}/${Files.getLastModifiedTime(p).toMillis()}/$digest"
        }
    }

    private fun machine(): String {
        fun sh(vararg c: String) = try { runTool(*c) } catch (e: Exception) { "unknown" }
        return if (platform.os == OperatingSystem.MACOS) {
            "${sh("/usr/sbin/sysctl", "-n", "hw.model")}, macOS ${sh("/usr/bin/sw_vers", "-productVersion")}, ${System.getProperty("os.arch")}, JDK ${System.getProperty("java.version")}"
        } else "${System.getProperty("os.name")} ${System.getProperty("os.version")}, ${System.getProperty("os.arch")}, JDK ${System.getProperty("java.version")}"
    }
}
