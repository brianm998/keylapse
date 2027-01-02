package io.github.brianm998.keylapse.cli

import io.github.brianm998.keylapse.core.Clamp
import io.github.brianm998.keylapse.core.ControlKey
import io.github.brianm998.keylapse.core.DeflickerLayer
import io.github.brianm998.keylapse.core.Keyframe
import io.github.brianm998.keylapse.core.KeyframeLayer
import io.github.brianm998.keylapse.core.Keyframes
import io.github.brianm998.keylapse.core.SettingValue
import io.github.brianm998.keylapse.core.SettingsLayers
import io.github.brianm998.keylapse.core.resolveFrame
import io.github.brianm998.keylapse.engine.ControlSpec
import io.github.brianm998.keylapse.engine.Detection
import io.github.brianm998.keylapse.engine.FinalsRef
import io.github.brianm998.keylapse.engine.FrameJob
import io.github.brianm998.keylapse.engine.PhotoFormat
import io.github.brianm998.keylapse.engine.RawEngine
import io.github.brianm998.keylapse.engine.finalsRef
import io.github.brianm998.keylapse.metadata.FolderImport
import io.github.brianm998.keylapse.metadata.ImportIssue
import io.github.brianm998.keylapse.metadata.IssueKind
import io.github.brianm998.keylapse.project.EngineRecord
import io.github.brianm998.keylapse.project.EngineRef
import io.github.brianm998.keylapse.project.ExportSettings
import io.github.brianm998.keylapse.project.FrameRecord
import io.github.brianm998.keylapse.project.PreviewSettings
import io.github.brianm998.keylapse.project.Project
import io.github.brianm998.keylapse.project.ProjectFile
import io.github.brianm998.keylapse.project.WorkingFolder
import io.github.brianm998.keylapse.project.WorkingFolderException
import io.github.brianm998.keylapse.render.ChunkPlan
import io.github.brianm998.keylapse.render.FinalRender
import io.github.brianm998.keylapse.render.MissingFrame
import io.github.brianm998.keylapse.render.RenderEvent
import io.github.brianm998.keylapse.render.RenderJournal
import io.github.brianm998.keylapse.render.RenderStage
import io.github.brianm998.keylapse.core.deflicker.Smoothing
import io.github.brianm998.keylapse.core.deflicker.lines
import io.github.brianm998.keylapse.render.deflicker.DeflickerRun
import io.github.brianm998.keylapse.render.preview.PreviewCache
import io.github.brianm998.keylapse.verify.BitDepthVerdict
import io.github.brianm998.keylapse.verify.EngineVerifier
import io.github.brianm998.keylapse.verify.SettingsVerdict
import io.github.brianm998.keylapse.verify.VerificationStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.math.roundToInt

private object EightBit {
    const val LABEL = io.github.brianm998.keylapse.verify.EngineChoice.EIGHT_BIT_LABEL
}

/** Exit codes of `keylapse render`. */
const val EXIT_OK = 0
const val EXIT_FAILED = 1
const val EXIT_INCOMPLETE = 3
const val EXIT_CANCELLED = 130

/**
 * Runs one render: checks everything it can before any rendering, checks the engine version on first
 * use, renders, and reports. It never writes to the source folder; everything it makes is in the
 * working folder or next to the output file.
 */
class RenderRunner(
    private val wiring: () -> Wiring,
    private val out: (String) -> Unit,
    private val err: (String) -> Unit,
    private val nanoTime: () -> Long = System::nanoTime,
) {
    /** Returns the exit code. Cancellation is cleaned up and reported as [EXIT_CANCELLED], not rethrown. */
    suspend fun run(request: RenderRequest): Int {
        var runDirectory: Path? = null
        return try {
            execute(request) { runDirectory = it }
        } catch (e: InputError) {
            err("Error: ${e.message}")
            EXIT_USAGE
        } catch (e: WiringException) {
            err("Error: ${e.message}")
            EXIT_FAILED
        } catch (e: CancellationException) {
            val kept = withContext(NonCancellable) { runDirectory?.let(::keepOrRemove) } ?: false
            if (kept) {
                err("Cancelled. Nothing was written to the source folder. Finished chunks are kept: run the same command again to continue, or add --restart to start again.")
            } else {
                err("Cancelled. Nothing was written to the source folder, and the unfinished files were removed.")
            }
            EXIT_CANCELLED
        } catch (e: Exception) {
            err("Error: ${e.message ?: e.javaClass.simpleName}")
            EXIT_FAILED
        }
    }

    private suspend fun execute(request: RenderRequest, onRunDirectory: (Path) -> Unit): Int {
        val source = checkFolder(request.folder)
        val save = request.save
        val target = request.out?.takeIf { save.video }?.let { checkOutput(it, source) }
        val photosTarget = request.photosDir?.takeIf { save.photos }?.let { checkPhotosDir(it, source) }
        val wiring = wiring()
        (wiring.encoder as? MissingEncoder)?.takeIf { save.video }?.let { throw WiringException(it.reason) }
        if (save.video && request.export.hevc) wiring.encoder.hevcUnavailableReason()?.let { throw WiringException(it) }
        val render: suspend () -> Int = { execute(request, wiring, source, target, photosTarget, onRunDirectory) }
        // The first-time check and the render may each start and close another program.
        return wiring.engines?.asOneRun?.invoke(render) ?: render()
    }

    private suspend fun execute(request: RenderRequest, wiring: Wiring, source: Path, target: Path?, photosTarget: Path?, onRunDirectory: (Path) -> Unit): Int {
        val save = request.save
        val work = try {
            WorkingFolder.create(request.workBase ?: wiring.defaultWorkBase, "render", source)
        } catch (e: WorkingFolderException) {
            throw InputError(e.message.orEmpty())
        } catch (e: IOException) {
            throw WiringException("Cannot make the working folder: ${e.message}")
        }

        out("Reading metadata of the raw files in $source")
        val imported = FolderImport.import(source, wiring.metadata(work.settings))
        val sequence = imported.sequence
        if (sequence.size == 0) {
            val unreadable = imported.issuesOf(IssueKind.UNREADABLE).size
            throw InputError(
                if (unreadable > 0) "None of the $unreadable raw files in $source could be read."
                else "No raw files were found directly in $source.",
            )
        }
        val flagged = reportIssues(imported.issues)
        val range = (request.frames ?: FrameRangeText(1, sequence.size)).toRange(sequence.size)

        val verifyDirectory = work.finals.resolve("verify")
        val store = VerificationStore(wiring.verificationFolder)
        val selected = selectEngine(wiring, store, request.engine, request.finals)
        val probe = selected.engineFor(verifyDirectory)
        val supported = probe.supportedFormats()
        val format = request.photoFormat?.also {
            if (it !in supported) {
                throw InputError(
                    "${probe.id} cannot produce --photo-format ${it.cliName} here; it can produce " +
                        PhotoFormat.entries.filter { f -> f in supported }.joinToString(", ") { f -> f.cliName } + ".",
                )
            }
        } ?: if (selected.eightBit || PhotoFormat.TIFF16 !in supported) PhotoFormat.TIFF8 else PhotoFormat.TIFF16
        val installed = when (val d = probe.detect()) {
            is Detection.Installed -> d
            Detection.NotInstalled -> throw WiringException("The ${probe.id} engine is not installed. Run 'keylapse doctor'.")
            is Detection.Broken -> throw WiringException("The ${probe.id} engine does not work: ${d.reason}. Run 'keylapse doctor'.")
        }
        // The checks and the version lock go by who makes the finals; the settings and previews go by the engine.
        val finals = probe.finalsRef(installed.version)
        val controls = probe.controls(installed.version)
        val plan = planSettings(request, sequence.size, controls)

        fun jobsFor(layer: DeflickerLayer): List<FrameJob> {
            val layers = SettingsLayers(plan.layers.base, plan.layers.keyframes, plan.layers.holyGrail, layer)
            return (range.first..range.last).map { n ->
                val settings = LinkedHashMap<String, SettingValue>()
                val resolved = resolveFrame(layers, n, plan.keys, plan.ranges)
                plan.clamps += resolved.clamps
                for ((id, value) in resolved.values) settings[plan.engineKeys.getValue(id)] = value
                FrameJob(source.resolve(sequence.frame(n).fileName), n, settings)
            }
        }
        val baseline = jobsFor(plan.layers.deflicker)

        val first = sequence.frame(range.first)
        out("Rendering frames ${range.first}-${range.last} (${baseline.size}) at ${request.rate.text} fps with ${probe.id} ${installed.version}${selected.option?.label?.let { " ($it)" } ?: ""}")

        val eightBitFormat = format.bitsPerSample == 8
        out("Photo format: ${format.cliName} (${if (format == PhotoFormat.JPEG) "JPEG" else "TIFF"}, ${format.bitsPerSample}-bit)" +
            if (eightBitFormat) ". 8-bit photos can show banding in skies." else "")
        if (selected.eightBit) {
            // The explicit 8-bit route is never called 16-bit, so the 16-bit check does not apply to it.
            out("Engine: ${probe.id} ${installed.version}; final bit depth: 8-bit (${EightBit.LABEL}, no Photoshop)")
        } else {
            if (!checkEngine(wiring, store, probe, installed.version, finals, samplesOf(baseline.map { it.source }), verifyDirectory, format)) return EXIT_FAILED
            if (eightBitFormat) out("Engine: ${finals.id} ${finals.version}; final bit depth: 8-bit (settings checked on this machine; not 16-bit)")
            else out("Engine: ${finals.id} ${finals.version}; final bit depth: 16-bit (checked on this machine)")
        }

        val sourceId = RenderJournal.sha256(source.toString().toByteArray()).take(16)
        val jobs = request.deflicker?.let { options ->
            out("Deflicker measuring engine previews (${(options.smoothing as? Smoothing.Fixed)?.let { "window ${it.frames} frames" } ?: "smoothing auto"})")
            if (work.previews.toRealPath().startsWith(source) || work.settings.toRealPath().startsWith(source)) {
                throw InputError("Deflicker working files must be outside the source folder")
            }
            val scratch = Files.createTempDirectory(work.previews, "measure-")
            val result = try {
                val cacheDir = Files.createDirectories(work.previews.resolve("cache")).toRealPath()
                if (cacheDir.startsWith(source)) throw InputError("The preview cache must be outside the source folder")
                val cache = PreviewCache(cacheDir, 2L * 1024 * 1024 * 1024)
                DeflickerRun(selected.engineFor(scratch), installed.version, cache).run(baseline, options = options)
            } finally {
                removeRunDirectory(scratch)
            }
            for ((index, reason) in result.skipped) err("Deflicker skipped frame $index: $reason")
            val rms = result.rms ?: throw WiringException("Deflicker found no usable previews. Check the reference area.")
            val summary = "Deflicker after ${result.passes} passes: RMS $rms EV (tolerance ${options.tolerance} EV)"
            if (rms >= options.tolerance || result.clamped.isNotEmpty()) {
                err("Warning: $summary, missed by ${maxOf(0.0, rms - options.tolerance)} EV. Keeping the best measured settings.")
                if (result.clamped.isNotEmpty()) err("Exposure clamped on frames ${result.clamped.joinToString()}")
            } else out(summary)
            result.analysis.flicker?.let { f ->
                f.lines().forEach { out(it) }
                if (f.stillJumping.isNotEmpty()) out("Frames still jumping, worst first: " + f.stillJumping.joinToString { "${it.frame} (${"%.3f".format(java.util.Locale.ROOT, it.jumpEv)} EV)" })
            }
            val snapshot = Project(
                sourceFolder = source.toString(),
                frames = sequence.frames.map {
                    val path = source.resolve(it.fileName)
                    FrameRecord(it.fileName, Files.size(path), Files.getLastModifiedTime(path).toMillis())
                },
                engine = EngineRef(probe.id, installed.version),
                engines = mapOf(
                    probe.id to EngineRecord(
                        version = installed.version, base = plan.layers.base, keyframes = plan.layers.keyframes,
                        deflicker = result.layer, analysis = result.analysis,
                    ),
                ),
                preview = PreviewSettings(640, 640),
                export = ExportSettings(
                    (request.rate.numerator.toDouble() / request.rate.denominator).roundToInt(),
                    "prores", format.bitsPerSample,
                ),
            )
            val file = work.settings.resolve("deflicker-$sourceId.keylapse.json")
            val context = currentCoroutineContext()
            ProjectFile.save(file, snapshot) { context.ensureActive() }
            out("Saved deflicker project to $file")
            plan.clamps.clear()
            jobsFor(result.layer)
        } ?: baseline
        if (plan.clamps.isNotEmpty()) reportClamps(plan.clamps)
        val chunks = ChunkPlan(jobs, first.width ?: FALLBACK_WIDTH, first.height ?: FALLBACK_HEIGHT)
        val missing = ArrayList<MissingFrame>()
        var exit = EXIT_OK
        var done = 0
        val started = nanoTime()
        var runDirectory: Path? = null
        val journalDirectory = RenderJournal.runDirectory(work.segments, source, probe.id)
        var completed = false
        val finalRender = FinalRender(
            selected.engineFor, wiring.encoder, wiring.disk, lockedVersion = finals.version,
            format = format, export = request.export, save = save,
        )
        finalRender.render(chunks, request.rate, target, journalDirectory, request.restart, photosTarget).flowOn(Dispatchers.IO).collect { event ->
            when (event) {
                is RenderEvent.Started -> {
                    out("Final render budget: ${event.requiredBytes} bytes, ${chunks.chunkSize} frames per chunk")
                    runDirectory = event.directory
                    onRunDirectory(event.directory)
                }
                is RenderEvent.Resumed ->
                    out("Continuing an earlier render: ${event.chunks} chunks (${event.frames} frames) are already done and were checked.")
                is RenderEvent.Restarting -> out(event.reason)
                is RenderEvent.ResumeRefused -> {
                    exit = EXIT_FAILED
                    err("Error: an earlier render of this folder was stopped, but it cannot be continued because:")
                    for (d in event.differences) err("  - $d")
                    err("Nothing was changed. Run the same command with --restart to discard it and start again.")
                }
                is RenderEvent.StagesPlanned -> {}
                is RenderEvent.StageProgress -> {
                    // One line when a stage without a frame count starts; none for each frame.
                    if (event.done == 0 && event.stage == RenderStage.JOIN) out("Joining the segments and checking the video")
                    if (event.done == 0 && event.stage == RenderStage.COMPRESS) out("Compressing the video to HEVC")
                }
                is RenderEvent.StageChecking ->
                    if (event.stage == RenderStage.COMPRESS) out("Checking the compressed video")
                is RenderEvent.Retrying -> out("Retrying ${event.source.fileName}: ${event.reason}")
                is RenderEvent.Skipped -> {
                    missing += event.frame
                    done++
                    out("Frame ${event.frame.index} (${event.frame.source.fileName}) failed: ${event.frame.reason}")
                }
                is RenderEvent.SegmentReady -> {
                    done += event.frames
                    out(progress(done, jobs.size, nanoTime() - started))
                }
                is RenderEvent.PhotosReady -> {
                    done += event.frames
                    out(progress(done, jobs.size, nanoTime() - started))
                }
                is RenderEvent.Complete -> {
                    var ok = true
                    event.file?.let { video ->
                        if (!Files.isRegularFile(video, NOFOLLOW_LINKS) || Files.size(video) == 0L) {
                            err("Error: the render reported success but $video is missing or empty.")
                            ok = false
                        } else {
                            out("Wrote $video (${jobs.size} frames, ${Files.size(video)} bytes)")
                        }
                    }
                    event.photos?.let { folder ->
                        val count = if (Files.isDirectory(folder, NOFOLLOW_LINKS)) {
                            Files.newDirectoryStream(folder).use { s -> s.count { Files.isRegularFile(it, NOFOLLOW_LINKS) && Files.size(it) > 0L } }
                        } else {
                            -1
                        }
                        if (count != jobs.size) {
                            err("Error: the render reported success but $folder holds $count photos, not ${jobs.size}.")
                            ok = false
                        } else {
                            out("Wrote $count photos to $folder")
                        }
                    }
                    if (!ok) exit = EXIT_FAILED
                    completed = true
                }
                is RenderEvent.Incomplete -> {
                    exit = EXIT_INCOMPLETE
                    err("Incomplete: ${event.missing.size} of ${jobs.size} frames could not be rendered.")
                    for (m in event.missing) err("  frame ${m.index} ${m.source.fileName}: ${m.reason}")
                    if (event.file != null) {
                        err("The video without them, which is not the finished result, is at ${event.file}")
                        err("Nothing was written to $target.")
                    } else if (event.photos == null) {
                        err("No frame could be rendered, so there is nothing to save.")
                    }
                    event.photos?.let {
                        err("The photo set is incomplete: the frames above are not in it (the file names keep the frame numbers, so there are gaps).")
                        err("It keeps its temporary name, $it, and was not renamed to ${photosTarget ?: "the folder you chose"}.")
                    }
                }
                is RenderEvent.Failed -> {
                    exit = EXIT_FAILED
                    err("Error: the render failed: ${event.reason}")
                    runDirectory?.let { err("Files kept for inspection: $it. Run the same command again to continue from the last finished chunk.") }
                }
            }
        }
        if (completed) runDirectory?.let { withContext(NonCancellable) { removeRunDirectory(it) } }
        if (exit == EXIT_OK && flagged.unreadable > 0) {
            err("Incomplete: ${flagged.unreadable} raw files could not be read and are not in the result.")
            exit = EXIT_INCOMPLETE
        }
        return exit
    }

    private class Plan(
        val layers: SettingsLayers,
        val keys: List<ControlKey>,
        val ranges: Map<String, ClosedFloatingPointRange<Double>>,
        val engineKeys: Map<String, String>,
        val clamps: MutableList<Clamp> = mutableListOf(),
    )

    private class Flagged(val unreadable: Int)

    /** Checks the keyframes against the sequence and the engine's controls, before any rendering. */
    private fun planSettings(request: RenderRequest, frames: Int, specs: List<ControlSpec>): Plan {
        val byName = specs.associateBy { it.cliName }
        val perControl = LinkedHashMap<String, MutableList<Keyframe>>()
        for (k in request.keyframes) {
            if (k.frame > frames) throw InputError("--keyframe at frame ${k.frame} is outside the sequence of $frames frames")
            for ((name, value) in k.values) {
                val spec = byName[name]
                    ?: throw InputError("This engine has no '$name' control; it offers ${specs.joinToString { it.cliName }}")
                if (value < spec.min || value > spec.max) {
                    throw InputError("--keyframe at frame ${k.frame}: $name=${plain(value)} is outside the range ${plain(spec.min)} to ${plain(spec.max)} this engine accepts")
                }
                perControl.getOrPut(name) { mutableListOf() } += Keyframe(k.frame, SettingValue.Numeric(value))
            }
        }
        if (request.recordedDeflicker.offsets.isNotEmpty()) {
            if ("exposure" !in byName) throw InputError("the recorded deflicker correction needs an exposure control, and this engine has none")
            perControl.getOrPut("exposure") { mutableListOf() }
        }
        if (request.deflicker != null) {
            if ("exposure" !in byName) throw InputError("--deflicker requires an exposure control")
            perControl.getOrPut("exposure") { mutableListOf() }
        }
        val keys = ArrayList<ControlKey>()
        val lists = ArrayList<Keyframes>()
        val ranges = LinkedHashMap<String, ClosedFloatingPointRange<Double>>()
        val engineKeys = LinkedHashMap<String, String>()
        for ((name, list) in perControl) {
            val spec = byName.getValue(name)
            val key = ControlKey(name, spec.interpolation, SettingValue.Numeric(spec.default))
            keys += key
            try {
                if (list.isNotEmpty()) lists += Keyframes(key, list)
            } catch (e: IllegalArgumentException) {
                throw InputError(e.message.orEmpty())
            }
            ranges[name] = spec.min..spec.max
            engineKeys[name] = spec.key
        }
        return Plan(SettingsLayers(keyframes = KeyframeLayer(lists), deflicker = request.recordedDeflicker), keys, ranges, engineKeys)
    }

    /**
     * On first use of an engine version (or when its stored result is not a pass) runs the bit-depth and settings
     * checks and stores the result. Returns false, after explaining, when they do not pass.
     */
    private suspend fun checkEngine(wiring: Wiring, store: VerificationStore, engine: RawEngine, version: String, finals: FinalsRef, samples: List<Path>, directory: Path, format: PhotoFormat): Boolean {
        val verifier: EngineVerifier = wiring.verifier(store)
        var found = store.lookup(finals.id, finals.version)
        if (found == null || !found.allows(format)) {
            out("Checking ${finals.id} ${finals.version} for the first time: ${if (format.bitsPerSample == 16) "16-bit output and " else ""}working settings (four test renders)")
            try {
                // A frame that is blown out or black cannot show 16 bits or a setting at work, and says nothing
                // about the engine. Try the next sample then; a real failure stops at once.
                for (sample in samples) {
                    val result = withContext(Dispatchers.IO) { verifier.verify(engine, version, sample) }
                    found = result
                    if (result.bitDepth != BitDepthVerdict.INCONCLUSIVE && result.settings != SettingsVerdict.INCONCLUSIVE) break
                }
            } finally {
                withContext(NonCancellable) { removeRunDirectory(directory) }
            }
        }
        val record = found!!
        if (record.allows(format)) return true
        err("Error: ${finals.id} ${finals.version} did not pass its checks on this machine, so no render was started.")
        if (format.bitsPerSample == 16) err("  16-bit check: ${record.bitDepth}. ${record.bitDepthMessage}")
        err("  Settings check: ${record.settings}. ${record.settingsMessage}")
        err("The result is stored; the checks run again at the next render until they pass.")
        return false
    }

    private fun reportIssues(issues: List<ImportIssue>): Flagged {
        val byKind = issues.groupBy { it.kind }
        for ((kind, list) in byKind) {
            val title = when (kind) {
                IssueKind.UNREADABLE -> "could not be read and are left out"
                IssueKind.MIXED_CAMERA -> "come from a different camera than most frames"
                IssueKind.MIXED_SIZE -> "have a different size than most frames"
                IssueKind.NO_CAPTURE_TIME -> "have no capture time and are placed last, by name"
            }
            err("Warning: ${list.size} files $title:")
            for (i in list.take(MAX_LISTED)) err("  ${i.fileName}: ${i.detail}")
            if (list.size > MAX_LISTED) err("  and ${list.size - MAX_LISTED} more")
        }
        return Flagged(byKind[IssueKind.UNREADABLE]?.size ?: 0)
    }

    private fun reportClamps(clamps: List<Clamp>) {
        err("Warning: ${clamps.size} values were outside the engine's range and were clamped:")
        for (c in clamps.take(MAX_LISTED)) err("  frame ${c.frame} ${c.control}: ${plain(c.requested)} became ${plain(c.used)}")
        if (clamps.size > MAX_LISTED) err("  and ${clamps.size - MAX_LISTED} more")
    }

    /** Removes a cancelled render's directory unless it holds finished chunks that a later run can continue from. */
    private fun keepOrRemove(directory: Path): Boolean {
        val read = RenderJournal.read(directory)
        if (read is RenderJournal.Read.Found && read.journal.chunks.isNotEmpty()) return true
        removeRunDirectory(directory)
        return false
    }

    @OptIn(ExperimentalPathApi::class)
    private fun removeRunDirectory(directory: Path) {
        try {
            directory.deleteRecursively()
        } catch (_: IOException) {
        }
    }

    companion object {
        private const val MAX_LISTED = 10
        private const val FALLBACK_WIDTH = 8000
        private const val FALLBACK_HEIGHT = 6000

        /** The first, middle and last frame of the render, which the engine check tries in turn. */
        fun samplesOf(sources: List<Path>): List<Path> =
            listOf(sources.first(), sources[sources.size / 2], sources.last()).distinct()

        fun plain(v: Double): String = if (v == Math.rint(v) && Math.abs(v) < 1e9) v.toLong().toString() else "%.3f".format(java.util.Locale.ROOT, v).trimEnd('0')

        fun progress(done: Int, total: Int, elapsedNanos: Long): String {
            val percent = if (total == 0) 100 else done * 100 / total
            val left = if (done <= 0 || done >= total) "" else {
                val seconds = (elapsedNanos / 1e9 / done * (total - done)).toLong()
                ", about ${duration(seconds)} left"
            }
            return "Frames $done of $total ($percent%)$left"
        }

        fun duration(seconds: Long): String = when {
            seconds >= 3600 -> "${seconds / 3600} h ${seconds % 3600 / 60} min"
            seconds >= 60 -> "${seconds / 60} min ${seconds % 60} s"
            else -> "$seconds s"
        }

        /** Refuses a photo folder that exists or is in the source folder (by real path), or has nowhere to go. */
        fun checkPhotosDir(dir: Path, source: Path): Path {
            val absolute = dir.toAbsolutePath()
            val name = absolute.fileName?.toString() ?: throw InputError("--photos-dir needs a new folder name: $dir")
            val parent = absolute.parent
            if (parent == null || !Files.isDirectory(parent)) throw InputError("The folder for --photos-dir does not exist: $parent")
            val realParent = parent.toRealPath()
            if (realParent.startsWith(source)) {
                throw InputError("--photos-dir $dir is inside the source folder $source. Keylapse never writes there; choose another folder.")
            }
            if (Files.exists(absolute, NOFOLLOW_LINKS)) throw InputError("--photos-dir already exists and is not replaced: $dir")
            return realParent.resolve(name)
        }

        /** The source folder as a real path, or an error. */
        fun checkFolder(folder: Path): Path {
            if (!Files.isDirectory(folder)) throw InputError("The source folder does not exist or is not a folder: $folder")
            return folder.toRealPath()
        }

        /** Refuses an output that is in the source folder, already exists or has nowhere to go. */
        fun checkOutput(out: Path, source: Path): Path {
            val absolute = out.toAbsolutePath()
            val name = absolute.fileName?.toString().orEmpty()
            if (!name.endsWith(".mov", ignoreCase = true)) throw InputError("--out must be a .mov file: $out")
            val parent = absolute.parent
            if (parent == null || !Files.isDirectory(parent)) throw InputError("The folder for --out does not exist: $parent")
            val realParent = parent.toRealPath()
            if (realParent.startsWith(source)) {
                throw InputError("--out $out is inside the source folder $source. Keylapse never writes there; choose another folder.")
            }
            if (Files.exists(absolute, NOFOLLOW_LINKS)) throw InputError("--out already exists and is not replaced: $out")
            return realParent.resolve(name)
        }
    }
}
