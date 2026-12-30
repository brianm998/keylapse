package io.github.brianm998.keylapse.app.state

import io.github.brianm998.keylapse.app.playback.PreviewJobs
import io.github.brianm998.keylapse.app.ui.export.ExportPreset
import io.github.brianm998.keylapse.app.ui.export.WidthChoice
import io.github.brianm998.keylapse.app.ui.export.durationText
import io.github.brianm998.keylapse.app.ui.export.lengthText
import io.github.brianm998.keylapse.app.ui.export.rateText
import io.github.brianm998.keylapse.app.ui.export.sizeText
import io.github.brianm998.keylapse.engine.FrameJob
import io.github.brianm998.keylapse.engine.PhotoFormat
import io.github.brianm998.keylapse.project.Project
import io.github.brianm998.keylapse.project.RenderEntry
import io.github.brianm998.keylapse.project.RenderFingerprint
import io.github.brianm998.keylapse.project.RenderRecordStore
import io.github.brianm998.keylapse.project.WorkingFolder
import io.github.brianm998.keylapse.render.ChunkPlan
import io.github.brianm998.keylapse.render.DiskSpace
import io.github.brianm998.keylapse.render.FinalRender
import io.github.brianm998.keylapse.render.MissingFrame
import io.github.brianm998.keylapse.render.PhotoFiles
import io.github.brianm998.keylapse.render.RenderEvent
import io.github.brianm998.keylapse.render.RenderJournal
import io.github.brianm998.keylapse.render.SaveMode
import io.github.brianm998.keylapse.verify.EngineKind
import io.github.brianm998.keylapse.verify.EngineOption
import io.github.brianm998.keylapse.verify.VerificationStore
import io.github.brianm998.keylapse.video.FrameRate
import io.github.brianm998.keylapse.video.VideoSize
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.util.Properties
import kotlin.coroutines.CoroutineContext
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively

/** What the user chose in the export dialog. */
data class ExportForm(
    val preset: ExportPreset = ExportPreset.SHARING,
    /** First frame, 1-based. */
    val first: Int = 1,
    /** Last frame, 1-based; 0 means the last frame of the sequence. */
    val last: Int = 0,
    val rate: FrameRate = FrameRate(24),
    val width: WidthChoice = WidthChoice.PresetDefault,
    val folder: String = "",
    val fileName: String = "",
    /** The photo format chosen; null means none was chosen, so the engine's default is used. */
    val photoFormat: PhotoFormat? = null,
    /** What to keep: the video (default), the photos or both. */
    val save: SaveMode = SaveMode.VIDEO,
    /** The folder the new photo folder goes in, and the new folder's name. */
    val photosFolder: String = "",
    val photosName: String = "",
)

/** One of the photo formats in the dialog: the space one chunk needs, or why it cannot be chosen. */
data class FormatChoice(
    val format: PhotoFormat,
    val title: String,
    /** Temporary working space for one chunk of photos plus the video copies; null when it cannot be worked out. */
    val spaceBytes: Long?,
    /** All the photos of the export, kept in the photo folder; null when it cannot be worked out. */
    val photoBytes: Long? = null,
    /** Why this format cannot be chosen with the engine in use; null when it can. */
    val unavailable: String?,
) {
    val available: Boolean get() = unavailable == null
}

/** What the choices come to, worked out from the open sequence and the engine. [problems] stop the start. */
data class ExportSummary(
    val frames: Int = 0,
    val firstFrame: Int = 1,
    val lastFrame: Int = 0,
    val lengthSeconds: Double = 0.0,
    val lengthText: String = "",
    val size: VideoSize? = null,
    val estimatedBytes: Long = 0,
    /** "16-bit", "8-bit final" or "not checked yet", with what it means. */
    val bitDepthText: String = "",
    /** Set when the final bit depth is not a checked 16: said before starting. */
    val bitDepthWarning: String? = null,
    val photoshopNotice: String? = null,
    /** The photo format the export will use: the choice, or the default when none was chosen or it is not available. */
    val photoFormat: PhotoFormat = PhotoFormat.TIFF16,
    val formatChoices: List<FormatChoice> = emptyList(),
    /** Said when a remembered format cannot be used with this engine and the default is used instead. */
    val formatNotice: String? = null,
    val technical: String = "",
    val destination: Path? = null,
    /** The new folder the photos will be saved in, when they are saved. */
    val photosDestination: Path? = null,
    val problems: List<String> = emptyList(),
) {
    val canStart: Boolean get() = problems.isEmpty()
}

/** Where an export stands. Only one runs at a time. */
sealed interface ExportRun {
    data object Idle : ExportRun

    /** Before the first frame: the engine's 16-bit check, or reading the plan. */
    data class Checking(val what: String) : ExportRun

    data class Running(
        val done: Int,
        val total: Int,
        val failed: List<MissingFrame>,
        val secondsLeft: Long?,
        val note: String?,
        val continued: Boolean,
    ) : ExportRun {
        val fraction: Float get() = if (total <= 0) 0f else (done.toFloat() / total).coerceIn(0f, 1f)
    }

    /** [file] is the video and [photos] the photo folder; each is null when it was not saved. */
    data class Finished(val file: Path?, val frames: Int, val photos: Path? = null) : ExportRun

    /**
     * Some frames could not be made. Nothing was written to the destination. [file] is the partial video, if any;
     * [photos] is the incomplete photo set, which keeps its temporary name.
     */
    data class Incomplete(val file: Path?, val missing: List<MissingFrame>, val total: Int, val photos: Path? = null) : ExportRun

    /** [canContinue]: finished chunks are kept. [canRestart]: the earlier work does not fit and can be discarded. */
    data class Failed(val reason: String, val canContinue: Boolean = false, val canRestart: Boolean = false) : ExportRun

    data class Cancelled(val canContinue: Boolean, val done: Int) : ExportRun
}

/** An export that stopped with finished chunks, found when the sequence is opened again. */
data class ResumeOffer(val form: ExportForm, val chunks: Int, val frames: Int, val total: Int, val engine: String = "") {
    val text: String
        get() = "An export of $total frames with ${ExportController.engineName(engine)} was stopped after $frames of them ($chunks finished chunks). " +
            "Continue from there, or leave it?"
}

/**
 * The export of the open sequence. It reads the choices, checks everything it can before rendering, and then runs the
 * render in the background through [FinalRender]; the views only show [run]. The project is read once at the start, so
 * edits made while it runs change nothing in it.
 */
class ExportController(
    private val scope: CoroutineScope,
    private val session: Session,
    private val ioContext: CoroutineContext = Dispatchers.IO,
    private val nanoTime: () -> Long = System::nanoTime,
    private val home: Path = Path.of(System.getProperty("user.home")),
    /** True on macOS, where Photoshop may ask for Automation access. */
    private val mac: Boolean = System.getProperty("os.name").orEmpty().contains("Mac", ignoreCase = true),
) {
    private val app = session.app
    private val engines = session.engines
    private val wiring = session.wiring

    private val _form = MutableStateFlow(ExportForm())
    private val _summary = MutableStateFlow(ExportSummary(problems = listOf("Open a sequence first.")))
    private val _run = MutableStateFlow<ExportRun>(ExportRun.Idle)
    private val _dialog = MutableStateFlow(false)
    private val _offer = MutableStateFlow<ResumeOffer?>(null)
    private val _offers = MutableStateFlow<List<ResumeOffer>>(emptyList())
    private val _quitAsk = MutableStateFlow(false)
    private val log = ArrayDeque<String>()

    val form: StateFlow<ExportForm> = _form
    val summary: StateFlow<ExportSummary> = _summary
    val run: StateFlow<ExportRun> = _run
    val dialogOpen: StateFlow<Boolean> = _dialog
    /** The first stopped export; [resumeOffers] has all of them, one for each engine. */
    val resumeOffer: StateFlow<ResumeOffer?> = _offer
    val resumeOffers: StateFlow<List<ResumeOffer>> = _offers
    val quitAsk: StateFlow<Boolean> = _quitAsk

    @Volatile
    private var job: Job? = null

    @Volatile
    private var journal: Path? = null

    @Volatile
    private var lastForm: ExportForm? = null

    /** The engine of the export that runs or ran last, so cancel and discard act on its files only. */
    @Volatile
    private var activeEngine: String? = null

    @Volatile
    private var lastEngine: String? = null

    /** The names the controller made itself, and what they were made from; a name equal to its own is not edited by the user. */
    private var autoFile: String? = null
    private var autoPhotos: String? = null
    private var autoKey: Pair<String, String>? = null

    val isRunning: Boolean get() = _run.value.let { it is ExportRun.Checking || it is ExportRun.Running }

    init {
        scope.launch { _run.collect { app.setExporting(isRunning) } }
        scope.launch { engines.status.collect { recompute() } }
    }

    // ---- the dialog ----

    fun open() {
        val seq = app.sequence.value
        var f = _form.value
        if (seq != null && f.folder.isBlank()) {
            val movies = home.resolve("Movies")
            f = f.copy(folder = (if (Files.isDirectory(movies)) movies else home).toString())
        }
        if (seq != null && f.photosFolder.isBlank()) {
            val pictures = home.resolve("Pictures")
            f = f.copy(photosFolder = (if (Files.isDirectory(pictures)) pictures else home).toString())
        }
        if (seq != null) f = withDefaultNames(f, seq.project)
        if (!isRunning && _run.value !is ExportRun.Idle) _run.value = ExportRun.Idle
        // The project remembers the format; a form carried over from another project must not leak into this one.
        if (seq != null && !isRunning) f = f.copy(photoFormat = rememberedFormat(seq.project))
        _form.value = f
        _dialog.value = true
        recompute()
    }

    fun close() {
        _dialog.value = false
    }

    fun update(change: (ExportForm) -> ExportForm) {
        _form.value = change(_form.value)
        recompute()
    }

    /** Chooses the photo format and remembers it in the project. This is not an edit and not an undo step. */
    fun choosePhotoFormat(format: PhotoFormat) {
        _form.value = _form.value.copy(photoFormat = format)
        app.setExportPhotoFormat(format.name)
        recompute()
    }

    private fun rememberedFormat(project: Project): PhotoFormat? =
        project.exportPhotoFormat?.let { name -> PhotoFormat.entries.firstOrNull { it.name == name } }

    /** Back to the choices after a result has been read. */
    fun dismissResult() {
        if (!isRunning) _run.value = ExportRun.Idle
        recompute()
    }

    private fun baseName(project: Project) = Path.of(project.sourceFolder).fileName?.toString() ?: "timelapse"

    /** The engine the next export would use; null when none is known yet. */
    private fun currentEngine(): String? = engines.status.value.let { it.installed?.id ?: it.option?.engine?.id }

    /**
     * Default names hold the engine id (`Harbour-rawtherapee.mov`). A name the user has not edited follows a change of
     * engine; an edited name is never changed.
     */
    private fun withDefaultNames(form: ExportForm, project: Project, fillBlank: Boolean = true): ExportForm {
        val engine = currentEngine()
        val base = baseName(project) + (engine?.let { "-$it" } ?: "")
        val key = (engine ?: "") to base
        var f = form
        val changed = autoKey != key
        if ((fillBlank && f.fileName.isBlank()) || (changed && f.fileName == autoFile)) {
            autoFile = freeName(f.folder, base)
            f = f.copy(fileName = autoFile!!)
        }
        if ((fillBlank && f.photosName.isBlank()) || (changed && f.photosName == autoPhotos)) {
            autoPhotos = freePhotosName(f.photosFolder, base)
            f = f.copy(photosName = autoPhotos!!)
        }
        autoKey = key
        return f
    }

    private fun freeName(folder: String, base: String): String {
        val dir = runCatching { Path.of(folder) }.getOrNull()
        var name = "$base.mov"
        var n = 2
        while (dir != null && Files.exists(dir.resolve(name), NOFOLLOW_LINKS)) name = "$base $n.mov".also { n++ }
        return name
    }

    private fun freePhotosName(folder: String, base: String): String {
        val dir = runCatching { Path.of(folder) }.getOrNull()
        var name = "$base photos"
        var n = 2
        while (dir != null && Files.exists(dir.resolve(name), NOFOLLOW_LINKS)) name = "$base photos $n".also { n++ }
        return name
    }

    private fun nativeSize(project: Project, frame: Int): VideoSize {
        val info = session.details.value?.infos?.get(project.frames.getOrNull(frame - 1)?.name)
        val w = info?.width
        val h = info?.height
        return if (w != null && h != null && w > 0 && h > 0) VideoSize(w, h) else VideoSize(FALLBACK_WIDTH, FALLBACK_HEIGHT)
    }

    fun recompute() {
        val project = app.sequence.value?.project
        if (project != null && _form.value.let { it.folder.isNotBlank() }) {
            val named = withDefaultNames(_form.value, project, fillBlank = false)
            if (named != _form.value) _form.value = named
        }
        _summary.value = if (project == null) ExportSummary(problems = listOf("Open a sequence first.")) else summarize(project, _form.value, engines.status.value)
    }

    private fun workRoot(project: Project): Path = wiring.workBase.toAbsolutePath().resolve(Session.workName(Path.of(project.sourceFolder)))

    /** The finished chunks of [engine]'s export of this sequence; other engines have other directories. */
    private fun journalDirectory(project: Project, source: Path, engine: String): Path =
        RenderJournal.runDirectory(workRoot(project).resolve("segments"), source, engine)

    private fun requestFile(project: Project, engine: String): Path = workRoot(project).resolve("export-request-$engine.properties")

    /** The request file the old scheme kept, one per sequence. It belongs to the engine its journal names. */
    private fun legacyRequestFile(project: Project): Path = workRoot(project).resolve(REQUEST_FILE)

    private fun legacyEngine(project: Project, source: Path?): String? =
        source?.let { RenderJournal.legacyEngine(RenderJournal.legacyRunDirectory(workRoot(project).resolve("segments"), it)) }

    /** Removes [engine]'s request file, and the old one when that is [engine]'s. */
    private fun deleteRequest(project: Project, engine: String) {
        Files.deleteIfExists(requestFile(project, engine))
        val source = runCatching { Path.of(project.sourceFolder).toRealPath() }.getOrNull()
        if (legacyEngine(project, source) == engine) Files.deleteIfExists(legacyRequestFile(project))
    }

    private fun nearestExisting(path: Path): Path {
        var p: Path? = path.toAbsolutePath()
        while (p != null && !Files.exists(p)) p = p.parent
        return p ?: path.toAbsolutePath().root ?: path
    }

    /** Checks the choices against the sequence, the engine, the destination and the disk. Reads files, writes none. */
    internal fun summarize(project: Project, form: ExportForm, status: EngineStatus): ExportSummary {
        val problems = ArrayList<String>()
        val count = project.frames.size
        val first = form.first
        val last = if (form.last <= 0) count else form.last
        val rangeOk = first in 1..count && last in first..count
        if (!rangeOk) problems += "The frame range must lie within frames 1 to $count, first before last."
        val frames = if (rangeOk) last - first + 1 else 0
        val native = nativeSize(project, if (rangeOk) first else 1)
        val settings = form.preset.settings(native.width, form.width)
        // Photos are always full size, so the video size and its choices matter only when a video is saved.
        val save = form.save
        val size = if (!save.video) null else try {
            settings.outputSize(native.width, native.height)
        } catch (e: IllegalArgumentException) {
            problems += e.message ?: "That size is not possible."
            null
        }
        val seconds = frames.toDouble() * form.rate.denominator / form.rate.numerator
        val estimated = if (size != null) form.preset.estimatedBytes(size, frames) else 0L

        // The photo format: what the engine can make, then the choice or the default.
        val option = status.option
        val unavailable = unavailableFormats(option)
        val default = if (unavailable[PhotoFormat.TIFF16] == null) PhotoFormat.TIFF16 else PhotoFormat.TIFF8
        val chosen = form.photoFormat
        val format = chosen?.takeIf { unavailable[it] == null } ?: default
        val formatNotice = if (chosen != null && unavailable[chosen] != null) {
            "Your earlier choice, ${formatTitle(chosen)}, is not available with this engine (${unavailable[chosen]}), so ${formatTitle(default)} is used."
        } else null
        val sixteen = format.bitsPerSample == 16

        // The final bit depth, and what the user must know before starting.
        var depthText = ""
        var depthWarning: String? = null
        var photoshop: String? = null
        if (option == null || status.installed == null) {
            problems += status.problem ?: "No engine is ready yet."
        } else {
            val engine = if (option.engine == EngineKind.ADOBE) "Adobe" else "RawTherapee"
            when (val depth = if (sixteen) status.bitDepth else BitDepth.EightBit) {
                BitDepth.Verified16 -> depthText = "Final bit depth: 16-bit. $engine ${status.installed.version} passed the check on this machine."
                BitDepth.EightBit -> {
                    depthText = "Final bit depth: 8-bit final" + if (format == PhotoFormat.JPEG) " (JPEG)." else " (TIFF)."
                    depthWarning = "This is an 8-bit final: the photos are developed to 8 bits before the video is made, " +
                        "so gradients such as skies can show banding." +
                        // Only when the engine left no other choice; someone who chose 8-bit is not told to install Photoshop.
                        if (chosen == null && option.isEightBitFinal) " Install Photoshop for 16-bit." else ""
                }
                BitDepth.Checking -> {
                    depthText = "Final bit depth: being checked."
                    problems += "The engine's 16-bit check is still running. Start the export when it has finished."
                }
                is BitDepth.CheckFailed -> {
                    depthText = "Final bit depth: not 16-bit."
                    problems += "$engine ${status.installed.version} did not pass the 16-bit check: ${depth.message}"
                }
                BitDepth.NotChecked, null -> {
                    depthText = "Final bit depth: not checked yet."
                    depthWarning = "$engine ${status.installed.version} has not been checked on this machine, so it is not called 16-bit yet. " +
                        "Keylapse checks it on your first photo when the export starts, which takes a moment, and stops if it does not pass."
                }
            }
            if (option.engine == EngineKind.ADOBE && !option.isEightBitFinal) {
                photoshop = "Keylapse will open Photoshop to render your frames and will keep it busy until the export ends." +
                    if (mac) " macOS may ask for Automation access." else ""
            }
        }
        status.versionChange?.let { problems += "The engine was updated to ${it.installed.version}. Accept or decline that in the Engine panel before exporting." }

        // Destination: never the source folder, never an existing file.
        var destination: Path? = null
        val source = runCatching { Path.of(project.sourceFolder).toRealPath() }.getOrNull()
        if (source == null) {
            problems += "The source folder is not there, so the photos cannot be rendered."
        }
        if (!save.video) {
            // No video: nothing to choose here.
        } else if (form.folder.isBlank() || form.fileName.isBlank()) {
            problems += "Choose where to save the video."
        } else {
            val folder = runCatching { Path.of(form.folder).toAbsolutePath() }.getOrNull()
            val name = form.fileName.trim().let { if (it.endsWith(".mov", ignoreCase = true)) it else "$it.mov" }
            if (folder == null || runCatching { Path.of(name).fileName.toString() }.getOrNull() != name) {
                problems += "That folder or file name cannot be used."
            } else if (!Files.isDirectory(folder)) {
                problems += "The folder $folder does not exist."
            } else {
                val real = folder.toRealPath()
                destination = real.resolve(name)
                if (source != null && real.startsWith(source)) {
                    problems += "That is your photo folder. Keylapse never writes there; choose another folder."
                } else if (Files.exists(destination, NOFOLLOW_LINKS)) {
                    problems += "$name already exists in that folder and is not replaced. Choose another name."
                }
            }
        }

        // The photo folder: new, never in the source folder, never an existing one.
        var photosDestination: Path? = null
        if (save.photos) {
            val name = form.photosName.trim()
            val parent = runCatching { Path.of(form.photosFolder).toAbsolutePath() }.getOrNull()
            if (form.photosFolder.isBlank() || name.isBlank()) {
                problems += "Choose a new folder for the photos."
            } else if (parent == null || runCatching { Path.of(name).fileName.toString() }.getOrNull() != name) {
                problems += "That photo folder or its name cannot be used."
            } else if (!Files.isDirectory(parent)) {
                problems += "The folder $parent does not exist."
            } else {
                val real = parent.toRealPath()
                photosDestination = real.resolve(name)
                if (source != null && real.startsWith(source)) {
                    problems += "That is your photo folder. Keylapse never writes there; choose another place for the exported photos."
                } else if (Files.exists(photosDestination, NOFOLLOW_LINKS)) {
                    problems += "$name already exists in that folder and is not replaced. Choose another name."
                }
            }
        }

        // Disk space, before any rendering.
        var spaces: Map<PhotoFormat, Long> = emptyMap()
        var photoSpaces: Map<PhotoFormat, Long> = emptyMap()
        if (frames > 0 && (size != null || !save.video)) {
            val plan = ChunkPlan(listOf(FrameJob(Path.of("x"), first, emptyMap())) + (first + 1..last).map { FrameJob(Path.of("x"), it, emptyMap()) }, native.width, native.height)
            fun need(f: PhotoFormat) = try {
                DiskSpace.requiredBytes(plan, settings, f, save)
            } catch (e: ArithmeticException) {
                Long.MAX_VALUE
            }
            fun photoNeed(f: PhotoFormat) = try {
                DiskSpace.photoBytes(plan, f)
            } catch (e: ArithmeticException) {
                Long.MAX_VALUE
            }
            val photoTotal = if (save.photos) photoNeed(format) else 0L
            val work = nearestExisting(workRoot(project))
            val photoParent = photosDestination?.parent
            // The photos and the working files may share a disk: then one budget has to hold both.
            val shared = photoParent != null && PhotoFiles.sameVolume(work, photoParent)
            val extra = if (shared) photoTotal else 0L
            fun plus(a: Long, b: Long) = if (a > Long.MAX_VALUE - b) Long.MAX_VALUE else a + b
            val required = plus(need(format), extra)
            spaces = PhotoFormat.entries.associateWith { need(it) }
            photoSpaces = PhotoFormat.entries.associateWith { photoNeed(it) }
            val free = wiring.disk.availableBytes(work)
            if (free < required) {
                problems += "Not enough free disk space for the working files${if (shared) " and the photos" else ""}: about ${sizeText(required)} are needed on ${tilde(work)} and ${sizeText(free)} are free."
            }
            if (photoParent != null && !shared) {
                val room = wiring.disk.availableBytes(photoParent)
                if (room < photoTotal) problems += "Not enough free disk space for the photos: about ${sizeText(photoTotal)} are needed in ${tilde(photoParent)} and ${sizeText(room)} are free."
            }
            destination?.parent?.let { folder ->
                val room = wiring.disk.availableBytes(folder)
                if (room < estimated) problems += "Not enough free disk space for the video: about ${sizeText(estimated)} are needed in ${tilde(folder)} and ${sizeText(room)} are free."
            }
        }

        val frameText = if (frames == 0) "" else "$frames frames at ${rateText(form.rate)} fps = ${lengthText(seconds)}"
        return ExportSummary(
            frames = frames, firstFrame = first, lastFrame = last, lengthSeconds = seconds, lengthText = frameText,
            size = size, estimatedBytes = estimated, bitDepthText = depthText, bitDepthWarning = depthWarning,
            photoshopNotice = photoshop, photoFormat = format, formatNotice = formatNotice,
            formatChoices = PhotoFormat.entries.map { FormatChoice(it, formatTitle(it), spaces[it], photoSpaces[it], unavailable[it]) },
            technical = form.preset.technical, destination = destination, photosDestination = photosDestination, problems = problems,
        )
    }

    /** Each photo format the engine cannot make, with the reason in words for the user. */
    private fun unavailableFormats(option: EngineOption?): Map<PhotoFormat, String> {
        if (option == null) return emptyMap()
        val supported = runCatching { wiring.engineFor(option, wiring.workBase.resolve("engine-probe")).supportedFormats() }
            .getOrDefault(PhotoFormat.entries.toSet())
        return PhotoFormat.entries.filter { it !in supported }.associateWith {
            if (it.bitsPerSample == 16 && option.engine == EngineKind.ADOBE) "16-bit needs Photoshop" else "this engine cannot make it"
        }
    }

    private fun tilde(path: Path): String = Diagnostics.shorten(path.toString(), listOf(home.toString()))

    // ---- running ----

    /** Starts the export of the current choices from the beginning, discarding any earlier unfinished one. */
    fun start(): Job? {
        recompute()
        return if (_summary.value.canStart) begin(_form.value, restart = true) else null
    }

    /** Continues the stopped export that [resumeOffer] describes, from its last finished chunk. */
    fun resume(offer: ResumeOffer? = null): Job? {
        val chosen = offer ?: _offer.value
        return if (chosen != null) begin(chosen.form, restart = false, engine = chosen.engine.ifBlank { null })
        else lastForm?.let { begin(it, restart = false, engine = lastEngine) }
    }

    /** Starts again from the beginning with the choices of the last export; for an earlier export that cannot be continued. */
    fun restart(): Job? = lastForm?.let { begin(it, restart = true, engine = lastEngine) }
        ?: _offer.value?.let { begin(it.form, restart = true, engine = it.engine.ifBlank { null }) }

    /** [engine]: the engine the export must be made with (a continued export); null means the one in use. */
    private fun begin(form: ExportForm, restart: Boolean, engine: String? = null): Job? {
        if (isRunning || app.sequence.value == null) return null
        lastForm = form
        lastEngine = engine
        activeEngine = engine
        // Only the offer being continued goes; the others stay.
        val going = _offers.value.firstOrNull { it.engine == (engine ?: "") && it.form == form }
        if (going != null) setOffers(_offers.value - going) else if (restart) setOffers(_offers.value.filter { it.engine != (engine ?: currentEngine()) })
        _form.value = form
        _dialog.value = true
        _run.value = ExportRun.Checking("Getting ready")
        val started = scope.launch(ioContext) {
            try {
                execute(form, restart, engine)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                note("Failed: ${e.message ?: e.javaClass.simpleName}")
                _run.value = ExportRun.Failed("The export could not be done: ${e.message ?: e.javaClass.simpleName}", canContinue = hasFinishedChunks())
            }
        }
        started.invokeOnCompletion { if (it is CancellationException) afterCancel() }
        job = started
        return started
    }

    /** Stops the export. Finished chunks stay, so it can be continued. */
    fun cancel() {
        job?.cancel()
    }

    private fun setOffers(list: List<ResumeOffer>) {
        _offers.value = list
        _offer.value = list.firstOrNull()
    }

    private fun hasFinishedChunks(): Boolean {
        val dir = journal ?: return false
        return (RenderJournal.read(dir) as? RenderJournal.Read.Found)?.journal?.chunks?.isNotEmpty() == true
    }

    private fun afterCancel() {
        val keep = hasFinishedChunks()
        val done = (_run.value as? ExportRun.Running)?.done ?: 0
        if (!keep) discardFiles()
        note("Cancelled; ${if (keep) "finished chunks are kept" else "nothing was kept"}")
        _run.value = ExportRun.Cancelled(keep, done)
    }

    @OptIn(ExperimentalPathApi::class)
    private fun discardFiles() {
        val project = app.sequence.value?.project ?: return
        try {
            journal?.deleteRecursively()
            activeEngine?.let { deleteRequest(project, it) }
        } catch (_: IOException) {
        }
        journal = null
    }

    private suspend fun execute(form: ExportForm, restart: Boolean, wanted: String?) {
        note("Export started${if (restart) "" else " (continuing)"}")
        val status = engines.refresh()
        val seq = app.sequence.value ?: return fail("No sequence is open.")
        val project = seq.project // from here on, edits do not change this export
        val summary = summarize(project, form, status)
        if (summary.problems.isNotEmpty()) return fail(summary.problems.joinToString(" "))
        val option = checkNotNull(status.option)
        val format = summary.photoFormat
        val installed = checkNotNull(status.installed)
        if (wanted != null && installed.id != wanted) {
            return fail("This export was made with ${engineName(wanted)}, but the sequence uses ${engineName(installed.id)}. Switch the sequence to ${engineName(wanted)} to continue it.")
        }
        activeEngine = installed.id
        val target = if (form.save.video) checkNotNull(summary.destination) else null
        val photosTarget = if (form.save.photos) checkNotNull(summary.photosDestination) else null
        val source = Path.of(project.sourceFolder).toRealPath()
        val work = WorkingFolder.create(wiring.workBase, Session.workName(Path.of(project.sourceFolder)), source)
        val verifyFolder = work.finals.resolve("verify")

        // The engine-check rule: a stored record that allows this format is enough; otherwise the check runs first.
        val stored = VerificationStore(wiring.verificationFolder).lookup(installed.id, installed.version)
        if (!option.isEightBitFinal && stored?.allows(format) != true) {
            _run.value = ExportRun.Checking("Checking ${installed.id} ${installed.version} on your first photo")
            val sample = session.sampleFile() ?: return fail("The first photo is not in the source folder, so the 16-bit check has no photo to use.")
            val record = try {
                wiring.verifier(VerificationStore(wiring.verificationFolder)).verify(wiring.engineFor(option, verifyFolder), installed.version, sample)
            } finally {
                withContext(NonCancellable) { removeTree(verifyFolder) }
            }
            engines.refresh()
            if (!record.allows(format)) {
                return fail("${installed.id} ${installed.version} did not pass its checks on this machine, so no export was started. ${record.bitDepthMessage}")
            }
        }

        val controls = wiring.engineFor(option, verifyFolder).controls(installed.version)
        val jobFactory = PreviewJobs(project, controls)
        val jobs = (summary.firstFrame..summary.lastFrame).map { jobFactory.job(it) }
        val native = nativeSize(project, summary.firstFrame)
        val plan = ChunkPlan(jobs, native.width, native.height)
        val settings = form.preset.settings(native.width, form.width)
        val dir = journalDirectory(project, source, installed.id)
        journal = dir
        val request = requestFile(project, installed.id)
        writeRequest(request, form.copy(photoFormat = format), installed.id)
        // Work the old scheme left for this engine is now described by the new request file.
        if (legacyEngine(project, source) == installed.id) Files.deleteIfExists(legacyRequestFile(project))
        val render = FinalRender(
            { out -> wiring.engineFor(option, out) }, wiring.encoder, wiring.disk,
            lockedVersion = installed.version, format = format, export = settings, proxyFolder = work.proxies, save = form.save,
        )

        // What this render is of, for the render record: the project as read now, and the frames it covers.
        val fingerprint = RenderFingerprint.of(project, project.engine.id)
        fun remember(complete: Boolean) {
            try {
                RenderRecordStore(session.renderRecordFile(project)).record(
                    RenderEntry(project.engine.id, fingerprint, summary.firstFrame, summary.lastFrame, project.frames.size, complete),
                )
            } catch (e: IOException) {
                note("Could not write the render record: ${e.message}")
            }
        }
        withContext(NonCancellable) { remember(false) }

        val failed = ArrayList<MissingFrame>()
        var done = 0
        var carried = 0
        var continued = false
        var shown: String? = null
        val started = nanoTime()
        fun publish() {
            val fresh = done - carried
            val left = if (fresh <= 0 || done >= jobs.size) null else ((nanoTime() - started) / 1e9 / fresh * (jobs.size - done)).toLong()
            _run.value = ExportRun.Running(done, jobs.size, failed.toList(), left, shown, continued)
        }
        publish()
        render.render(plan, form.rate, target, dir, restart, photosTarget).flowOn(ioContext).collect { event ->
            when (event) {
                is RenderEvent.Started -> { shown = null; publish() }
                is RenderEvent.Resumed -> { continued = true; carried = event.frames; note("Continuing: ${event.chunks} chunks (${event.frames} frames) were already done and were checked"); publish() }
                is RenderEvent.Restarting -> { shown = event.reason; note(event.reason); publish() }
                is RenderEvent.Retrying -> { shown = "Trying ${event.source.fileName} again: ${event.reason}"; note("Retry ${event.source.fileName}: ${event.reason}"); publish() }
                is RenderEvent.Skipped -> {
                    failed += event.frame
                    done++
                    note("Frame ${event.frame.index} (${event.frame.source.fileName}) failed: ${event.frame.reason}")
                    publish()
                }
                is RenderEvent.SegmentReady -> { done += event.frames; shown = null; publish() }
                is RenderEvent.PhotosReady -> { done += event.frames; shown = null; publish() }
                is RenderEvent.Complete -> {
                    val video = event.file
                    val folder = event.photos
                    if (video != null && (!Files.isRegularFile(video, NOFOLLOW_LINKS) || Files.size(video) == 0L)) {
                        note("Reported success but $video is missing or empty")
                        _run.value = ExportRun.Failed("The export reported success but the video ${tilde(video)} is missing or empty. Nothing can be trusted from it.")
                    } else if (folder != null && !photosPresent(folder, jobs.size)) {
                        note("Reported success but $folder does not hold ${jobs.size} photos")
                        _run.value = ExportRun.Failed("The export reported success but the photo folder ${tilde(folder)} does not hold all ${jobs.size} photos. Nothing can be trusted from it.")
                    } else {
                        note("Wrote ${video ?: folder}")
                        _run.value = ExportRun.Finished(video, jobs.size, folder)
                        withContext(NonCancellable) { remember(failed.isEmpty()) }
                        withContext(NonCancellable) { removeTree(dir); deleteRequest(project, installed.id) }
                    }
                }
                is RenderEvent.Incomplete -> {
                    note("Incomplete: ${event.missing.size} of ${jobs.size} frames could not be made")
                    _run.value = ExportRun.Incomplete(event.file, event.missing, jobs.size, event.photos)
                    withContext(NonCancellable) { deleteRequest(project, installed.id) }
                }
                is RenderEvent.ResumeRefused -> {
                    note("Earlier export cannot be continued: ${event.differences.joinToString("; ")}")
                    _run.value = ExportRun.Failed(
                        "The earlier export cannot be continued because " + event.differences.joinToString("; ") + ". Nothing was changed.",
                        canRestart = true,
                    )
                }
                is RenderEvent.Failed -> {
                    note("Failed: ${event.reason}")
                    _run.value = ExportRun.Failed(event.reason, canContinue = hasFinishedChunks())
                }
            }
        }
    }

    private fun photosPresent(folder: Path, count: Int): Boolean =
        Files.isDirectory(folder, NOFOLLOW_LINKS) &&
            Files.newDirectoryStream(folder).use { s -> s.count { Files.isRegularFile(it, NOFOLLOW_LINKS) && Files.size(it) > 0L } } == count

    private fun fail(reason: String) {
        note("Not started: $reason")
        _run.value = ExportRun.Failed(reason)
    }

    @OptIn(ExperimentalPathApi::class)
    private fun removeTree(path: Path) {
        try {
            path.deleteRecursively()
        } catch (_: IOException) {
        }
    }

    // ---- stopped exports ----

    /** Looks for exports of the open sequence that stopped with finished chunks, one for each engine, and offers to continue them. */
    fun checkForResume() {
        val project = app.sequence.value?.project
        if (project == null || isRunning) {
            setOffers(emptyList())
            return
        }
        val source = runCatching { Path.of(project.sourceFolder).toRealPath() }.getOrNull()
        val requests = ArrayList<Pair<String, Path>>()
        val root = workRoot(project)
        if (Files.isDirectory(root)) {
            Files.newDirectoryStream(root, "export-request-*.properties").use { stream ->
                for (file in stream) {
                    val engine = readEngine(file) ?: continue
                    requests += engine to file
                }
            }
        }
        legacyEngine(project, source)?.let { engine ->
            if (Files.exists(legacyRequestFile(project)) && requests.none { it.first == engine }) requests += engine to legacyRequestFile(project)
        }
        val offers = requests.sortedBy { it.first }.mapNotNull { (engine, file) ->
            val form = readRequest(file) ?: return@mapNotNull null
            val found = source?.let { RenderJournal.read(journalDirectory(project, it, engine)) } as? RenderJournal.Read.Found
            if (found == null || found.journal.chunks.isEmpty() || found.journal.fingerprint.engine != engine) return@mapNotNull null
            val chunks = found.journal.chunks
            val last = if (form.last <= 0) project.frames.size else form.last
            ResumeOffer(form, chunks.size, chunks.sumOf { it.frames + it.missing.size }, last - form.first + 1, engine)
        }
        setOffers(offers)
    }

    /** The user does not want the stopped export of [offer] (the first one when none is named): its files are removed, the others stay. */
    fun discardStopped(offer: ResumeOffer? = null) {
        val project = app.sequence.value?.project ?: return
        val chosen = offer ?: _offer.value ?: return
        val source = runCatching { Path.of(project.sourceFolder).toRealPath() }.getOrNull()
        if (source != null && !isRunning) {
            try {
                journalDirectory(project, source, chosen.engine).let { removeTree(it) }
                deleteRequest(project, chosen.engine)
            } catch (_: IOException) {
            }
        }
        setOffers(_offers.value.filter { it.engine != chosen.engine })
        if (!isRunning) _run.value = ExportRun.Idle
    }

    private fun readEngine(file: Path): String? = try {
        val p = Properties()
        Files.newBufferedReader(file).use { p.load(it) }
        p.getProperty("engine")?.takeIf { it.isNotBlank() }
    } catch (e: Exception) {
        null
    }

    private fun writeRequest(file: Path, form: ExportForm, engine: String) {
        val p = Properties()
        p["engine"] = engine
        p["preset"] = form.preset.name
        p["first"] = form.first.toString()
        p["last"] = form.last.toString()
        p["rate"] = "${form.rate.numerator}/${form.rate.denominator}"
        p["width"] = when (val w = form.width) {
            WidthChoice.PresetDefault -> "default"
            WidthChoice.Original -> "original"
            is WidthChoice.Fixed -> w.pixels.toString()
        }
        p["folder"] = form.folder
        p["file"] = form.fileName
        form.photoFormat?.let { p["format"] = it.name }
        p["save"] = form.save.cliName
        p["photosFolder"] = form.photosFolder
        p["photosName"] = form.photosName
        Files.createDirectories(file.parent)
        Files.newBufferedWriter(file).use { p.store(it, "Keylapse export request") }
    }

    private fun readRequest(file: Path): ExportForm? = try {
        val p = Properties()
        Files.newBufferedReader(file).use { p.load(it) }
        ExportForm(
            preset = ExportPreset.valueOf(p.getProperty("preset")),
            first = p.getProperty("first").toInt(),
            last = p.getProperty("last").toInt(),
            rate = FrameRate.parse(p.getProperty("rate")) ?: error("rate"),
            width = when (val w = p.getProperty("width")) {
                "default" -> WidthChoice.PresetDefault
                "original" -> WidthChoice.Original
                else -> WidthChoice.Fixed(w.toInt())
            },
            folder = p.getProperty("folder"),
            fileName = p.getProperty("file"),
            // A request without a format was made before the choice existed: the engine's default then applied.
            photoFormat = p.getProperty("format")?.let { name -> PhotoFormat.entries.firstOrNull { it.name == name } },
            // A request without a choice was made before photos could be saved: it is a video.
            save = p.getProperty("save")?.let { SaveMode.parse(it) } ?: SaveMode.VIDEO,
            photosFolder = p.getProperty("photosFolder").orEmpty(),
            photosName = p.getProperty("photosName").orEmpty(),
        )
    } catch (e: Exception) {
        null
    }

    // ---- quitting ----

    /** True when the app may quit now. During an export it asks first and returns false. */
    fun requestQuit(): Boolean {
        if (!isRunning) return true
        _quitAsk.value = true
        return false
    }

    fun stayOpen() {
        _quitAsk.value = false
    }

    /** Stops the export for quitting; finished chunks stay so the next start can continue. Waits a few seconds at most. */
    fun stopForQuit() {
        val running = job ?: return
        running.cancel()
        runBlocking { withTimeoutOrNull(QUIT_WAIT_MILLIS) { running.join() } }
    }

    // ---- diagnostics ----

    private fun note(text: String) {
        synchronized(log) {
            if (log.size == LOG_LIMIT) log.removeFirst()
            log.addLast(text)
        }
    }

    /** The export's own log and the encoder logs, with the home folder shortened and no photo metadata. */
    fun diagnostics(): String {
        val out = StringBuilder()
        out.appendLine("Keylapse export diagnostics")
        out.appendLine("System: ${System.getProperty("os.name")} ${System.getProperty("os.version")}, Java ${System.getProperty("java.version")}")
        val status = engines.status.value
        out.appendLine("Engine: ${status.installed?.let { "${it.id} ${it.version}" } ?: "none"}, final bit depth: ${status.bitDepth?.text ?: "unknown"}")
        val s = _summary.value
        _form.value.let { f ->
            out.appendLine("Choices: save ${f.save.cliName}, ${f.preset.title}, frames ${s.firstFrame} to ${s.lastFrame} at ${rateText(f.rate)} fps, ${s.size?.let { "${it.width}x${it.height}" } ?: "size unknown"}")
        }
        out.appendLine("State: ${describe(_run.value)}")
        (_run.value as? ExportRun.Running)?.failed?.forEach { out.appendLine("Failed frame ${it.index} ${it.source.fileName}: ${it.reason}") }
        (_run.value as? ExportRun.Incomplete)?.missing?.forEach { out.appendLine("Missing frame ${it.index} ${it.source.fileName}: ${it.reason}") }
        out.appendLine()
        out.appendLine("Events:")
        synchronized(log) { log.forEach { out.appendLine("  $it") } }
        val dir = journal
        if (dir != null && Files.isDirectory(dir)) {
            val logs = try {
                Files.list(dir).use { s2 -> s2.filter { it.fileName.toString().endsWith(".log") }.sorted().toList() }
            } catch (e: IOException) {
                emptyList()
            }
            for (file in logs.takeLast(LOG_FILES)) {
                out.appendLine()
                out.appendLine("${file.fileName}:")
                try {
                    Files.readAllLines(file).takeLast(LOG_LINES).forEach { out.appendLine("  $it") }
                } catch (e: IOException) {
                    out.appendLine("  (cannot be read: ${e.message})")
                }
            }
        }
        return Diagnostics.clean(out.toString(), listOf(home.toString(), System.getProperty("user.home").orEmpty()))
    }

    private fun describe(run: ExportRun): String = when (run) {
        ExportRun.Idle -> "not started"
        is ExportRun.Checking -> "checking: ${run.what}"
        is ExportRun.Running -> "running, ${run.done} of ${run.total} frames, ${run.failed.size} failed"
        is ExportRun.Finished -> "finished, ${run.frames} frames"
        is ExportRun.Incomplete -> "incomplete, ${run.missing.size} of ${run.total} frames missing"
        is ExportRun.Failed -> "failed: ${run.reason}"
        is ExportRun.Cancelled -> "cancelled after ${run.done} frames"
    }

    companion object {
        fun formatTitle(format: PhotoFormat): String = when (format) {
            PhotoFormat.TIFF16 -> "16-bit TIFF"
            PhotoFormat.TIFF8 -> "8-bit TIFF"
            PhotoFormat.JPEG -> "JPEG"
        }

        const val REQUEST_FILE = "export-request.properties"

        /** An engine id in words for the user. */
        fun engineName(id: String): String = when (EngineKind.parse(id)) {
            EngineKind.ADOBE -> "Adobe"
            EngineKind.RAWTHERAPEE -> "RawTherapee"
            null -> id.ifBlank { "an earlier version" }
        }
        private const val FALLBACK_WIDTH = 8000
        private const val FALLBACK_HEIGHT = 6000
        private const val LOG_LIMIT = 500
        private const val LOG_FILES = 4
        private const val LOG_LINES = 200
        private const val QUIT_WAIT_MILLIS = 5_000L

        /** A line for the progress view: "Frame 40 of 120, about 3 min 5 s left". */
        fun progressLine(run: ExportRun.Running): String {
            val left = run.secondsLeft?.let { ", about ${durationText(it)} left" } ?: ""
            return "${run.done} of ${run.total} frames$left"
        }
    }
}

/** Makes a log safe to paste into a bug report: the home folder is shortened and photo metadata is dropped. */
object Diagnostics {
    private val metadataKey = Regex(
        "^\\s*(make|model|serial\\w*|lens\\w*|gps\\w*|artist|copyright|owner\\w*|datetime\\w*|create_?date|creation_time|" +
            "iso|exposure\\w*|fnumber|focal\\w*|software|comment|description)\\s*[:=]",
        RegexOption.IGNORE_CASE,
    )

    fun shorten(text: String, homes: List<String>): String {
        var out = text
        for (h in homes.filter { it.length > 1 }.distinct().sortedByDescending { it.length }) {
            out = out.replace(h, "~")
            val slashed = h.replace('\\', '/')
            if (slashed != h) out = out.replace(slashed, "~")
        }
        return out
    }

    /** Removes `Metadata:` blocks (as FFmpeg prints them) and lines that look like photo metadata, then shortens paths. */
    fun clean(text: String, homes: List<String>): String {
        val kept = ArrayList<String>()
        var skipIndent = -1
        for (line in text.lines()) {
            val content = line.trimStart().removePrefix("out|").removePrefix("err|")
            val indent = content.length - content.trimStart().length
            if (skipIndent >= 0) {
                if (content.isBlank() || indent > skipIndent) continue
                skipIndent = -1
            }
            val trimmed = content.trim()
            if (trimmed == "Metadata:" || trimmed == "Side data:") {
                skipIndent = indent
                continue
            }
            if (metadataKey.containsMatchIn(trimmed)) continue
            kept += line
        }
        return shorten(kept.joinToString("\n"), homes)
    }
}
