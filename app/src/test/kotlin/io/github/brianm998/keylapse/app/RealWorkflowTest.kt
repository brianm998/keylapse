@file:OptIn(
    kotlin.io.path.ExperimentalPathApi::class,
    androidx.compose.ui.ExperimentalComposeUiApi::class,
    androidx.compose.ui.InternalComposeUiApi::class,
)

package io.github.brianm998.keylapse.app

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Density
import io.github.brianm998.keylapse.app.playback.Picture
import io.github.brianm998.keylapse.app.playback.edge
import io.github.brianm998.keylapse.app.playback.plainSlot
import io.github.brianm998.keylapse.app.state.AppState
import io.github.brianm998.keylapse.app.state.EditCommand
import io.github.brianm998.keylapse.app.state.EditResult
import io.github.brianm998.keylapse.app.state.EngineController
import io.github.brianm998.keylapse.app.state.ExportController
import io.github.brianm998.keylapse.app.state.ExportRun
import io.github.brianm998.keylapse.app.state.PlaybackState
import io.github.brianm998.keylapse.app.state.PreviewEstimate
import io.github.brianm998.keylapse.app.state.PreviewReadiness
import io.github.brianm998.keylapse.app.state.SequenceSteps
import io.github.brianm998.keylapse.app.state.SequencePreviewState
import io.github.brianm998.keylapse.app.state.Session
import io.github.brianm998.keylapse.app.state.Step
import io.github.brianm998.keylapse.app.state.StepKind
import io.github.brianm998.keylapse.app.state.StepState
import io.github.brianm998.keylapse.app.state.deflickerEngine
import io.github.brianm998.keylapse.app.state.keyframeFrames
import io.github.brianm998.keylapse.app.thumbs.SequencePreviews
import io.github.brianm998.keylapse.app.thumbs.previewJobs
import io.github.brianm998.keylapse.app.thumbs.runPreviews
import io.github.brianm998.keylapse.app.ui.export.ExportPreset
import io.github.brianm998.keylapse.app.ui.export.WidthChoice
import io.github.brianm998.keylapse.app.ui.frame.Preview
import io.github.brianm998.keylapse.app.ui.frame.Viewer
import io.github.brianm998.keylapse.app.playback.Viewport
import io.github.brianm998.keylapse.core.ControlKey
import io.github.brianm998.keylapse.core.DeflickerLayer
import io.github.brianm998.keylapse.core.deflicker.FlickerSummary
import io.github.brianm998.keylapse.core.SettingValue
import io.github.brianm998.keylapse.engine.ControlSpec
import io.github.brianm998.keylapse.engine.FrameJob
import io.github.brianm998.keylapse.engine.FrameResult
import io.github.brianm998.keylapse.engine.PhotoFormat
import io.github.brianm998.keylapse.engine.RawEngine
import io.github.brianm998.keylapse.engine.SharedControl
import io.github.brianm998.keylapse.engine.TiffInfo
import io.github.brianm998.keylapse.engine.TiffReader
import io.github.brianm998.keylapse.platform.Tool
import io.github.brianm998.keylapse.platform.ToolResult
import io.github.brianm998.keylapse.process.JobLog
import io.github.brianm998.keylapse.project.Project
import io.github.brianm998.keylapse.project.ProjectFile
import io.github.brianm998.keylapse.render.preview.PreviewStatus
import io.github.brianm998.keylapse.verify.EngineKind
import io.github.brianm998.keylapse.verify.VerificationStore
import io.github.brianm998.keylapse.video.FrameRate
import io.github.brianm998.keylapse.video.Prober
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Tag
import java.lang.management.ManagementFactory
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.util.Collections
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.io.path.deleteRecursively
import kotlin.io.path.extension
import kotlin.io.path.isRegularFile
import kotlin.test.Test
import kotlin.test.assertNotNull

/**
 * Edit, preview, deflicker, preview and export on a whole real sequence, with measured times (task 5034,
 * docs/results/whole-workflow.md).
 *
 * Opt-in, tag `workflow-real`, left out of `test`; run it with `scripts/real-checks.sh --workflow` (Gradle task
 * `workflowReal`). It is skipped unless `KEYLAPSE_TEST_SEQUENCE` (or the one line in `~/.config/keylapse/test-sequence`)
 * names a folder of raws, and RawTherapee-independent tools are installed: ExifTool, FFmpeg, FFprobe and Adobe DNG
 * Converter. It uses the real [AppState], [Session], [EngineController] and [SequencePreviews] with Adobe through DNG
 * Converter's 8-bit route. It never starts Photoshop and never opens a window: the playback is driven against an
 * offscreen scene.
 *
 * The source folder is only read: its names, sizes and modification times are compared before and after. The working
 * folder, project, caches and exports go to a temporary folder (`KEYLAPSE_WORKFLOW_TEMP` names the folder it is made
 * in) and are deleted at the end. The report (`keylapse.real.workflow`) names no path and holds no photo metadata.
 * The test records everything first and fails afterwards, so a missed limit is in the report with its numbers.
 *
 * `KEYLAPSE_WORKFLOW_FRAMES=n` is for trying the test out only: the first n raws are copied and opened instead of
 * the folder, and the report says so. A run for the results uses every frame.
 */
@Tag("workflow-real")
class RealWorkflowTest {
    private val adobe = EngineKind.ADOBE.id
    private val rawExtensions = setOf("arw", "nef", "cr2", "cr3", "raf", "dng", "rw2", "orf")

    private fun raws(folder: Path): List<Path> = Files.list(folder).use { s ->
        s.filter { it.isRegularFile() && it.extension.lowercase() in rawExtensions }.sorted().toList()
    }

    /** Names, sizes and modification times of everything under [folder]. */
    private fun snapshot(folder: Path): List<String> = Files.walk(folder).use { s ->
        s.sorted().toList().map { p ->
            val a = Files.readAttributes(p, BasicFileAttributes::class.java)
            "${folder.relativize(p).joinToString("/")}|${a.size()}|${a.lastModifiedTime().toMillis()}"
        }
    }

    private fun exec(vararg command: String, minutes: Long = 2): String {
        val log = Files.createTempFile("keylapse-workflow-cmd", ".log")
        try {
            val p = ProcessBuilder(command.toList()).redirectErrorStream(true).redirectOutput(log.toFile()).start()
            check(p.waitFor(minutes, TimeUnit.MINUTES)) { "timed out: ${Path.of(command.first()).fileName}" }
            return Files.readString(log, Charsets.ISO_8859_1)
        } finally {
            Files.deleteIfExists(log)
        }
    }

    private fun machine(): String {
        val cpu = if (System.getProperty("os.name").startsWith("Mac")) {
            runCatching { exec("/usr/sbin/sysctl", "-n", "machdep.cpu.brand_string").trim() }.getOrDefault("unknown")
        } else "n/a"
        return "${System.getProperty("os.name")} ${System.getProperty("os.version")} ${System.getProperty("os.arch")}, $cpu, " +
            "${Runtime.getRuntime().availableProcessors()} cores, JDK ${System.getProperty("java.version")}"
    }

    private fun sequenceFolder(): Path? {
        val fromEnv = System.getenv("KEYLAPSE_TEST_SEQUENCE")?.takeIf { it.isNotBlank() }
        val fromFile = Path.of(System.getProperty("user.home"), ".config", "keylapse", "test-sequence").takeIf { Files.isRegularFile(it) }
            ?.let { runCatching { Files.readAllLines(it).firstOrNull()?.trim() }.getOrNull() }?.takeIf { it.isNotEmpty() }
        return (fromEnv ?: fromFile)?.let { Path.of(it) }
    }

    private fun dirSize(folder: Path): Long = runCatching {
        Files.walk(folder).use { s -> s.filter { Files.isRegularFile(it) }.mapToLong { runCatching { Files.size(it) }.getOrDefault(0L) }.sum() }
    }.getOrDefault(0L)

    /** Resident memory of this process and its children, in KiB; null where `ps` is not there. */
    private fun rssKb(): Long? {
        if (!System.getProperty("os.name").let { it.startsWith("Mac") || it.startsWith("Linux") }) return null
        val me = ProcessHandle.current()
        val pids = (listOf(me.pid()) + me.descendants().map { it.pid() }.toList()).joinToString(",")
        return runCatching { exec("/bin/ps", "-o", "rss=", "-p", pids).lines().mapNotNull { it.trim().toLongOrNull() }.sum() }.getOrNull()
    }

    /** One run of renders a frame got from the preview engine. */
    private class Render(val phase: String, val purpose: String, val frame: Int, val values: Map<*, *>)

    /** One full-size engine call; [seconds] is its wall time. */
    private class Lap(val name: String, val seconds: Double)

    private class Crossing(val percent: Int, val atNs: Long, val ready: Int, val stepsLeft: Long?, val waitingLeft: Long?)

    /** The wait for the pictures of one project: when it started, each quarter and when it ended. */
    private class WaitLog(val label: String, val startNs: Long, val plain: Boolean) {
        var firstReady: Int? = null
        var total = 0
        val crossings = ArrayList<Crossing>()
        var doneNs: Long? = null
        val finished = CompletableDeferred<Unit>()
    }

    private class PlayResult(
        val label: String, val frames: Int, val dropped: Long, val seconds: Double, val presentMeanMs: Double, val presentMaxMs: Double,
        val failedFrames: List<Int>, val reached: Int,
    ) {
        val percent get() = if (frames == 0) 0.0 else dropped * 100.0 / frames
    }

    private class StepNote(val after: String, val steps: List<Step>, val problems: List<String>)

    @Test fun `edit preview deflicker preview and export on a whole real sequence`() = runBlocking {
        val folder = sequenceFolder()
        assumeTrue(folder != null && Files.isDirectory(folder), "KEYLAPSE_TEST_SEQUENCE is not set to a folder")
        val all = raws(folder!!)
        assumeTrue(all.size >= 8, "the sequence has fewer than 8 raw files")
        val parent = System.getenv("KEYLAPSE_WORKFLOW_TEMP")?.takeIf { it.isNotBlank() }?.let { Path.of(it) }
        val temp = if (parent != null) Files.createTempDirectory(parent, "keylapse-workflow-real") else Files.createTempDirectory("keylapse-workflow-real")
        val real = realWiring()
        val found = real.tools.filterIsInstance<ToolResult.Found>().associateBy { it.tool }
        try {
            for (t in listOf(Tool.EXIFTOOL, Tool.FFMPEG, Tool.FFPROBE)) assumeTrue(t in found, "${t.id} is not installed")
            val installed = real.facts(VerificationStore(temp.resolve("facts")))
            assumeTrue(installed.dngConverterInstalled, "Adobe DNG Converter is not installed")
            execute(folder, all, temp, real, found)
        } finally {
            runCatching { temp.deleteRecursively() }
        }
    }

    private suspend fun execute(folder: Path, all: List<Path>, temp: Path, real: Wiring, found: Map<Tool, ToolResult.Found>) {
        val probe = found.getValue(Tool.FFPROBE).path.toString()
        val limit = System.getenv("KEYLAPSE_WORKFLOW_FRAMES")?.toIntOrNull()?.takeIf { it in 8 until all.size }
        val failures = ArrayList<String>()
        val missed = ArrayList<String>()
        fun check(ok: Boolean, what: String) { if (!ok) failures += what }
        val times = LinkedHashMap<String, Double>()
        var mark = System.nanoTime()
        fun lap(name: String) { val now = System.nanoTime(); times[name] = (now - mark) / 1e9; mark = now }
        val t0 = System.nanoTime()
        fun since(ns: Long) = (System.nanoTime() - ns) / 1e9

        // ---- the folder the app opens: the source folder itself, or (trial runs) a copy of its first photos ----
        val opened: Path = if (limit == null) folder else {
            val copy = Files.createDirectories(temp.resolve("sequence"))
            for (raw in all.take(limit)) Files.copy(raw, copy.resolve(raw.fileName.toString()))
            copy
        }
        val sourceBefore = snapshot(folder)
        val openedBefore = if (limit == null) sourceBefore else snapshot(opened)
        val freeAtStart = Files.getFileStore(temp).usableSpace

        // ---- sampling of memory and disk in the background ----
        val peakRss = java.util.concurrent.atomic.AtomicLong(0)
        val peakHeap = java.util.concurrent.atomic.AtomicLong(0)
        val peakDisk = java.util.concurrent.atomic.AtomicLong(0)
        val sampler = Thread {
            var round = 0
            while (!Thread.currentThread().isInterrupted) {
                try {
                    peakHeap.accumulateAndGet(ManagementFactory.getMemoryMXBean().heapMemoryUsage.used) { a, b -> maxOf(a, b) }
                    rssKb()?.let { kb -> peakRss.accumulateAndGet(kb) { a, b -> maxOf(a, b) } }
                    if (round % 6 == 0) peakDisk.accumulateAndGet(dirSize(temp)) { a, b -> maxOf(a, b) }
                    round++
                    Thread.sleep(10_000)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }.also { it.isDaemon = true; it.start() }

        // ---- real engines and encoder; the user's own settings, projects and caches are never read or written ----
        var phase = "import"
        val renders = Collections.synchronizedList(ArrayList<Render>())
        val finalsDone = java.util.concurrent.atomic.AtomicInteger(0)
        var firstFinal: TiffInfo? = null
        val wiring = Wiring(
            metadata = real.metadata,
            cameraColourSource = real.cameraColourSource,
            facts = { store -> real.facts(store).copy(photoshopInstalled = false, photoshopWorking = false) },
            engineFor = { option, dir ->
                val inner = real.engineFor(option, dir)
                val purpose = when {
                    "deflicker-engine" in dir.joinToString("/") -> "deflicker"
                    "preview-engine" in dir.joinToString("/") -> "preview"
                    else -> "other"
                }
                object : RawEngine by inner {
                    override suspend fun renderPreviews(jobs: List<FrameJob>, longEdge: Int): Flow<FrameResult> {
                        val byFrame = jobs.associateBy { it.index }
                        val now = phase
                        return inner.renderPreviews(jobs, longEdge).onEach { r ->
                            if (r is FrameResult.Ok) byFrame[r.index]?.let { renders += Render(now, purpose, r.index, it.settings) }
                        }
                    }

                    override suspend fun renderFinals(jobs: List<FrameJob>, format: PhotoFormat): Flow<FrameResult> =
                        inner.renderFinals(jobs, format).onEach { r ->
                            if (r is FrameResult.Ok) {
                                finalsDone.incrementAndGet()
                                if (firstFinal == null) firstFinal = runCatching { TiffReader.readInfo(r.file) }.getOrNull()
                            }
                        }
                }
            },
            verificationFolder = temp.resolve("verification"),
            workBase = temp.resolve("work"),
            recentFile = temp.resolve("recent.txt"),
            projectBase = temp.resolve("projects"),
            toolProblems = real.toolProblems,
            verifier = real.verifier,
            encoder = real.encoder,
            disk = real.disk,
            tools = real.tools,
            proxyConverter = null,
            proxyReason = "Proxies are not used in this check, so every preview is rendered from the raw photo",
        )

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val report = StringBuilder()
        try {
            val app = AppState(scope)
            val engines = EngineController(scope, wiring, app)
            val session = Session(scope, wiring, app, engines)
            val export = ExportController(scope, session, Dispatchers.IO, home = temp.resolve("home"))
            var previews: SequencePreviews? = null

            // ---- what the Steps list shows, derived as the group derives it, with its own time estimate ----
            val estimate = PreviewEstimate()
            val stepsLeft = AtomicReference<Long?>(null)
            val stepNotes = ArrayList<StepNote>()
            val seenWorking = java.util.TreeSet<String>()
            fun stepsNow(): List<Step> {
                val project = app.sequence.value!!.project
                val id = project.engine.id
                return SequenceSteps.derive(project, previews?.progress?.value?.get(id), app.deflicker.controls.value, export.records.value[id], export.run.value, stepsLeft.get())
            }
            fun noteSteps(after: String, expect: Map<StepKind, Pair<StepState, String?>>) {
                val steps = stepsNow()
                val problems = ArrayList<String>()
                for ((kind, want) in expect) {
                    val step = steps.first { it.kind == kind }
                    if (step.state != want.first) problems += "${kind.title} is '${step.state.word}', expected '${want.first.word}'"
                    else if (want.second != null && !step.text.startsWith(want.second!!)) problems += "${kind.title} says '${step.text}', expected it to start with '${want.second}'"
                }
                stepNotes += StepNote(after, steps, problems)
                problems.forEach { failures += "Steps after $after: $it" }
            }
            val working = scope.launch {
                while (true) {
                    delay(1_000)
                    val seq = app.sequence.value ?: continue
                    runCatching { stepsNow() }.getOrNull()?.filter { it.state == StepState.Working }?.forEach {
                        seenWorking += "${it.kind.title}: ${it.text.replace(Regex("[0-9]+"), "n")}"
                    }
                    if (seq.project.frames.isEmpty()) continue
                }
            }

            // ---- open ----
            engines.choose(EngineKind.ADOBE)
            session.importFolder(opened).join()
            val open = assertNotNull(app.sequence.value, "the folder was not opened: ${session.importState.value}")
            val n = open.project.frames.size
            check(open.project.engine.id == adobe, "Adobe is not the active engine after the import")
            check(n == (limit ?: all.size), "the project has $n frames, the folder has ${limit ?: all.size} raw files")
            lap("import")
            noteSteps(
                "the import",
                mapOf(
                    StepKind.Keyframes to (StepState.NotStarted to "None set"), StepKind.Preview to (StepState.Working to null),
                    StepKind.Deflicker to (StepState.NotStarted to "Not run"), StepKind.Export to (StepState.NotStarted to "Not exported"),
                ),
            )

            // ---- keyframes: exposure and temperature, at least four each ----
            val controls = engines.controls()
            fun spec(s: SharedControl) = controls.first { it.shared == s }
            fun keyOf(c: ControlSpec) = ControlKey(c.cliName, c.interpolation, SettingValue.Numeric(c.default))
            val exposure = spec(SharedControl.EXPOSURE)
            val temperature = spec(SharedControl.TEMPERATURE)
            val frames = listOf(1, n / 3, 2 * n / 3, n).distinct()
            val exposureValues = listOf(0.0, 0.5, -0.3, 0.3)
            val temperatureValues = listOf(0.0, 400.0, -300.0, 200.0)
            fun edit(c: EditCommand) = check(app.execute(c) !is EditResult.Rejected, "the edit '${c.name}' was refused")
            frames.forEachIndexed { i, frame ->
                edit(EditCommand.AddKeyframe(keyOf(exposure), frame, SettingValue.Numeric(exposureValues[i].coerceIn(exposure.min, exposure.max))))
                edit(EditCommand.AddKeyframe(keyOf(temperature), frame, SettingValue.Numeric((temperature.default + temperatureValues[i]).coerceIn(temperature.min, temperature.max))))
            }
            val keyframed = app.sequence.value!!.project
            val keyframeFrames = keyframeFrames(keyframed.keyframes)
            check(keyframeFrames.size >= 4, "fewer than four keyframes: $keyframeFrames")
            lap("set the keyframes")
            noteSteps("the keyframes", mapOf(StepKind.Keyframes to (StepState.Done to "${keyframeFrames.size} set"), StepKind.Deflicker to (StepState.NotStarted to "Not run")))

            // ---- the preview owner of the open sequence, as the Frame view starts it ----
            val waits = ArrayList<WaitLog>()
            val currentWait = AtomicReference<WaitLog?>(null)
            fun beginWait(label: String, plain: Boolean): WaitLog = WaitLog(label, System.nanoTime(), plain).also { waits += it; currentWait.set(it) }
            fun observe(r: PreviewReadiness) {
                val w = currentWait.get() ?: return
                val current = app.sequence.value?.project ?: return
                if (w.doneNs != null || r.project != current || r.uncorrected != w.plain) return
                val total = current.frames.size
                val first = w.firstReady ?: r.ready.also { w.firstReady = it; w.total = total }
                val todo = total - first
                val now = System.nanoTime()
                if (todo > 0) for (percent in listOf(25, 50, 75)) {
                    if (w.crossings.none { it.percent == percent } && (r.ready - first) * 100 >= percent * todo) {
                        val state = app.sequencePreview.state.value
                        w.crossings += Crossing(percent, now, r.ready, stepsLeft.get(), (state as? SequencePreviewState.Waiting)?.secondsLeft)
                    }
                }
                if (r.finished) { w.doneNs = now; w.finished.complete(Unit) }
            }
            val ready = CompletableDeferred<SequencePreviews>()
            beginWait("first previews, every frame", plain = false)
            phase = "initial"
            val owner = scope.launch { session.runPreviews(app.sequence.value!!) { ready.complete(it) } }
            val pv = withTimeout(120_000) { ready.await() }
            previews = pv
            pv.setViewer(Viewport(1, null, emptyList()))
            pv.setView(1, emptySet())
            scope.launch {
                combine(pv.progress, pv.held) { p, h -> p[adobe] to h }.collect { (p, h) ->
                    if (p != null) {
                        estimate.observe(System.currentTimeMillis(), p.ready, p.waiting, h)
                        stepsLeft.set(estimate.secondsLeft((n - p.ready - p.failed).coerceAtLeast(0), h))
                    }
                }
            }
            scope.launch { pv.readiness.collect { observe(it) } }

            // ---- the Frame view's viewer and an offscreen scene, for the playback ----
            val viewer = Viewer(app, n, scope)
            viewer.wanted = adobe
            viewer.beginEngine(adobe)
            val ringWorker = scope.launch { viewer.ring.run(keyframed.edge) }
            var shown by mutableStateOf(Picture(null, null))
            val scene = ImageComposeScene(1280, 720, Density(1f)) { Preview(shown, viewer.zoom, Modifier.fillMaxSize()) }

            suspend fun until(what: String, minutes: Long, check: () -> Boolean) {
                try {
                    withTimeout(minutes * 60_000) { while (!check()) delay(20) }
                } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
                    error("Timed out waiting for $what")
                }
            }

            fun window(current: Int): Map<Int, PreviewStatus?> {
                val w = LinkedHashMap<Int, PreviewStatus?>()
                val slots = listOf(current) + (1..6).map { current + it }.filter { it <= n }
                if (viewer.plainShown) for (s in slots) w[viewer.ringSlot(adobe, plainSlot(s))] = viewer.plainStatuses[s]
                for (s in slots) w[viewer.ringSlot(adobe, s)] = viewer.statuses[s]
                return w
            }

            /**
             * Waits until [trigger]'s Preview Sequence (or Update and preview) plays, then plays it at 24 fps on a real
             * clock with a 60 Hz frame callback, reading the real cached pictures through the viewer's image ring and
             * drawing each new frame into the offscreen scene. Every frame that was not ready when it was due is dropped.
             */
            suspend fun play(label: String, plain: Boolean, waitMinutes: Long, trigger: () -> Unit): Pair<PlayResult, Map<String, Long>> {
                val marks = LinkedHashMap<String, Long>()
                val q = assertNotNull(pv.queuesOf(adobe), "no queues")
                trigger()
                val began = System.nanoTime()
                until("the preview sequence to start ($label)", waitMinutes) {
                    val s = app.sequencePreview.state.value
                    if (s is SequencePreviewState.Waiting && "waiting" !in marks) marks["waiting"] = System.nanoTime() - began
                    if (s is SequencePreviewState.Idle) error("Preview Sequence ended without playing ($label): ${s.message}")
                    s is SequencePreviewState.Playing || s is SequencePreviewState.Finished
                }
                marks["playing"] = System.nanoTime() - began
                withTimeout(30_000) { app.sequencePreview.starts.first() }
                viewer.deflickerOff = plain
                viewer.statuses = q.normal.statuses.value
                viewer.plainStatuses = q.uncorrected.statuses.value
                val failed = (if (plain) viewer.plainStatuses else viewer.statuses).filterValues { it is PreviewStatus.Failed }.keys.sorted()
                app.setCurrentFrame(1)
                viewer.ring.request(window(1))
                until("the first picture of $label", 1) { viewer.playbackPicture(1).mark == null }
                shown = viewer.playbackPicture(1)
                scene.render().close()
                val player = viewer.player
                player.playFromStart()
                val start = System.nanoTime()
                val period = 1_000_000_000L / 60
                var next = start
                var presentTotal = 0L
                var presentMax = 0L
                var presents = 0
                var reached = 1
                while (app.playback.value == PlaybackState.PLAYING) {
                    val now = System.nanoTime()
                    val before = app.currentFrame.value
                    player.tick(now) { viewer.playbackPicture(it).mark == null }
                    val after = app.currentFrame.value
                    if (after != before) {
                        reached++
                        viewer.ring.request(window(after))
                        val p0 = System.nanoTime()
                        shown = viewer.playbackPicture(after)
                        scene.render().close()
                        val cost = System.nanoTime() - p0
                        presentTotal += cost; presentMax = maxOf(presentMax, cost); presents++
                    }
                    next += period
                    val wait = next - System.nanoTime()
                    if (wait < -period) next = System.nanoTime() else if (wait > 0) delay(maxOf(1L, wait / 1_000_000))
                }
                val seconds = (System.nanoTime() - start) / 1e9
                val result = PlayResult(label, n, player.dropped, seconds, if (presents == 0) 0.0 else presentTotal / presents / 1e6, presentMax / 1e6, failed, reached)
                check(reached >= n - 1 || player.dropped > 0, "$label reached only $reached of $n frames without counting drops")
                return result to marks
            }

            // ---- step: Preview Sequence waits for all previews, then plays ----
            val initial = waits.first()
            phase = "initial"
            val (play1, marks1) = play("Preview Sequence, first playback", plain = false, waitMinutes = 240) { app.sequencePreview.request() }
            until("the end of the first playback", 2) { app.sequencePreview.state.value is SequencePreviewState.Finished }
            check(initial.finished.isCompleted, "the first previews were not all ready when Preview Sequence played")
            check(pv.failures.value.isEmpty(), "the engine could not make previews: ${pv.failures.value}")
            lap("all previews and Preview Sequence (wait and playback)")
            val expected0 = keyframed.previewJobs(controls).associate { it.index to it.settings }
            val initialRenders = synchronized(renders) { renders.filter { it.phase == "initial" && it.purpose == "preview" } }
            check(initialRenders.map { it.frame }.toSet().size == n, "the first previews rendered ${initialRenders.map { it.frame }.toSet().size} of $n frames")
            noteSteps("Preview Sequence", mapOf(StepKind.Preview to (StepState.Done to "All $n ready"), StepKind.Deflicker to (StepState.NotStarted to "Not run")))

            // ---- step: change one keyframe in the middle ----
            phase = "edit"
            val beforeEdit = app.sequence.value!!.project
            val middle = frames[1]
            val before = (beforeEdit.keyframes.byControl.getValue(keyOf(exposure).id).frames.first { it.frame == middle }.value as SettingValue.Numeric).value
            val plus = (before + 0.5).coerceIn(exposure.min, exposure.max)
            val changedValue = if (plus != before) plus else (before - 0.5).coerceIn(exposure.min, exposure.max)
            val editWait = beginWait("after changing one keyframe", plain = false)
            edit(EditCommand.ChangeKeyframe(keyOf(exposure).id, middle, SettingValue.Numeric(changedValue)))
            val edited = app.sequence.value!!.project
            val expectedEdit = edited.previewJobs(controls).associate { it.index to it.settings }
            val changedByEdit = (1..n).filter { expectedEdit[it] != expected0[it] }.toSet()
            noteSteps("the keyframe edit (at once)", mapOf(StepKind.Keyframes to (StepState.Done to "${keyframeFrames.size} set")))
            until("the previews after the edit", 120) { editWait.finished.isCompleted }
            lap("one keyframe changed and the previews made again")
            val editRenders = synchronized(renders) { renders.filter { it.phase == "edit" && it.purpose == "preview" } }
            val rerendered = editRenders.map { it.frame }.toSet()
            check(rerendered.all { it in changedByEdit }, "frames rendered again whose settings did not change: ${(rerendered - changedByEdit).sorted().take(20)}")
            check(changedByEdit.all { it in rerendered }, "frames whose settings changed and were not rendered again: ${(changedByEdit - rerendered).sorted().take(20)}")
            noteSteps("the keyframe edit and its previews", mapOf(StepKind.Preview to (StepState.Done to "All $n ready"), StepKind.Deflicker to (StepState.NotStarted to "Not run")))

            // ---- step: Update and preview ----
            phase = "update"
            var waitBegun = false
            val (play2, marks2) = play("Update and preview, playback", plain = false, waitMinutes = 240) {
                app.sequencePreview.updateAndPreview(session::deflickerEngine)
                scope.launch {
                    // The wait for the new pictures starts when the deflicker run has applied its result.
                    while (!waitBegun) {
                        if (app.sequencePreview.state.value is SequencePreviewState.Waiting) { waitBegun = true; beginWait("after Update and preview", plain = false) }
                        delay(5)
                    }
                }
            }
            until("the end of the second playback", 2) { app.sequencePreview.state.value is SequencePreviewState.Finished }
            lap("Update and preview (deflicker, the new previews, the playback)")
            val updated = app.sequence.value!!.project
            val analysis = updated.analysis
            check(analysis != null && analysis.state != io.github.brianm998.keylapse.core.deflicker.DeflickerState.STALE, "no current deflicker result after Update and preview: ${analysis?.state}")
            noteSteps(
                "Update and preview",
                mapOf(StepKind.Deflicker to (StepState.Done to null), StepKind.Preview to (StepState.Done to "All $n ready"), StepKind.Export to (StepState.NotStarted to "Not exported")),
            )
            val expectedUpdate = updated.previewJobs(controls).associate { it.index to it.settings }
            val changedByDeflicker = (1..n).filter { expectedUpdate[it] != expectedEdit[it] }.toSet()
            val updateRenders = synchronized(renders) { renders.filter { it.phase == "update" && it.purpose == "preview" } }
            val rerenderedUpdate = updateRenders.map { it.frame }.toSet()
            check(rerenderedUpdate.all { it in changedByDeflicker }, "after deflicker, frames rendered again whose settings did not change: ${(rerenderedUpdate - changedByDeflicker).sorted().take(20)}")
            check(changedByDeflicker.all { it in rerenderedUpdate }, "after deflicker, frames whose settings changed and were not rendered again: ${(changedByDeflicker - rerenderedUpdate).sorted().take(20)}")
            // Every picture played was made with the new correction: the last render of each frame has its settings.
            val lastValues = HashMap<Int, Map<*, *>>()
            synchronized(renders) { renders.filter { it.purpose == "preview" && it.phase != "plain" }.forEach { lastValues[it.frame] = it.values } }
            val stale = (1..n).filter { lastValues[it] != expectedUpdate[it] }
            check(stale.isEmpty(), "pictures played after Update and preview that were not made with the new settings: ${stale.take(20)} (${stale.size} frames)")

            // ---- step: play once more with the Deflicker switch off ----
            phase = "plain"
            app.setDeflickerShown(false)
            val plainExpected = updated.withDeflicker(DeflickerLayer(), updated.analysis).previewJobs(controls).associate { it.index to it.settings }
            val plainWait = beginWait("Deflicker switch off, uncorrected pictures", plain = true)
            val (play3, marks3) = play("Preview Sequence with the Deflicker switch off", plain = true, waitMinutes = 120) { app.sequencePreview.request() }
            until("the end of the third playback", 2) { app.sequencePreview.state.value is SequencePreviewState.Finished }
            lap("Preview Sequence with the Deflicker switch off (uncorrected previews, the playback)")
            val plainRenders = synchronized(renders) { renders.filter { it.phase == "plain" && it.purpose == "preview" } }
            val plainStale = plainRenders.groupBy { it.frame }.filter { (f, r) -> r.last().values != plainExpected[f] }.keys
            check(plainStale.isEmpty(), "uncorrected pictures not made without the offsets: ${plainStale.sorted().take(20)}")
            noteSteps("the playback with the switch off", mapOf(StepKind.Deflicker to (StepState.Done to null), StepKind.Preview to (StepState.Done to "All $n ready")))
            app.setDeflickerShown(true)
            viewer.deflickerOff = false

            // ---- step: export the whole sequence ----
            phase = "export"
            val out = Files.createDirectories(temp.resolve("out"))
            export.open()
            export.update { it.copy(preset = ExportPreset.EDITING, width = WidthChoice.Fixed(1920), rate = FrameRate(24), folder = out.toString(), fileName = "clip.mov") }
            val summary = export.summary.value
            check(summary.canStart, "the export cannot start: ${summary.problems}")
            val depthText = summary.bitDepthText
            check("8-bit" in depthText, "the export dialog does not call the finals 8-bit: '$depthText'")
            val exportStart = System.nanoTime()
            val job = export.start()
            check(job != null, "the export did not start")
            var exportStepSeen: Step? = null
            while (job != null && job.isActive) {
                delay(1_000)
                if (export.run.value is ExportRun.Running) exportStepSeen = stepsNow().first { it.kind == StepKind.Export }
            }
            job?.join()
            export.loadRecords()
            lap("export the whole sequence")
            val end = export.run.value
            check(end is ExportRun.Finished, "the export did not finish: $end")
            check(exportStepSeen?.state == StepState.Working, "the Export step was not 'in progress' while exporting: $exportStepSeen")
            noteSteps("the export", mapOf(StepKind.Export to (StepState.Done to "Exported"), StepKind.Deflicker to (StepState.Done to null), StepKind.Preview to (StepState.Done to "All $n ready")))

            // ---- the video ----
            val videoLine = checkVideo((end as? ExportRun.Finished)?.file, temp, probe, firstFinal, export.form.value.width, n, finalsDone.get(), depthText, failures)

            // ---- the source folder ----
            val sourceAfter = snapshot(folder)
            check(sourceBefore == sourceAfter, "the source folder changed")
            check(openedBefore == snapshot(opened), "the folder the app opened changed")
            val totalSeconds = since(t0)
            val peakDiskFinal = maxOf(peakDisk.get(), dirSize(temp))
            sampler.interrupt()
            working.cancel()
            ringWorker.cancel()
            owner.cancel()
            scene.close()

            writeReport(
                Gathered(
                    n, limit, found, real, updated, keyframeFrames, middle, before, changedValue, times, totalSeconds, marks2,
                    rerendered, editRenders.size, changedByEdit, rerenderedUpdate, updateRenders.size, changedByDeflicker, stale,
                    plainRenders.map { it.frame }.toSet().size, plainStale.size, listOf(play1, play2, play3), waits, stepNotes, seenWorking,
                    videoLine, depthText, peakHeap.get(), peakRss.get(), peakDiskFinal, freeAtStart, sourceBefore, sourceAfter,
                ),
                failures, missed, report,
            )
        } finally {
            sampler.interrupt()
            scope.cancel()
        }
    }

    /** Opens the exported video with ffprobe and checks its size, frame count and rate; returns the report line. */
    private suspend fun checkVideo(file: Path?, temp: Path, probe: String, tiff: TiffInfo?, width: WidthChoice, n: Int, finals: Int, depthText: String, failures: MutableList<String>): String {
        if (file == null) return "no video"
        fun check(ok: Boolean, what: String) { if (!ok) failures += what }
        val info = JobLog(temp.resolve("probe.log")).use { assertNotNull(Prober(probe).probe(file, true, it), "ffprobe could not open the video") }
        val size = tiff?.let { ExportPreset.EDITING.settings(it.width, width).outputSize(it.width, it.height) }
        check(size != null && info.width == size.width && info.height == size.height, "the video is ${info.width}x${info.height}, expected ${size?.width}x${size?.height}")
        check(info.decodedFrames == n, "the video has ${info.decodedFrames} frames, expected $n")
        check(info.frameRate == FrameRate(24), "the video rate is ${info.frameRate}")
        check(Files.size(file) > 0, "the video is empty")
        check(finals >= n, "only $finals finals were made for $n frames")
        return "${info.codecName} ${info.pixelFormat}, ${info.width}x${info.height}, ${info.frameRate}, ${info.decodedFrames} frames decoded, ${Files.size(file)} bytes, finals $finals (8-bit TIFFs through DNG Converter; the export dialog says '$depthText')"
    }

    /** Everything the report needs, gathered so the long test method stays small enough to compile. */
    private class Gathered(
        val n: Int, val limit: Int?, val found: Map<Tool, ToolResult.Found>, val real: Wiring, val updated: Project,
        val keyframeFrames: List<Int>, val middle: Int, val before: Double, val changedValue: Double, val times: Map<String, Double>,
        val totalSeconds: Double, val marks2: Map<String, Long>, val rerendered: Set<Int>, val editRenderCount: Int,
        val changedByEdit: Set<Int>, val rerenderedUpdate: Set<Int>, val updateRenderCount: Int, val changedByDeflicker: Set<Int>,
        val stale: List<Int>, val plainMade: Int, val plainStaleCount: Int, val plays: List<PlayResult>, val waits: List<WaitLog>,
        val stepNotes: List<StepNote>, val seenWorking: Set<String>, val videoLine: String, val depthText: String,
        val peakHeap: Long, val peakRss: Long, val peakDiskFinal: Long, val freeAtStart: Long, val sourceBefore: List<String>,
        val sourceAfter: List<String>,
    )

    /** Judges the limits, writes the report and raises the failures; a missed limit is recorded with its numbers, never loosened. */
    private fun writeReport(g: Gathered, failures: MutableList<String>, missed: MutableList<String>, report: StringBuilder): Unit = with(g) {
        val analysis = updated.analysis
            // ---- judge the limits; a missed one is recorded with its numbers and never loosened ----
            for (p in plays) if (p.percent > 1.0) missed += "${p.label}: ${p.dropped} of ${p.frames} frames dropped (%.2f%%), the limit is 1%%".format(p.percent)
            val judged = ArrayList<String>()
            for (w in waits) {
                val todo = w.total - (w.firstReady ?: w.total)
                val done = w.doneNs ?: continue
                if (todo < 100) { judged += "- ${w.label}: $todo frames to make, too few to judge (an estimate needs 5 frames and 3 s of rate)"; continue }
                for (c in w.crossings) {
                    val realLeft = (done - c.atNs) / 1e9
                    fun verdict(name: String, e: Long?): String {
                        if (e == null) { missed += "${w.label}: no $name at ${c.percent}% ($realLeft s left)"; return "none" }
                        val off = Math.abs(e - realLeft) / realLeft
                        if (off > 0.30) missed += "${w.label}: $name at ${c.percent}% said $e s, real time left ${"%.0f".format(realLeft)} s (${"%.0f".format(off * 100)}% off), the limit is 30%"
                        return "$e s (%.0f%% off)".format(off * 100)
                    }
                    val steps = verdict("Steps estimate", c.stepsLeft)
                    val waiting = if (w.label.startsWith("Deflicker switch") || w.label.startsWith("first") || w.label.startsWith("after Update")) verdict("Preview Sequence estimate", c.waitingLeft) else "n/a"
                    judged += "| ${w.label} | ${c.percent}% | ${c.ready} | ${"%.0f".format(realLeft)} s | $steps | $waiting |"
                }
            }
            failures += missed.map { "MISSED: $it" }

            // ---- the report, before any failure is raised ----
            report.appendLine("# Whole workflow on a real sequence${if (limit != null) " (TRIAL RUN, first $limit frames only: not a result)" else ""}")
            report.appendLine()
            report.appendLine("Run: ${java.time.LocalDate.now()}, $n frames${if (limit != null) " (a trial copy of the first photos)" else " (every frame of the test sequence)"}, machine: ${machine()}")
            val engineVersion = updated.engineRef(adobe).version
            report.appendLine("Engine: adobe $engineVersion, Adobe DNG Converter ${real.proxyConverter?.version ?: "(version as the project records it)"}; " +
                found.values.sortedBy { it.tool.id }.joinToString("; ") { "${it.tool.id} ${it.version}" })
            report.appendLine("Route: Adobe through DNG Converter's 8-bit route; Photoshop was not started. Proxies were not used: every preview was rendered from the raw photo. Finals are 8-bit.")
            report.appendLine("Evidence: [TESTED] on the machine and versions above for this sequence only. Photoshop finals and smooth playback on a real screen: [UNTESTED].")
            report.appendLine("Keyframes: ${keyframeFrames.size} at frames $keyframeFrames, exposure and temperature both changing; one exposure keyframe (frame $middle) changed from %.2f to %.2f.".format(before, changedValue))
            report.appendLine()
            report.appendLine("## Times (seconds)")
            times.forEach { (k, v) -> report.appendLine("- $k: %.0f".format(v)) }
            report.appendLine("- whole run: %.0f".format(totalSeconds))
            report.appendLine("- Update and preview, in parts: the deflicker run until the new previews began %.0f s, the new previews %.0f s, then the playback".format((marks2["waiting"] ?: 0) / 1e9, ((marks2["playing"] ?: 0) - (marks2["waiting"] ?: 0)) / 1e9))
            report.appendLine()
            report.appendLine("## Frames rendered again")
            report.appendLine("- After the keyframe edit: ${rerendered.size} frames rendered again ($editRenderCount renders), ${changedByEdit.size} frames whose settings changed; ${if (rerendered == changedByEdit) "the same frames" else "NOT the same frames"}.")
            report.appendLine("- After the deflicker run: ${rerenderedUpdate.size} frames rendered again ($updateRenderCount renders), ${changedByDeflicker.size} frames whose settings changed; ${if (rerenderedUpdate == changedByDeflicker) "the same frames" else "NOT the same frames"}.")
            report.appendLine("- Pictures of the playback after Update and preview not made with the final settings: ${stale.size}.")
            report.appendLine("- With the switch off: $plainMade uncorrected pictures made; ones made with offsets: $plainStaleCount.")
            report.appendLine()
            report.appendLine("## Playback at 24 fps (offscreen, real clock, 60 Hz frame callback, real cached pictures)")
            report.appendLine("This does not prove smoothness on a real screen: the scene is drawn offscreen by the CPU and nobody watched it **[UNTESTED on a real screen]**.")
            report.appendLine()
            report.appendLine("| playback | frames | dropped | dropped %% | seconds (ideal %.1f) | mean / max draw ms | frames without a picture |".format(n / 24.0))
            report.appendLine("|---|---|---|---|---|---|---|")
            for (p in plays) {
                report.appendLine("| ${p.label} | ${p.frames} | ${p.dropped} | %.2f | %.1f | %.1f / %.1f | ${p.failedFrames.size} |".format(p.percent, p.seconds, p.presentMeanMs, p.presentMaxMs))
            }
            report.appendLine()
            report.appendLine("## Deflicker")
            if (analysis == null) report.appendLine("- no result") else {
                val f: FlickerSummary? = analysis.flicker
                report.appendLine("- state ${analysis.state}, passes ${analysis.passes}, RMS ${analysis.rms?.let { "%.4f EV".format(it) } ?: "n/a"}, skipped frames ${analysis.skipped.size}${if (analysis.skipped.isNotEmpty()) " ${analysis.skipped.sorted().take(20)}" else ""}")
                report.appendLine("- offsets set on ${updated.deflicker.offsets.size} frames")
                if (f != null) {
                    report.appendLine("- flicker (RMS of the neighbour change, EV): before ${f.rmsBeforeEv?.let { "%.4f".format(it) } ?: "n/a"}, after ${f.rmsAfterEv?.let { "%.4f".format(it) } ?: "n/a"}; frames not checked ${f.notChecked}; still above ${f.limitEv} EV from a neighbour: ${f.stillJumping.size}")
                    report.appendLine("- worst region before: ${f.worstRegionBefore}; after: ${f.worstRegionAfter}")
                } else report.appendLine("- the result holds no flicker summary")
            }
            report.appendLine()
            report.appendLine("## Time estimates against the real time left")
            report.appendLine("The Steps estimate is [PreviewEstimate] fed as the Steps group feeds it; the Preview Sequence estimate is the one beside the bar. Quarters are of the frames that had to be made in that wait. Limit: within 30% of the real time left, from 25%.")
            report.appendLine()
            report.appendLine("| wait | at | ready | real time left | Steps estimate | Preview Sequence estimate |")
            report.appendLine("|---|---|---|---|---|---|")
            judged.filter { it.startsWith("|") }.forEach { report.appendLine(it) }
            judged.filter { it.startsWith("- ") }.forEach { report.appendLine(it) }
            report.appendLine()
            report.appendLine("## Steps after each step")
            for (s in stepNotes) {
                report.appendLine("- after ${s.after}: " + s.steps.joinToString("; ") { "${it.kind.title} ${it.state.symbol} ${it.state.word} (${it.text})" } + if (s.problems.isEmpty()) "" else " WRONG: ${s.problems}")
            }
            report.appendLine("- states seen while working: ${seenWorking.joinToString("; ")}")
            report.appendLine()
            report.appendLine("## Export")
            report.appendLine("- $videoLine")
            report.appendLine("- bit depth label in the export dialog: $depthText")
            report.appendLine()
            report.appendLine("## Memory and disk")
            report.appendLine("- peak heap in use of the test JVM: ${peakHeap / (1 shl 20)} MiB; peak resident memory of the JVM and its child processes (sampled every 10 s): ${peakRss.takeIf { it > 0 }?.let { "${it / 1024} MiB" } ?: "not measured on this system"}")
            report.appendLine("- peak disk use of the working folder, project and exports (sampled every minute and at the end): ${peakDiskFinal / (1 shl 20)} MiB; free on that volume at the start: ${freeAtStart / (1 shl 20)} MiB")
            report.appendLine()
            report.appendLine("## Source folder")
            report.appendLine("${sourceBefore.size} entries; names, sizes and modification times ${if (sourceBefore == sourceAfter) "identical before and after" else "CHANGED"}.")
            report.appendLine()
            report.appendLine("## Limits")
            if (missed.isEmpty()) report.appendLine("All limits of the task were met on this run.") else {
                report.appendLine("Limits missed (the limits were not loosened; each needs its own follow-up task):")
                missed.forEach { report.appendLine("- MISSED: $it") }
            }
            report.appendLine()
            report.appendLine("## Result")
            val other = failures.filterNot { it.startsWith("MISSED: ") }
            if (other.isEmpty()) report.appendLine(if (missed.isEmpty()) "All checks passed." else "All checks passed except the missed limits above.") else other.forEach { report.appendLine("- FAILED: $it") }
            val target = Path.of(System.getProperty("keylapse.real.workflow") ?: "build/whole-workflow.md")
            target.toAbsolutePath().parent?.let { Files.createDirectories(it) }
            Files.writeString(target, report.toString())
            println(report)
            if (failures.isNotEmpty()) error("Failed:\n" + failures.joinToString("\n") { "- $it" })
    }
}
