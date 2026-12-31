@file:OptIn(kotlin.io.path.ExperimentalPathApi::class)

package io.github.brianm998.keylapse.app.live

import io.github.brianm998.keylapse.app.Wiring
import io.github.brianm998.keylapse.app.playback.PreviewJobs
import io.github.brianm998.keylapse.app.playback.Viewport
import io.github.brianm998.keylapse.app.realWiring
import io.github.brianm998.keylapse.app.state.AppState
import io.github.brianm998.keylapse.app.state.EngineController
import io.github.brianm998.keylapse.app.state.Session
import io.github.brianm998.keylapse.app.thumbs.SequencePreviews
import io.github.brianm998.keylapse.app.thumbs.runPreviews
import io.github.brianm998.keylapse.core.SettingValue
import io.github.brianm998.keylapse.engine.SharedControl
import io.github.brianm998.keylapse.platform.Tool
import io.github.brianm998.keylapse.platform.ToolResult
import io.github.brianm998.keylapse.project.ProjectFile
import io.github.brianm998.keylapse.render.preview.PreviewDetail
import io.github.brianm998.keylapse.render.preview.PreviewInput
import io.github.brianm998.keylapse.render.preview.PreviewStatus
import io.github.brianm998.keylapse.verify.EngineKind
import io.github.brianm998.keylapse.verify.VerificationStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Tag
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.deleteRecursively
import kotlin.io.path.extension
import kotlin.io.path.isRegularFile
import kotlin.test.Test
import kotlin.test.assertNotNull

/**
 * Accuracy of slider ladders with the real engines (docs/results/slider-ladder.md, decision 4637).
 *
 * Opt-in, tag `ladder-real`, run with `scripts/real-checks.sh --ladder`; `./scripts/test.sh` does not run it. It reports
 * itself as skipped unless `KEYLAPSE_TEST_SEQUENCE` names a folder with at least [FRAMES] raw files and RawTherapee,
 * Adobe DNG Converter and ExifTool are installed. Photoshop is never started and no window is opened.
 *
 * [FRAMES] photos spread over the sequence (so they differ in brightness) are copied to a temporary folder. For each
 * engine the app's own preview owner builds the proxies and prepares the ladders of Exposure, Temperature and Tint of
 * each frame. For each ladder the value halfway between two middle rungs (halfway in EV, mired or the control's own
 * units) is blended from the decoded rungs and compared with a real render of the same 4x proxy at that value: the mean
 * absolute difference of 255 over red, green and blue. Fails when fewer than [FRAMES] frames are measured, no ladder is
 * made, or any mean error is above [TARGET_ERROR].
 */
@Tag("ladder-real")
class SliderLadderRealTest {
    private val rawExtensions = setOf("arw", "nef", "cr2", "cr3", "raf", "dng", "rw2", "orf")

    private fun raws(folder: Path): List<Path> = Files.list(folder).use { s ->
        s.filter { it.isRegularFile() && it.extension.lowercase() in rawExtensions }.sorted().toList()
    }

    private class Row(val engine: String, val frame: Int, val control: String, val brightness: Double, val rungs: Int, val prepareMs: Long, val error: Double)

    @Test fun `halfway blends of ladders match real renders from the same proxy`() = runBlocking {
        val folder = System.getenv("KEYLAPSE_TEST_SEQUENCE")?.takeIf { it.isNotBlank() }?.let { Path.of(it) }
        assumeTrue(folder != null && Files.isDirectory(folder), "KEYLAPSE_TEST_SEQUENCE is not set to a folder")
        val all = raws(folder!!)
        assumeTrue(all.size >= FRAMES, "the sequence has fewer than $FRAMES raw files")
        val temp = Files.createTempDirectory("keylapse-ladder-real")
        val real = realWiring()
        val found = real.tools.filterIsInstance<ToolResult.Found>().associateBy { it.tool }
        try {
            for (t in listOf(Tool.RAWTHERAPEE, Tool.EXIFTOOL)) assumeTrue(t in found, "${t.id} is not installed")
            val installed = real.facts(VerificationStore(temp.resolve("facts")))
            assumeTrue(installed.rawTherapeeInstalled, "RawTherapee is not installed")
            assumeTrue(installed.dngConverterInstalled, "Adobe DNG Converter is not installed")
            assumeTrue(real.proxyConverter != null, "no proxies can be built here: ${real.proxyReason}")
            execute(all, temp, real, found)
        } finally {
            runCatching { temp.deleteRecursively() }
        }
    }

    private suspend fun execute(all: List<Path>, temp: Path, real: Wiring, found: Map<Tool, ToolResult.Found>) {
        val failures = ArrayList<String>()
        val sequence = Files.createDirectories(temp.resolve("sequence"))
        // Spread over the sequence: a time-lapse changes brightness along it.
        val picks = (0 until FRAMES).map { all[it * (all.size - 1) / (FRAMES - 1)] }.distinct()
        for (raw in picks) Files.copy(raw, sequence.resolve(raw.fileName.toString()))
        val wiring = Wiring(
            metadata = real.metadata,
            facts = { store -> real.facts(store).copy(photoshopInstalled = false, photoshopWorking = false) },
            engineFor = real.engineFor,
            verificationFolder = temp.resolve("verification"),
            workBase = temp.resolve("work"),
            recentFile = temp.resolve("recent.txt"),
            projectBase = temp.resolve("projects"),
            toolProblems = real.toolProblems,
            verifier = real.verifier,
            encoder = real.encoder,
            disk = real.disk,
            tools = real.tools,
            proxyConverter = real.proxyConverter,
            proxyReason = real.proxyReason,
        )
        val rows = ArrayList<Row>()
        val versions = LinkedHashMap<String, String>()
        for (kind in listOf(EngineKind.RAWTHERAPEE, EngineKind.ADOBE)) {
            try {
                rows += runEngine(kind, sequence, wiring, failures, versions)
            } catch (e: Exception) {
                failures += "${kind.id}: the check stopped: ${clean(e.message ?: e.javaClass.simpleName, temp)}"
            }
        }
        val frames = rows.map { it.engine to it.frame }.distinct().groupBy { it.first }
        for ((engine, f) in frames) if (f.size < FRAMES) failures += "$engine: only ${f.size} frames measured"
        if (frames.isEmpty()) failures += "nothing was measured"
        for (r in rows) if (r.error > TARGET_ERROR) failures += "${r.engine} frame ${r.frame} ${r.control}: mean error ${"%.2f".format(r.error)} is above $TARGET_ERROR"
        val report = report(rows, versions, failures, real, found)
        val target = Path.of(System.getProperty("keylapse.real.ladder") ?: "build/slider-ladder.md")
        target.toAbsolutePath().parent?.let { Files.createDirectories(it) }
        Files.writeString(target, report)
        println(report)
        if (failures.isNotEmpty()) error("Failed:\n" + failures.joinToString("\n") { "- $it" })
    }

    private fun clean(text: String, vararg paths: Path): String =
        paths.fold(text) { t, p -> t.replace(p.toString(), "<folder>") }.replace(System.getProperty("user.home"), "~").take(300)

    private suspend fun runEngine(kind: EngineKind, sequence: Path, wiring: Wiring, failures: MutableList<String>, versions: MutableMap<String, String>): List<Row> {
        val id = kind.id
        val rows = ArrayList<Row>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val app = AppState(scope, saveFile = { file, p -> ProjectFile.save(file, p) })
            val engines = EngineController(scope, wiring, app)
            val session = Session(scope, wiring, app, engines)
            engines.choose(kind)
            session.importFolder(sequence).join()
            val opened = assertNotNull(app.sequence.value, "the folder was not opened: ${session.importState.value}")
            versions[id] = opened.project.engine.version
            val ready = CompletableDeferred<SequencePreviews>()
            scope.launch { session.runPreviews(app.sequence.value!!) { ready.complete(it) } }
            val previews = withTimeout(60_000) { ready.await() }
            val queues = withTimeout(120_000) { while (previews.queuesOf(id) == null) delay(50); previews.queuesOf(id)!! }
            val drag = checkNotNull(queues.drag) { "$id has no drag queue" }
            val shared = listOf(SharedControl.EXPOSURE, SharedControl.TEMPERATURE, SharedControl.TINT).mapNotNull { s -> queues.controls.firstOrNull { it.shared == s } }
            for (frame in 1..opened.project.frames.size) {
                app.setCurrentFrame(frame)
                previews.setViewer(Viewport(frame, null, emptyList()))
                previews.setView(frame, emptySet())
                val begun = System.nanoTime()
                var brightness = 0.0
                for (spec in shared) {
                    val files = withTimeout(PROXY_MINUTES * 60_000) {
                        var f = previews.ladderFiles(app.sequence.value!!.project, frame, false, spec)
                        while (f == null) { delay(100); f = previews.ladderFiles(app.sequence.value!!.project, frame, false, spec) }
                        f
                    }
                    val prepared = (System.nanoTime() - begun) / 1_000_000
                    val pictures = withContext(Dispatchers.Default) { SliderLadder.unify(files.files.map { (v, f) -> v to LiveImages.decode(f) }) }
                    val mid = files.files.size / 2
                    val a = SliderLadder.position(spec, files.files[mid - 1].first)
                    val b = SliderLadder.position(spec, files.files[mid].first)
                    val position = (a + b) / 2
                    val value = if (spec.shared == SharedControl.TEMPERATURE) -1_000_000.0 / position else position
                    val blended = checkNotNull(SliderLadder.pictureAt(spec, pictures, value)) { "no blend at $value" }
                    // A real render of the same proxy at that value.
                    val job = PreviewJobs(app.sequence.value!!.project, queues.controls).job(frame)
                    val asked = job.copy(settings = job.settings + (spec.key to SettingValue.Numeric(value)))
                    drag.setViewport(frame, setOf(frame))
                    drag.setFrames(listOf(asked))
                    val status = withTimeout(RENDER_SECONDS * 1000) {
                        var s = drag.statuses.value[frame]
                        while (s !is PreviewStatus.Ready && s !is PreviewStatus.Failed) { delay(20); s = drag.statuses.value[frame] }
                        s
                    }
                    if (status !is PreviewStatus.Ready || !status.draft) { failures += "$id frame $frame ${spec.label}: the reference was not rendered from the proxy"; continue }
                    val reference = withContext(Dispatchers.Default) { LiveImages.decode(status.file) }
                    val (blend, ref) = SliderLadder.unify(listOf(0.0 to blended, 1.0 to reference)).map { it.second }
                    brightness = ref.pixels.sumOf { p -> (((p shr 16) and 255) + ((p shr 8) and 255) + (p and 255)) / 3.0 } / ref.pixels.size
                    rows += Row(id, frame, spec.label, brightness, files.files.size, prepared, meanError(blend, ref))
                }
                drag.setFrames(emptyList())
            }
        } finally {
            scope.cancel()
        }
        return rows
    }

    private fun meanError(a: Argb, b: Argb): Double {
        require(a.width == b.width && a.height == b.height)
        var sum = 0L
        for (i in a.pixels.indices) {
            val p = a.pixels[i]
            val q = b.pixels[i]
            sum += Math.abs(((p shr 16) and 255) - ((q shr 16) and 255)) + Math.abs(((p shr 8) and 255) - ((q shr 8) and 255)) + Math.abs((p and 255) - (q and 255))
        }
        return sum / (3.0 * a.pixels.size)
    }

    private fun machine(): String {
        val cpu = if (System.getProperty("os.name").startsWith("Mac")) {
            runCatching {
                val p = ProcessBuilder("/usr/sbin/sysctl", "-n", "machdep.cpu.brand_string").redirectErrorStream(true).start()
                val text = p.inputStream.readBytes().toString(Charsets.UTF_8).trim()
                p.waitFor(10, TimeUnit.SECONDS)
                text.ifBlank { "unknown" }
            }.getOrDefault("unknown")
        } else "n/a"
        return "${System.getProperty("os.name")} ${System.getProperty("os.version")} ${System.getProperty("os.arch")}, $cpu, ${Runtime.getRuntime().availableProcessors()} cores"
    }

    private fun report(rows: List<Row>, versions: Map<String, String>, failures: List<String>, real: Wiring, found: Map<Tool, ToolResult.Found>): String {
        val out = StringBuilder()
        out.appendLine("# Slider ladders with the real engines")
        out.appendLine()
        out.appendLine("Run: ${java.time.LocalDate.now()}, $FRAMES frames spread over the test sequence, machine: ${machine()}")
        out.appendLine("Engines: ${versions.entries.joinToString("; ") { "${it.key} ${it.value}" }}; Adobe DNG Converter ${real.proxyConverter?.version ?: "unknown"} (builds the proxies); " +
            found.values.sortedBy { it.tool.id }.joinToString("; ") { "${it.tool.id} ${it.version}" })
        out.appendLine()
        out.appendLine("Evidence: [TESTED] for the engines, versions and machine above only. The error is the mean absolute difference of 255 over red, green and blue between the picture blended from the two middle rungs, halfway between them (in EV, mired or the control's units), and a real render of the same 4x proxy at that value. Target [DESIGN]: under $TARGET_ERROR.")
        out.appendLine()
        out.appendLine("| engine | frame | mean brightness | control | rungs | ladder ready after ms | mean error | target |")
        out.appendLine("|---|---|---|---|---|---|---|---|")
        for (r in rows) out.appendLine("| ${r.engine} | ${r.frame} | ${"%.0f".format(r.brightness)} | ${r.control} | ${r.rungs} | ${r.prepareMs} | ${"%.2f".format(r.error)} | ${if (r.error <= TARGET_ERROR) "met" else "MISSED"} |")
        out.appendLine()
        out.appendLine("## Result")
        if (failures.isEmpty()) out.appendLine("All halfway blends were within $TARGET_ERROR levels of a real render from the same proxy.")
        else failures.forEach { out.appendLine("- FAILED: $it") }
        return out.toString()
    }

    private companion object {
        const val FRAMES = 3
        const val TARGET_ERROR = 2.0
        const val PROXY_MINUTES = 30L
        const val RENDER_SECONDS = 120L
    }
}
