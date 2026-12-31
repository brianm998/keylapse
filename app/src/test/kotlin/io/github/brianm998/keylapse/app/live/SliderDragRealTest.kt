@file:OptIn(kotlin.io.path.ExperimentalPathApi::class)

package io.github.brianm998.keylapse.app.live

import io.github.brianm998.keylapse.app.Wiring
import io.github.brianm998.keylapse.app.playback.PreviewJobs
import io.github.brianm998.keylapse.app.playback.Viewport
import io.github.brianm998.keylapse.app.realWiring
import io.github.brianm998.keylapse.app.state.AppState
import io.github.brianm998.keylapse.app.state.EditResult
import io.github.brianm998.keylapse.app.state.EngineController
import io.github.brianm998.keylapse.app.state.Session
import io.github.brianm998.keylapse.app.thumbs.SequencePreviews
import io.github.brianm998.keylapse.app.thumbs.runPreviews
import io.github.brianm998.keylapse.app.ui.frame.Viewer
import io.github.brianm998.keylapse.app.ui.right.ControlsModel
import io.github.brianm998.keylapse.engine.ControlSpec
import io.github.brianm998.keylapse.engine.FrameJob
import io.github.brianm998.keylapse.engine.FrameResult
import io.github.brianm998.keylapse.engine.SharedControl
import io.github.brianm998.keylapse.platform.Tool
import io.github.brianm998.keylapse.platform.ToolResult
import io.github.brianm998.keylapse.project.ProjectFile
import io.github.brianm998.keylapse.render.preview.PreviewDetail
import io.github.brianm998.keylapse.render.preview.PreviewInput
import io.github.brianm998.keylapse.render.preview.PreviewStatus
import io.github.brianm998.keylapse.verify.EngineChoice
import io.github.brianm998.keylapse.verify.EngineKind
import io.github.brianm998.keylapse.verify.EngineSelection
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
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.Collections
import java.util.concurrent.TimeUnit
import kotlin.io.path.deleteRecursively
import kotlin.io.path.extension
import kotlin.io.path.isRegularFile
import kotlin.test.Test
import kotlin.test.assertNotNull

/**
 * Speed and accuracy of slider drags with the real engines (docs/results/slider-drag.md).
 *
 * Opt-in, tag `drag-real`, run with `scripts/real-checks.sh --drag`; `./scripts/test.sh` does not run it. It reports
 * itself as skipped unless `KEYLAPSE_TEST_SEQUENCE` names a folder with at least [FRAMES] raw files and RawTherapee,
 * Adobe DNG Converter and ExifTool are installed. Photoshop is never started and no window is opened.
 *
 * A few frames are copied to a temporary folder (the source folder is only read; its checksums are compared at the end).
 * For each engine the app's own preview owner builds the proxies and runs its accuracy check; then a real [Viewer] is
 * dragged through the app's own path (`beginDrag`, `dragTo`, `endDrag`, with the edits made through the same commands the
 * slider panel uses), one step about every 16 ms, on Exposure, Temperature, Tint and one more control.
 *
 * Per control it records: the time from a step to the picture that shows it (median, 90th percentile, longest), the time
 * to the first picture made by a real render, the time from release to the final preview, what each shown picture was
 * made from, and its mean error (of 255, over red, green and blue) against a real render of the original at the same
 * settings, scaled to the picture's size. A picture made inside the step call counts as an estimate, a later one as a
 * proxy render; the "ladder" does not exist yet and is listed as such.
 *
 * It fails when no proxy is used, a proxy render never arrives, or no real picture follows the release. The two
 * targets (under 16 ms per step, mean error under 2 of 255) are reported as met or missed, without failing, until the
 * parts that meet them have landed. Offscreen numbers say nothing about smoothness on screen.
 */
@Tag("drag-real")
class SliderDragRealTest {
    private val rawExtensions = setOf("arw", "nef", "cr2", "cr3", "raf", "dng", "rw2", "orf")

    private fun raws(folder: Path): List<Path> = Files.list(folder).use { s ->
        s.filter { it.isRegularFile() && it.extension.lowercase() in rawExtensions }.sorted().toList()
    }

    private fun snapshot(folder: Path): List<String> {
        val out = ArrayList<String>()
        Files.walk(folder).use { s ->
            for (p in s.sorted().toList()) {
                val a = Files.readAttributes(p, BasicFileAttributes::class.java)
                val sum = if (a.isRegularFile) sha256(p) else ""
                out += "${folder.relativize(p)}|${a.size()}|${a.lastModifiedTime().toMillis()}|$sum"
            }
        }
        return out
    }

    private fun sha256(file: Path): String {
        val md = MessageDigest.getInstance("SHA-256")
        Files.newInputStream(file).use { i ->
            val buf = ByteArray(1 shl 20)
            while (true) { val n = i.read(buf); if (n < 0) break; md.update(buf, 0, n) }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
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
        return "${System.getProperty("os.name")} ${System.getProperty("os.version")} ${System.getProperty("os.arch")}, $cpu, " +
            "${Runtime.getRuntime().availableProcessors()} cores, JDK ${System.getProperty("java.version")}"
    }

    private enum class Source(val label: String) { ESTIMATE("estimate"), PROXY("proxy render") }

    /** A picture the viewer showed, when, and where it came from. */
    private class Emission(val at: Long, val picture: Argb, var source: Source = Source.PROXY)

    private class Step(val job: FrameJob, val start: Long, var returned: Long = 0)

    private class Row(
        val engine: String,
        val control: String,
        val steps: Int,
        val unanswered: Int,
        val latenciesMs: List<Double>,
        val firstRenderMs: Double?,
        val toNewPictureMs: Double?,
        val toFinalMs: Double?,
        val estimates: Int,
        val renders: Int,
        val errors: Map<Source, List<Double>>,
        val note: String,
    ) {
        fun median() = percentile(0.5)
        fun p90() = percentile(0.9)
        fun longest() = latenciesMs.maxOrNull()
        private fun percentile(p: Double): Double? =
            latenciesMs.sorted().let { if (it.isEmpty()) null else it[(Math.ceil(p * it.size).toInt() - 1).coerceIn(0, it.size - 1)] }
        fun allErrors() = errors.values.flatten()
        fun meanError() = allErrors().let { if (it.isEmpty()) null else it.average() }
    }

    @Test fun `dragging sliders with the real engines on proxies`() = runBlocking {
        val folder = System.getenv("KEYLAPSE_TEST_SEQUENCE")?.takeIf { it.isNotBlank() }?.let { Path.of(it) }
        assumeTrue(folder != null && Files.isDirectory(folder), "KEYLAPSE_TEST_SEQUENCE is not set to a folder")
        val all = raws(folder!!)
        assumeTrue(all.size >= FRAMES, "the sequence has fewer than $FRAMES raw files")

        val temp = Files.createTempDirectory("keylapse-drag-real")
        val real = realWiring()
        val found = real.tools.filterIsInstance<ToolResult.Found>().associateBy { it.tool }
        try {
            for (t in listOf(Tool.RAWTHERAPEE, Tool.EXIFTOOL)) assumeTrue(t in found, "${t.id} is not installed")
            val installed = real.facts(VerificationStore(temp.resolve("facts")))
            assumeTrue(installed.rawTherapeeInstalled, "RawTherapee is not installed")
            assumeTrue(installed.dngConverterInstalled, "Adobe DNG Converter is not installed")
            assumeTrue(real.proxyConverter != null, "no proxies can be built here: ${real.proxyReason}")
            execute(folder, all, temp, real, found)
        } finally {
            runCatching { temp.deleteRecursively() }
        }
    }

    private suspend fun execute(folder: Path, all: List<Path>, temp: Path, real: Wiring, found: Map<Tool, ToolResult.Found>) {
        val failures = ArrayList<String>()
        val start = minOf(UNCLIPPED, all.size - FRAMES)
        val sequence = Files.createDirectories(temp.resolve("sequence"))
        for (raw in all.subList(start, start + FRAMES)) Files.copy(raw, sequence.resolve(raw.fileName.toString()))
        val sourceBefore = snapshot(folder)
        val copyBefore = snapshot(sequence)

        // Real engines; nothing of the user's own settings, projects or caches is read or written. Photoshop is switched off.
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
                rows += runEngine(kind, sequence, temp, wiring, failures, versions)
            } catch (e: Exception) {
                failures += "${kind.id}: the check stopped: ${clean(e.message ?: e.javaClass.simpleName, temp, folder)}"
            }
        }

        val sourceAfter = snapshot(folder)
        if (sourceBefore != sourceAfter) failures += "the source folder changed"
        if (copyBefore != snapshot(sequence)) failures += "the folder the app opened changed"

        val report = report(rows, versions, failures, real, found, sourceBefore == sourceAfter)
        val target = Path.of(System.getProperty("keylapse.real.drag") ?: "build/slider-drag.md")
        target.toAbsolutePath().parent?.let { Files.createDirectories(it) }
        Files.writeString(target, report)
        println(report)
        if (failures.isNotEmpty()) error("Failed:\n" + failures.joinToString("\n") { "- $it" })
    }

    private fun clean(text: String, vararg paths: Path): String =
        paths.fold(text) { t, p -> t.replace(p.toString(), "<folder>") }.replace(System.getProperty("user.home"), "~").take(300)

    private suspend fun runEngine(
        kind: EngineKind, sequence: Path, temp: Path, wiring: Wiring, failures: MutableList<String>, versions: MutableMap<String, String>,
    ): List<Row> {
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
            if (opened.project.engine.id != id) { failures += "$id is not the active engine after choosing it"; return rows }
            versions[id] = opened.project.engine.version

            val ready = CompletableDeferred<SequencePreviews>()
            scope.launch { session.runPreviews(app.sequence.value!!) { ready.complete(it) } }
            val previews = withTimeout(60_000) { ready.await() }
            previews.setViewer(Viewport(CURRENT, null, emptyList()))
            previews.setView(CURRENT, emptySet())

            // Proxies: built in the background, then the engine's accuracy check decides. The drag asks the same provider.
            val queues = withTimeout(120_000) { while (previews.queuesOf(id) == null) delay(50); previews.queuesOf(id)!! }
            val controls = queues.controls
            fun proxyUsed(): Boolean {
                val project = app.sequence.value?.project ?: return false
                val provider = queues.dragInputs ?: return false
                return provider.inputFor(PreviewJobs(project, controls).job(CURRENT), PreviewDetail.EIGHTH) is PreviewInput.Proxy
            }
            val proxyDeadline = System.nanoTime() + PROXY_MINUTES * 60_000_000_000L
            while (!proxyUsed() && System.nanoTime() < proxyDeadline && previews.failures.value.isEmpty()) delay(500)
            if (!proxyUsed()) {
                val why = previews.failures.value[id] ?: "the proxies were not built or the accuracy check did not pass in $PROXY_MINUTES minutes"
                failures += "$id: proxies are not used for the dragged frame ($why)"
                return rows
            }

            // The first real picture of the frame, from the normal queue, as the drag starts from.
            fun status() = queues.normal.statuses.value[CURRENT]
            withTimeout(PICTURE_SECONDS * 1000) { while (status() !is PreviewStatus.Ready) delay(20) }

            val option = (EngineChoice.select(wiring.facts(VerificationStore(wiring.verificationFolder)), kind) as EngineSelection.Chosen).option
            val engine = wiring.engineFor(option, Files.createDirectories(temp.resolve("reference-$id")))
            val edge = maxOf(opened.project.preview.width, opened.project.preview.height)

            val viewer = Viewer(app, FRAMES, scope)
            viewer.previews = previews
            viewer.controls = controls
            viewer.approximation = queues.approximation

            for (spec in chosenControls(controls)) {
                rows += try {
                    dragControl(id, spec, app, viewer, queues.normal.statuses::value, ::status, engine, edge, controls, failures)
                } catch (e: Exception) {
                    failures += "$id ${spec.label}: ${clean(e.message ?: e.javaClass.simpleName, temp, sequence)}"
                    continue
                }
                // Back to the default and wait for the frame's picture to be current, so the next control starts from the same settings.
                val project = app.sequence.value!!.project
                app.execute(ControlsModel(project, controls, CURRENT).reset(spec))
                delay(500)
                withTimeout(PICTURE_SECONDS * 1000) { while (status().let { it !is PreviewStatus.Ready || it.fullComing }) delay(20) }
            }
        } finally {
            scope.cancel()
        }
        return rows
    }

    /** Exposure, Temperature, Tint and one more control, as the engine names them. */
    private fun chosenControls(controls: List<ControlSpec>): List<ControlSpec> {
        val shared = listOf(SharedControl.EXPOSURE, SharedControl.TEMPERATURE, SharedControl.TINT).mapNotNull { s -> controls.firstOrNull { it.shared == s } }
        val others = controls.filter { it.shared == null }
        val more = EXTRA_CONTROLS.firstNotNullOfOrNull { name -> others.firstOrNull { it.cliName == name } } ?: others.firstOrNull()
        return shared + listOfNotNull(more)
    }

    private suspend fun dragControl(
        engineId: String, spec: ControlSpec, app: AppState, viewer: Viewer,
        statuses: () -> Map<Int, PreviewStatus>, status: () -> PreviewStatus?,
        engine: io.github.brianm998.keylapse.engine.RawEngine, edge: Int, controls: List<ControlSpec>, failures: MutableList<String>,
    ): Row {
        val label = spec.label
        val startStatus = status() as? PreviewStatus.Ready
        viewer.statuses = statuses()
        app.beginGesture()
        viewer.beginDrag()
        val live = checkNotNull(viewer.live) { "the drag did not begin" }
        val emissions = Collections.synchronizedList(ArrayList<Emission>())
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try {
            scope.launch {
                var last: Argb? = null
                live.frame.collect { f ->
                    val p = f.picture
                    if (p != null && p !== last) { last = p; emissions += Emission(System.nanoTime(), p) }
                }
            }
            // As in the app, the first steps wait until the picture the drag starts from is decoded.
            withTimeout(PICTURE_SECONDS * 1000) { while (live.frame.value.picture == null) delay(5) }

            val from = spec.default
            val span = if (spec.shared == SharedControl.EXPOSURE) 1.0 else 0.25 * (spec.max - spec.min)
            val to = if (from + span <= spec.max) from + span else from - span
            val steps = ArrayList<Step>()
            val begin = System.nanoTime()
            for (i in 1..STEPS) {
                val value = from + (to - from) * i / STEPS
                val t0 = System.nanoTime()
                val project = app.sequence.value!!.project
                val result = app.execute(ControlsModel(project, controls, CURRENT).setValue(spec, value))
                check(result !is EditResult.Rejected) { "the edit of ${spec.label} was refused" }
                val now = app.sequence.value!!.project
                val step = Step(PreviewJobs(now, controls).job(CURRENT), t0)
                steps += step
                viewer.dragTo(now)
                step.returned = System.nanoTime()
                val wait = STEP_NANOS - (System.nanoTime() - t0)
                if (wait > 0) delay(wait / 1_000_000, )
            }
            val end = System.nanoTime()

            // A proxy render must arrive during or soon after the drag.
            val renderDeadline = System.nanoTime() + RENDER_SECONDS * 1_000_000_000L
            fun renderSeen() = synchronized(emissions) { emissions.any { e -> e.at >= begin && steps.none { s -> e.at in s.start..(s.returned + SLACK_NANOS) } } }
            while (!renderSeen() && System.nanoTime() < renderDeadline) delay(20)
            val tRelease = System.nanoTime()
            app.endGesture()
            viewer.endDrag()

            // The final preview: the queue's picture for the settings after the drag.
            var newPicture: Double? = null
            var final: Double? = null
            val finalDeadline = tRelease + FINAL_SECONDS * 1_000_000_000L
            while (final == null && System.nanoTime() < finalDeadline) {
                val s = status() as? PreviewStatus.Ready
                if (s != null && s.file != startStatus?.file) {
                    if (newPicture == null) newPicture = (System.nanoTime() - tRelease) / 1e6
                    if (!s.fullComing) final = (System.nanoTime() - tRelease) / 1e6
                }
                if (final == null) delay(5)
            }

            // Which pictures came from steps and which from renders.
            val shown = synchronized(emissions) { emissions.toList() }
            for (e in shown) if (steps.any { s -> e.at in s.start..(s.returned + SLACK_NANOS) }) e.source = Source.ESTIMATE
            val renders = shown.filter { it.source == Source.PROXY && it.at >= begin }
            val estimates = shown.count { it.source == Source.ESTIMATE && it.at >= begin }

            // Time from each step to the first picture that is new after it began.
            var unanswered = 0
            val latencies = ArrayList<Double>()
            for (s in steps) {
                val e = shown.firstOrNull { it.at >= s.start }
                if (e == null) unanswered++ else latencies += (e.at - s.start) / 1e6
            }
            val firstRender = renders.firstOrNull()?.let { (it.at - begin) / 1e6 }

            if (renders.isEmpty()) failures += "$engineId $label: no picture rendered from a proxy arrived during the drag"
            if (final == null) failures += "$engineId $label: no real picture arrived after the release"

            // Errors against a real render of the original, at some of the steps: the picture shown just before the next step.
            val errors = HashMap<Source, MutableList<Double>>()
            val sample = (1..SAMPLES).map { (it * steps.size / SAMPLES - 1).coerceIn(0, steps.size - 1) }.distinct()
            for (i in sample) {
                val step = steps[i]
                val until = if (i + 1 < steps.size) steps[i + 1].start else end
                val seen = shown.lastOrNull { it.at <= until } ?: continue
                val reference = referenceRender(engine, step, edge)
                errors.getOrPut(seen.source) { ArrayList() } += meanError(seen.picture, reference)
            }
            return Row(
                engineId, label, steps.size, unanswered, latencies, firstRender, newPicture, final, estimates, renders.size, errors,
                if (estimates == 0) "no estimate for this control" else "",
            )
        } finally {
            scope.cancel()
            // The drag ends whatever happened above, so the queues are not left paused.
            runCatching { app.endGesture(); viewer.endDrag() }
        }
    }

    /** A real render of the original raw at the step's settings, at the size the app shows. */
    private suspend fun referenceRender(engine: io.github.brianm998.keylapse.engine.RawEngine, step: Step, edge: Int): Argb {
        var file: Path? = null
        engine.renderPreviews(listOf(step.job), edge).collect { r ->
            when (r) {
                is FrameResult.Ok -> file = r.file
                is FrameResult.Failed -> error("the reference render failed: ${r.reason}")
            }
        }
        val made = checkNotNull(file) { "the reference render made no picture" }
        return withContext(Dispatchers.Default) { LiveImages.decode(made) }
    }

    private fun meanError(a: Argb, b: Argb): Double {
        val w = minOf(a.width, b.width)
        val h = minOf(a.height, b.height)
        val x = scaled(a, w, h)
        val y = scaled(b, w, h)
        var sum = 0.0
        for (i in x.pixels.indices) {
            val p = x.pixels[i]
            val q = y.pixels[i]
            sum += Math.abs(((p shr 16) and 255) - ((q shr 16) and 255)) + Math.abs(((p shr 8) and 255) - ((q shr 8) and 255)) + Math.abs((p and 255) - (q and 255))
        }
        return sum / (3.0 * x.pixels.size)
    }

    /** Box-filter scaling to [w] x [h]; a picture already that size is returned as it is. */
    private fun scaled(p: Argb, w: Int, h: Int): Argb {
        if (p.width == w && p.height == h) return p
        val out = IntArray(w * h)
        for (y in 0 until h) {
            val y0 = y * p.height / h
            val y1 = maxOf(y0 + 1, (y + 1) * p.height / h)
            for (x in 0 until w) {
                val x0 = x * p.width / w
                val x1 = maxOf(x0 + 1, (x + 1) * p.width / w)
                var r = 0L; var g = 0L; var b = 0L
                for (yy in y0 until y1) for (xx in x0 until x1) {
                    val c = p.pixels[yy * p.width + xx]
                    r += (c shr 16) and 255; g += (c shr 8) and 255; b += c and 255
                }
                val n = ((y1 - y0) * (x1 - x0)).toLong()
                out[y * w + x] = (255 shl 24) or ((r / n).toInt() shl 16) or ((g / n).toInt() shl 8) or (b / n).toInt()
            }
        }
        return Argb(w, h, out)
    }

    private fun report(
        rows: List<Row>, versions: Map<String, String>, failures: List<String>, real: Wiring, found: Map<Tool, ToolResult.Found>, sourceSame: Boolean,
    ): String {
        val out = StringBuilder()
        fun ms(v: Double?) = v?.let { "%.1f".format(it) } ?: "n/a"
        out.appendLine("# Slider drags with the real engines")
        out.appendLine()
        out.appendLine("Run: ${java.time.LocalDate.now()}, $FRAMES frames (copies of consecutive photos from the test sequence), machine: ${machine()}")
        out.appendLine("Engines: ${versions.entries.joinToString("; ") { "${it.key} ${it.value}" }}; Adobe DNG Converter ${real.proxyConverter?.version ?: "unknown"} (builds the proxies); " +
            found.values.sortedBy { it.tool.id }.joinToString("; ") { "${it.tool.id} ${it.version}" })
        out.appendLine()
        out.appendLine(
            "Evidence: [TESTED] for the engines, versions and machine above only, offscreen, with one frame dragged in $STEPS steps about 16 ms apart, " +
                "and the machine as busy as it was. Smoothness on screen: [UNTESTED] until the owner has measured it with the debug setting " +
                "\"Log slider drag times\" (Settings, Debug behaviours).",
        )
        out.appendLine()
        out.appendLine("Targets [DESIGN]: under $TARGET_MS ms for each slider step (90th percentile), and a mean error under $TARGET_ERROR of 255 between the picture shown and a real render at the same settings.")
        out.appendLine()
        out.appendLine("## Speed")
        out.appendLine()
        out.appendLine("Step to picture: from the start of a step (the edit) to the first new picture on the viewer. First real picture: from the first step to the first picture made by a real render of the proxy. Release to final: from the release to the queue's finished preview for the new settings (to a new picture / to the full one).")
        out.appendLine()
        out.appendLine("| engine | control | steps | no picture | median ms | 90th ms | longest ms | first real picture ms | release to final ms | target |")
        out.appendLine("|---|---|---|---|---|---|---|---|---|---|")
        for (r in rows) {
            val met = r.p90()?.let { if (it < TARGET_MS) "met" else "MISSED" } ?: "not measured"
            out.appendLine("| ${r.engine} | ${r.control} | ${r.steps} | ${r.unanswered} | ${ms(r.median())} | ${ms(r.p90())} | ${ms(r.longest())} | ${ms(r.firstRenderMs)} | ${ms(r.toNewPictureMs)} / ${ms(r.toFinalMs)} | $met |")
        }
        out.appendLine()
        out.appendLine("## What the pictures were made from, and their error")
        out.appendLine()
        out.appendLine("Pictures counted from the first step. Ladder: not built yet, so none. Error: mean absolute difference of 255 over red, green and blue, of the picture shown just before the next step against a real render of the original at the step's settings (at most $SAMPLES steps per control).")
        out.appendLine()
        out.appendLine("| engine | control | estimates | proxy renders | ladder | error of estimates | error of proxy renders | mean error | target |")
        out.appendLine("|---|---|---|---|---|---|---|---|---|")
        for (r in rows) {
            fun err(s: Source) = r.errors[s]?.takeIf { it.isNotEmpty() }?.average()
            val met = r.meanError()?.let { if (it < TARGET_ERROR) "met" else "MISSED" } ?: "not measured"
            out.appendLine("| ${r.engine} | ${r.control} | ${r.estimates} | ${r.renders} | 0 | ${ms(err(Source.ESTIMATE))} | ${ms(err(Source.PROXY))} | ${ms(r.meanError())} | $met |")
        }
        out.appendLine()
        out.appendLine("## Source folder")
        out.appendLine("Names, sizes, modification times and SHA-256 checksums ${if (sourceSame) "identical before and after" else "CHANGED"}.")
        out.appendLine()
        out.appendLine("## Result")
        if (failures.isEmpty()) out.appendLine("All checks passed: proxies were used, proxy renders arrived and a real picture followed every release. The targets are reported above and do not fail the check yet.")
        else failures.forEach { out.appendLine("- FAILED: $it") }
        return out.toString()
    }

    private companion object {
        const val FRAMES = 4
        const val CURRENT = 1
        const val UNCLIPPED = 120
        const val STEPS = 30
        const val STEP_NANOS = 16_000_000L
        const val SLACK_NANOS = 2_000_000L
        const val SAMPLES = 5
        const val TARGET_MS = 16.0
        const val TARGET_ERROR = 2.0
        const val PROXY_MINUTES = 30L
        const val PICTURE_SECONDS = 180L
        const val RENDER_SECONDS = 60L
        const val FINAL_SECONDS = 180L
        val EXTRA_CONTROLS = listOf("contrast", "vibrance", "saturation")
    }
}
