@file:OptIn(kotlin.io.path.ExperimentalPathApi::class)

package io.github.brianm998.keylapse.app

import io.github.brianm998.keylapse.app.playback.Viewport
import io.github.brianm998.keylapse.app.state.AppState
import io.github.brianm998.keylapse.app.state.EditCommand
import io.github.brianm998.keylapse.app.state.EditResult
import io.github.brianm998.keylapse.app.state.EngineController
import io.github.brianm998.keylapse.app.state.EngineResult
import io.github.brianm998.keylapse.app.state.ExportController
import io.github.brianm998.keylapse.app.state.ExportRun
import io.github.brianm998.keylapse.app.state.Session
import io.github.brianm998.keylapse.app.state.SwitchOutcome
import io.github.brianm998.keylapse.app.state.keyframeFrames
import io.github.brianm998.keylapse.app.thumbs.SequencePreviews
import io.github.brianm998.keylapse.app.thumbs.runPreviews
import io.github.brianm998.keylapse.app.ui.export.ExportPreset
import io.github.brianm998.keylapse.app.ui.export.WidthChoice
import io.github.brianm998.keylapse.core.ControlKey
import io.github.brianm998.keylapse.core.SettingValue
import io.github.brianm998.keylapse.engine.ControlSpec
import io.github.brianm998.keylapse.engine.FrameJob
import io.github.brianm998.keylapse.engine.FrameResult
import io.github.brianm998.keylapse.engine.PhotoFormat
import io.github.brianm998.keylapse.engine.RawEngine
import io.github.brianm998.keylapse.engine.SharedControl
import io.github.brianm998.keylapse.platform.Tool
import io.github.brianm998.keylapse.platform.ToolResult
import io.github.brianm998.keylapse.project.ProjectFile
import io.github.brianm998.keylapse.render.preview.PreviewStatus
import io.github.brianm998.keylapse.verify.EngineKind
import io.github.brianm998.keylapse.verify.VerificationStore
import io.github.brianm998.keylapse.video.FrameRate
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Tag
import java.nio.ByteBuffer
import java.nio.ByteOrder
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
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull

/**
 * Switching, comparing and exporting with two engines on real photos (docs/results/multiple-engines.md).
 *
 * Opt-in, tag `engines-real`, run with `scripts/real-checks.sh --engines`. It is skipped unless
 * `KEYLAPSE_TEST_SEQUENCE` names a folder with at least [FRAMES] raw files and RawTherapee, DNG Converter, ExifTool,
 * FFmpeg and FFprobe are installed. It uses RawTherapee and DNG Converter's 8-bit route and never starts Photoshop,
 * unless `KEYLAPSE_ENGINES_PHOTOSHOP=1` is set (`--engines --photoshop`, for the owner only: Photoshop then appears on
 * screen). No window is opened: the app's state classes are driven directly.
 *
 * The source folder is only read; the photos are copied to a temporary folder first. The exports and every working
 * file are deleted at the end. The report (`keylapse.real.engines`, default `build/multiple-engines.md`) names no path
 * and holds no photo metadata. The test records the results first and fails afterwards, so a failure is in the report.
 */
@Tag("engines-real")
class RealEngineSwitchTest {
    private val rt = EngineKind.RAWTHERAPEE.id
    private val adobe = EngineKind.ADOBE.id
    private val photoshop = System.getenv("KEYLAPSE_ENGINES_PHOTOSHOP") == "1"

    private val rawExtensions = setOf("arw", "nef", "cr2", "cr3", "raf", "dng", "rw2", "orf")

    private fun raws(folder: Path): List<Path> = Files.list(folder).use { s ->
        s.filter { it.isRegularFile() && it.extension.lowercase() in rawExtensions }.sorted().toList()
    }

    /** Names, sizes, modification times and SHA-256 checksums of everything under [folder]. */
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

    private fun exec(vararg command: String, minutes: Long = 10): String {
        val log = Files.createTempFile("keylapse-engines-cmd", ".log")
        try {
            val p = ProcessBuilder(command.toList()).redirectErrorStream(true).redirectOutput(log.toFile()).start()
            check(p.waitFor(minutes, TimeUnit.MINUTES)) { "timed out: ${Path.of(command.first()).fileName}" }
            val text = Files.readString(log, Charsets.ISO_8859_1)
            check(p.exitValue() == 0) { "${Path.of(command.first()).fileName} failed: ${text.takeLast(1500)}" }
            return text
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

    private class Means(val r: Double, val g: Double, val b: Double) {
        val luma get() = 0.2126 * r + 0.7152 * g + 0.0722 * b
    }

    private fun luma(m: DoubleArray) = Means(m[0], m[1], m[2]).luma

    private suspend fun until(what: String, minutes: Long, check: () -> Boolean) {
        try {
            withTimeout(minutes * 60_000) { while (!check()) delay(20) }
        } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
            error("Timed out waiting for $what")
        }
    }

    @Test fun `switching comparing and exporting with two engines on real photos`() = runBlocking {
        val folder = System.getenv("KEYLAPSE_TEST_SEQUENCE")?.takeIf { it.isNotBlank() }?.let { Path.of(it) }
        assumeTrue(folder != null && Files.isDirectory(folder), "KEYLAPSE_TEST_SEQUENCE is not set to a folder")
        val all = raws(folder!!)
        assumeTrue(all.size >= FRAMES, "the sequence has fewer than $FRAMES raw files")

        val temp = Files.createTempDirectory("keylapse-engines-real")
        val real = realWiring()
        val found = real.tools.filterIsInstance<ToolResult.Found>().associateBy { it.tool }
        try {
            for (t in listOf(Tool.RAWTHERAPEE, Tool.EXIFTOOL, Tool.FFMPEG, Tool.FFPROBE)) assumeTrue(t in found, "${t.id} is not installed")
            val installed = real.facts(VerificationStore(temp.resolve("facts")))
            assumeTrue(installed.rawTherapeeInstalled, "RawTherapee is not installed")
            assumeTrue(installed.dngConverterInstalled, "Adobe DNG Converter is not installed")
            if (photoshop) assumeTrue(installed.photoshopInstalled, "Photoshop is not installed")
            execute(folder, all, temp, real, found)
        } finally {
            runCatching { temp.deleteRecursively() }
        }
    }

    private suspend fun execute(folder: Path, all: List<Path>, temp: Path, real: Wiring, found: Map<Tool, ToolResult.Found>) {
        val ffmpeg = found.getValue(Tool.FFMPEG).path.toString()
        val ffprobe = found.getValue(Tool.FFPROBE).path.toString()
        val report = StringBuilder()
        val failures = ArrayList<String>()
        val times = LinkedHashMap<String, Double>()
        var mark = System.nanoTime()
        fun lap(name: String) { val now = System.nanoTime(); times[name] = (now - mark) / 1e9; mark = now }
        fun check(ok: Boolean, what: String) { if (!ok) failures += what }

        // The same photos, copied: the app opens the copy, so the source folder is only read.
        val start = minOf(UNCLIPPED, all.size - FRAMES)
        val sequence = Files.createDirectories(temp.resolve("sequence"))
        for (raw in all.subList(start, start + FRAMES)) Files.copy(raw, sequence.resolve(raw.fileName.toString()))
        val sourceBefore = snapshot(folder)
        val copyBefore = snapshot(sequence)
        lap("copy the $FRAMES photos and take the checksums")

        // Real engines and encoder; nothing of the user's own settings, projects or caches is read or written.
        val finals = Collections.synchronizedList(ArrayList<Pair<String, List<Int>>>())
        val wiring = Wiring(
            metadata = real.metadata,
            facts = { store ->
                val facts = real.facts(store)
                if (photoshop) facts else facts.copy(photoshopInstalled = false, photoshopWorking = false)
            },
            engineFor = { option, dir ->
                val inner = real.engineFor(option, dir)
                object : RawEngine by inner {
                    override suspend fun renderFinals(jobs: List<FrameJob>, format: PhotoFormat): Flow<FrameResult> {
                        finals += option.engine.id to jobs.map { it.index }
                        return inner.renderFinals(jobs, format)
                    }
                }
            },
            verificationFolder = if (photoshop) real.verificationFolder else temp.resolve("verification"),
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
        try {
            val app = AppState(scope, saveFile = { file, p -> ProjectFile.save(file, p) })
            val engines = EngineController(scope, wiring, app)
            val session = Session(scope, wiring, app, engines)

            // ---- open with RawTherapee, set keyframes ----
            engines.choose(EngineKind.RAWTHERAPEE)
            session.importFolder(sequence).join()
            val opened = app.sequence.value
            assertNotNull(opened, "the folder was not opened: ${session.importState.value}")
            assertEquals(FRAMES, opened.project.frames.size)
            assertEquals(rt, opened.project.engine.id, "RawTherapee is the active engine after the import")
            val rtControls = engines.controls()
            fun spec(list: List<ControlSpec>, s: SharedControl) = list.first { it.shared == s }
            fun keyOf(c: ControlSpec) = ControlKey(c.cliName, c.interpolation, SettingValue.Numeric(c.default))
            val exposure = spec(rtControls, SharedControl.EXPOSURE)
            val temperature = spec(rtControls, SharedControl.TEMPERATURE)
            val middle = FRAMES / 2
            fun edit(c: EditCommand) = check(app.execute(c) !is EditResult.Rejected, "the edit '${c.name}' was refused")
            edit(EditCommand.AddKeyframe(keyOf(exposure), 1, SettingValue.Numeric(0.0)))
            edit(EditCommand.AddKeyframe(keyOf(exposure), middle, SettingValue.Numeric(0.4.coerceIn(exposure.min, exposure.max))))
            edit(EditCommand.AddKeyframe(keyOf(exposure), FRAMES, SettingValue.Numeric(0.8.coerceIn(exposure.min, exposure.max))))
            edit(EditCommand.AddKeyframe(keyOf(temperature), 1, SettingValue.Numeric(temperature.default)))
            edit(EditCommand.AddKeyframe(keyOf(temperature), FRAMES, SettingValue.Numeric((temperature.default - 600).coerceIn(temperature.min, temperature.max))))
            val rtProject = app.sequence.value!!.project
            val rtFrames = keyframeFrames(rtProject.keyframes)
            lap("open the folder and set the RawTherapee keyframes")

            // ---- switch to Adobe and re-create ----
            val asked = engines.choose(EngineKind.ADOBE)
            check(asked is SwitchOutcome.Asked, "choosing Adobe did not ask first: $asked")
            val switched = engines.confirmSwitch()
            check(switched == SwitchOutcome.Switched, "re-create did not switch: $switched")
            val afterSwitch = app.sequence.value!!.project
            check(afterSwitch.engine.id == adobe, "Adobe is not the active engine after Re-create")
            val adobeControls = engines.controls()
            val adobeFrames = keyframeFrames(afterSwitch.keyframes)
            val adobeTint = spec(adobeControls, SharedControl.TINT)
            val tintTrack = afterSwitch.keyframes.byControl[keyOf(adobeTint).id]
            val tintValues = tintTrack?.frames?.map { (it.value as SettingValue.Numeric).value }.orEmpty()
            val tintNeutral = tintTrack != null && tintValues.isNotEmpty() && tintValues.all { it in adobeTint.min..adobeTint.max }
            check(adobeFrames == rtFrames, "keyframe frames differ: RawTherapee $rtFrames, Adobe $adobeFrames")
            check(tintNeutral, "the converted Adobe tint is missing or out of range after Re-create: $tintValues")
            check(afterSwitch.recordOf(rt).isSetUp && keyframeFrames(afterSwitch.recordOf(rt).keyframes) == rtFrames, "RawTherapee's keyframes changed by the switch")
            lap("switch to Adobe with Re-create")

            // ---- change one Adobe value ----
            val adobeExposure = spec(adobeControls, SharedControl.EXPOSURE)
            val before = (afterSwitch.keyframes.byControl.getValue(keyOf(adobeExposure).id).frames.first { it.frame == middle }.value as SettingValue.Numeric).value
            val changed = (before + 0.5).coerceIn(adobeExposure.min, adobeExposure.max)
            edit(EditCommand.ChangeKeyframe(keyOf(adobeExposure).id, middle, SettingValue.Numeric(changed)))
            val edited = app.sequence.value!!.project
            check(edited.recordOf(rt).keyframes == rtProject.keyframes, "the Adobe edit changed RawTherapee's keyframes")
            check(keyframeFrames(edited.keyframes) == rtFrames, "the Adobe edit changed the keyframe frames")

            // ---- both engines' previews ----
            val ready = CompletableDeferred<SequencePreviews>()
            val previewJob = scope.launch { session.runPreviews(app.sequence.value!!) { ready.complete(it) } }
            val previews = withTimeout(60_000) { ready.await() }
            previews.setViewer(Viewport(1, null, emptyList()))
            previews.setView(1, emptySet())
            until("the previews of both engines", PREVIEW_MINUTES) {
                previews.failures.value.isNotEmpty() || listOf(rt, adobe).all { id ->
                    previews.progress.value[id].let { it != null && it.ready == FRAMES && it.waiting == 0 }
                }
            }
            check(previews.failures.value.isEmpty(), "an engine could not make previews: ${previews.failures.value}")
            val shown = listOf(1, 8, middle, 22, FRAMES)
            val previewMeans = HashMap<String, Map<Int, Means>>()
            val pictures = Files.createDirectories(temp.resolve("previews"))
            for (id in listOf(rt, adobe)) {
                val queues = assertNotNull(previews.queuesOf(id), "$id has no previews")
                previewMeans[id] = shown.associateWith { frame ->
                    val status = queues.normal.statuses.value[frame]
                    val file = (status as? PreviewStatus.Ready)?.file ?: error("$id frame $frame has no preview: $status")
                    val copy = Files.copy(file, pictures.resolve("$id-$frame.${file.extension}"))
                    means(ffmpeg, copy, temp).single()
                }
            }
            previewJob.cancel()
            lap("both engines' previews of $FRAMES frames each")

            // ---- export both, cancel after the first chunk, continue ----
            val out = Files.createDirectories(temp.resolve("out"))
            val export = ExportController(scope, session, Dispatchers.IO, home = temp.resolve("home"))
            export.open()
            export.update { it.copy(preset = ExportPreset.EDITING, width = WidthChoice.Fixed(1280), rate = FrameRate(24), folder = out.toString(), fileName = "clip.mov") }
            export.toggleEngine(rt)
            val summary = export.summary.value
            check(summary.engines.map { it.id }.toSet() == setOf(rt, adobe), "the dialog does not tick both engines: ${summary.engines.map { it.id }}")
            check(summary.canStart, "the export cannot start: ${summary.problems}")
            val job = export.start()
            check(job != null, "the export did not start")
            var cancelledAt: ExportRun.Running? = null
            while (job != null && job.isActive) {
                val r = export.run.value
                if (cancelledAt == null && r is ExportRun.Running && r.engineNumber == 1 && r.done > 0 && r.done < r.total) {
                    cancelledAt = r
                    export.cancel()
                }
                delay(20)
            }
            job?.join()
            lap("export until Cancel after the first chunk")
            check(cancelledAt != null, "the first chunk was not seen, so Cancel was not tried")
            var cancelledEngine: String? = null
            var reused = false
            if (cancelledAt != null) {
                until("the cancel to show", 2) { export.run.value is ExportRun.Cancelled }
                val cancelled = assertIs<ExportRun.Cancelled>(export.run.value)
                check(cancelled.canContinue, "Cancel kept nothing to continue from")
                cancelledEngine = cancelled.results.firstOrNull { it.state == EngineResult.State.CANCELLED }?.engine
                check(cancelledEngine == cancelledAt.engine, "the cancelled engine is $cancelledEngine, not ${cancelledAt.engine}")
                val kept = cancelled.done
                val mark = finals.size
                export.resume()!!.join()
                lap("continue the export")
                val resumedJobs = synchronized(finals) { finals.drop(mark) }
                val again = resumedJobs.filter { it.first == cancelledEngine }.flatMap { it.second }.filter { it > 0 }
                reused = kept > 0 && again.none { it <= kept } && "were already done" in export.diagnostics()
                check(reused, "the continued export made frames of the finished chunk again: kept $kept frames, made again ${again.filter { it <= kept }}")
            }
            val end = export.run.value
            val results = (end as? ExportRun.Results)?.results.orEmpty()
            check(end is ExportRun.Results && end.allFinished, "the export did not finish for both engines: ${results.map { "${it.engine} ${it.state} ${it.reason.orEmpty()}" }}")

            // ---- the two videos ----
            val videos = results.filter { it.state == EngineResult.State.FINISHED }.mapNotNull { r -> r.file?.let { r.engine to it } }.toMap()
            val infos = HashMap<String, Map<String, String>>()
            val videoMeans = HashMap<String, List<DoubleArray>>()
            val sums = HashMap<String, String>()
            for ((id, file) in videos) {
                val info = probe(ffprobe, file)
                infos[id] = info
                sums[id] = sha256(file)
                check(info["codec_name"] == "prores" && info["codec_tag_string"] == "apch", "$id video is not ProRes 422 HQ: $info")
                check(info["pix_fmt"] == "yuv422p10le", "$id video pixel format ${info["pix_fmt"]}")
                check(info["nb_read_frames"] == FRAMES.toString(), "$id video has ${info["nb_read_frames"]} frames, not $FRAMES")
                check(info["r_frame_rate"] == "24/1", "$id video rate ${info["r_frame_rate"]}")
                check(Files.size(file) > 0, "$id video is empty")
                videoMeans[id] = videoMeans(ffmpeg, file, temp)
                check(videoMeans.getValue(id).size == FRAMES, "$id video decodes to ${videoMeans.getValue(id).size} frames")
            }
            check(videos.keys == setOf(rt, adobe), "a video is missing: ${videos.keys}")
            var largest = 0.0
            if (videos.size == 2) {
                check(sums.getValue(rt) != sums.getValue(adobe), "the two videos are byte for byte the same")
                largest = (0 until FRAMES).maxOf { Math.abs(luma(videoMeans.getValue(rt)[it]) - luma(videoMeans.getValue(adobe)[it])) }
                check(largest > MIN_VIDEO_DIFFERENCE, "the two videos do not differ in brightness (largest frame difference %.4f)".format(largest))
            }
            lap("probe and measure the videos")

            // ---- previews against the engine's own video ----
            val compare = StringBuilder()
            var worst = 0.0
            for (id in listOf(rt, adobe)) {
                val v = videoMeans[id] ?: continue
                for (frame in shown) {
                    val p = previewMeans.getValue(id).getValue(frame)
                    val q = v[frame - 1]
                    val d = p.luma - luma(q)
                    worst = maxOf(worst, Math.abs(d))
                    compare.appendLine("| $id | $frame | %.4f | %.4f | %+.4f | %s |".format(p.luma, luma(q), d, if (Math.abs(d) <= LUMA_TOLERANCE) "within" else "OUTSIDE"))
                }
            }
            check(videos.size == 2 && worst <= LUMA_TOLERANCE, "a preview is outside the tolerance of ${"%.2f".format(LUMA_TOLERANCE)}: largest difference %.4f".format(worst))

            // ---- the source folder ----
            val sourceAfter = snapshot(folder)
            check(sourceBefore == sourceAfter, "the source folder changed")
            check(copyBefore == snapshot(sequence), "the folder the app opened changed")

            // ---- the report, before any failure is raised ----
            val versions = listOf(rt, adobe).joinToString("; ") { "$it ${edited.engineRef(it).version}" }
            report.appendLine("# Multiple engines on real photos${if (photoshop) " (Photoshop finals)" else ""}")
            report.appendLine()
            report.appendLine("Run: ${java.time.LocalDate.now()}, $FRAMES frames (copies of consecutive photos from the test sequence), machine: ${machine()}")
            report.appendLine("Engines: $versions; Adobe DNG Converter ${real.proxyConverter?.version ?: "unknown"}; " +
                found.values.sortedBy { it.tool.id }.joinToString("; ") { "${it.tool.id} ${it.version}" })
            report.appendLine("Adobe route: ${if (photoshop) "Photoshop finals (the owner's run)" else "DNG Converter 8-bit route, Photoshop not started"}")
            report.appendLine()
            report.appendLine(
                if (photoshop) "Evidence: [TESTED] for Photoshop finals only on the machine and versions above, and only if every check below passed; read the failures first."
                else "Evidence: [TESTED] for RawTherapee and Adobe through DNG Converter's 8-bit route on the machine and versions above, with a copy of $FRAMES photos. " +
                    "Photoshop finals: [UNTESTED] until the owner runs `./scripts/real-checks.sh --engines --photoshop` (Photoshop appears on screen); the same checks run with the same tolerance.",
            )
            report.appendLine()
            report.appendLine("## Keyframes")
            report.appendLine("- RawTherapee keyframe frames: $rtFrames; Adobe after Re-create: $adobeFrames (${if (adobeFrames == rtFrames) "the same" else "DIFFERENT"})")
            report.appendLine("- Adobe tint after Re-create: $tintValues, default ${adobeTint.default} (${if (tintNeutral) "converted, in range" else "NOT in range"})")
            report.appendLine("- One Adobe value changed: exposure at frame $middle, %.2f to %.2f; RawTherapee's keyframes unchanged".format(before, changed))
            report.appendLine()
            report.appendLine("## Videos")
            for ((id, info) in infos) {
                report.appendLine("- $id: ${info["codec_name"]} ${info["codec_tag_string"]} ${info["pix_fmt"]}, ${info["width"]}x${info["height"]}, ${info["r_frame_rate"]}, " +
                    "${info["nb_read_frames"]} frames read, ${Files.size(videos.getValue(id))} bytes, SHA-256 ${sums[id]}")
            }
            report.appendLine("- largest per-frame brightness difference between the two videos: %.4f (they %s)".format(largest, if (sums.size == 2 && sums[rt] != sums[adobe]) "differ" else "do NOT differ"))
            report.appendLine()
            report.appendLine("## Previews against each engine's own video")
            report.appendLine("Mean luma of the whole frame (0 to 1, as encoded), the preview picture and the same frame of the video. Tolerance: the difference must be at most %.2f [DESIGN].".format(LUMA_TOLERANCE))
            report.appendLine()
            report.appendLine("| engine | frame | preview | video | difference | result |")
            report.appendLine("|---|---|---|---|---|---|")
            report.append(compare)
            report.appendLine()
            report.appendLine("Largest difference: %.4f".format(worst))
            report.appendLine()
            report.appendLine("## Cancel and continue")
            report.appendLine("- Cancel after the first chunk of ${cancelledAt?.engine ?: "(never seen)"}: ${cancelledAt?.let { "${it.done} of ${it.total} frames done" } ?: "not tried"}")
            report.appendLine("- the continued export reused its finished chunk: $reused")
            report.appendLine("- end: ${results.joinToString("; ") { "${it.engine} ${it.state}" }}")
            report.appendLine()
            report.appendLine("## Source folder")
            report.appendLine("${sourceBefore.size} entries; names, sizes, modification times and SHA-256 checksums ${if (sourceBefore == sourceAfter) "identical before and after" else "CHANGED"}.")
            report.appendLine()
            report.appendLine("## Times (seconds)")
            times.forEach { (k, v) -> report.appendLine("- $k: %.0f".format(v)) }
            report.appendLine()
            report.appendLine("## Result")
            if (failures.isEmpty()) report.appendLine("All checks passed.") else failures.forEach { report.appendLine("- FAILED: $it") }
            val target = Path.of(System.getProperty("keylapse.real.engines") ?: "build/multiple-engines.md")
            target.toAbsolutePath().parent?.let { Files.createDirectories(it) }
            Files.writeString(target, report.toString())
            println(report)
            check2(failures)
        } finally {
            scope.cancel()
        }
    }

    private fun check2(failures: List<String>) {
        if (failures.isNotEmpty()) error("Failed:\n" + failures.joinToString("\n") { "- $it" })
    }

    private fun probe(ffprobe: String, file: Path): Map<String, String> =
        exec(
            ffprobe, "-v", "error", "-select_streams", "v:0", "-count_frames",
            "-show_entries", "stream=codec_name,codec_tag_string,pix_fmt,width,height,r_frame_rate,nb_read_frames",
            "-of", "default=nw=1", file.toString(),
        ).lines().filter { '=' in it }.associate { it.substringBefore('=') to it.substringAfter('=').trim() }

    /** Mean red, green and blue (0 to 1, as encoded) of every frame of [video], from FFmpeg. */
    private fun videoMeans(ffmpeg: String, video: Path, temp: Path): List<DoubleArray> = rgbMeans(
        ffmpeg, video, temp, "scale=1:1:flags=area+accurate_rnd+full_chroma_int:in_color_matrix=bt709:in_range=tv:out_range=pc,format=rgb48le",
    )

    /** The mean of a picture file, as one [Means]. */
    private fun means(ffmpeg: String, picture: Path, temp: Path): List<Means> = rgbMeans(
        ffmpeg, picture, temp, "scale=1:1:flags=area+accurate_rnd+full_chroma_int,format=rgb48le",
    ).map { Means(it[0], it[1], it[2]) }

    private fun rgbMeans(ffmpeg: String, input: Path, temp: Path, filter: String): List<DoubleArray> {
        val raw = Files.createTempFile(temp, "means", ".rgb")
        try {
            exec(ffmpeg, "-v", "error", "-i", input.toString(), "-vf", filter, "-f", "rawvideo", "-y", raw.toString())
            val b = ByteBuffer.wrap(Files.readAllBytes(raw)).order(ByteOrder.LITTLE_ENDIAN)
            return List(b.remaining() / 6) { DoubleArray(3) { (b.short.toInt() and 0xFFFF) / 65535.0 } }
        } finally {
            Files.deleteIfExists(raw)
        }
    }

    private companion object {
        const val FRAMES = 30

        /** Index of the first frame used: the first ninety or so of the FX3 sequence are clipped white. */
        const val UNCLIPPED = 120

        /** A preview's mean luma may differ from the video's by this much of full scale (about 5 of 255). */
        const val LUMA_TOLERANCE = 0.02

        /** The two videos must differ in at least one frame by more than this much brightness. */
        const val MIN_VIDEO_DIFFERENCE = 0.005

        const val PREVIEW_MINUTES = 40L
    }
}
