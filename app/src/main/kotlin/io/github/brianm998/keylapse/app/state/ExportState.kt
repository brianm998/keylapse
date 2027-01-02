package io.github.brianm998.keylapse.app.state

import io.github.brianm998.keylapse.app.playback.PreviewJobs
import io.github.brianm998.keylapse.app.ui.export.ExportPreset
import io.github.brianm998.keylapse.app.ui.export.WidthChoice
import io.github.brianm998.keylapse.app.ui.export.lengthText
import io.github.brianm998.keylapse.app.ui.export.rateText
import io.github.brianm998.keylapse.app.ui.export.sizeText
import io.github.brianm998.keylapse.core.deflicker.DeflickerAnalysis
import io.github.brianm998.keylapse.core.deflicker.DeflickerState
import io.github.brianm998.keylapse.engine.FrameJob
import io.github.brianm998.keylapse.engine.PhotoFormat
import io.github.brianm998.keylapse.engine.adobe.lightroom.LightroomFinals
import io.github.brianm998.keylapse.engine.finalsRef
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
import io.github.brianm998.keylapse.render.RenderStage
import io.github.brianm998.keylapse.render.SaveMode
import io.github.brianm998.keylapse.verify.EngineKind
import io.github.brianm998.keylapse.verify.EngineOption
import io.github.brianm998.keylapse.verify.FinalsProgram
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
import kotlinx.coroutines.flow.update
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
    /**
     * The engines ticked in the dialog, in the order they are made; null means the active engine only. Only engines
     * that are set up for the sequence (have a keyframe) can be ticked. With several, [fileName] and [photosName] are
     * base names and each output gets its engine id added.
     */
    val engines: List<String>? = null,
    /** The program for the Adobe engine's finals when it is not the engine's own: [FinalsProgram.LIGHTROOM], else null. */
    val finals: FinalsProgram? = null,
)

/** One line of "Finals made with". [program] is what [ExportForm.finals] becomes; [detail] is its bit depth. */
data class FinalsTick(val program: FinalsProgram?, val title: String, val detail: String?, val selected: Boolean)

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

/** What one engine of the export will make: its bit depth, warnings, photo format and output names. */
data class EngineSummary(
    val id: String,
    val name: String,
    /** "16-bit", "8-bit final" or "not checked yet", with what it means. */
    val bitDepthText: String,
    val bitDepthWarning: String?,
    /** Said when another program is opened to make the finals; [opens] is its short name. */
    val finalsNotice: String?,
    val photoFormat: PhotoFormat,
    val estimatedBytes: Long,
    val destination: Path?,
    val photosDestination: Path?,
    /** One neutral line on whether this engine's deflicker is applied; null when the out-of-date warning already says it. */
    val deflickerText: String? = null,
    val opens: String? = null,
)

/** One line of the engine list in the dialog: shown when two or more engines are set up. */
data class EngineTick(val id: String, val name: String, val ticked: Boolean)

/**
 * A warning that an engine's deflicker is not up to date for the export. It never stops the start. [canRun] is true
 * only for the active engine, the one the deflicker controller works on, and when no run is going on.
 */
data class DeflickerWarning(val engineId: String, val engineName: String, val text: String, val canRun: Boolean)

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
    val finalsNotice: String? = null,
    /** The programs that can make the Adobe engine's finals; empty unless there is a choice. */
    val finalsChoices: List<FinalsTick> = emptyList(),
    /** Said when the remembered program is not there and the engine's own is used instead. */
    val finalsChoiceNotice: String? = null,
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
    /** The engines that will export, one after another; [estimatedBytes] is the total over all of them. */
    val engines: List<EngineSummary> = emptyList(),
    /** The set-up engines to tick from; empty unless two or more are set up. */
    val engineChoices: List<EngineTick> = emptyList(),
    /** Ticked engines whose deflicker is out of date or still running. Separate from [problems]: they do not stop the start. */
    val deflickerWarnings: List<DeflickerWarning> = emptyList(),
) {
    val multiple: Boolean get() = engines.size > 1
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
        /** The engine being made, which one of [engineCount] it is (from 1); with one engine there is nothing to say. */
        val engine: String? = null,
        val engineNumber: Int = 1,
        val engineCount: Int = 1,
        /** The stages this render uses, in order, with their counts; empty until the render has announced them. */
        val stages: List<StageCount> = emptyList(),
        /** Whether deflicker is applied, as read when the export started; later edits and deflicker runs do not change it. */
        val deflicker: String? = null,
    ) : ExportRun {
        val fraction: Float get() = if (total <= 0) 0f else (done.toFloat() / total).coerceIn(0f, 1f)

        /** The stage being worked on: the first one not yet finished. Null before the stages are known or when all are finished. */
        val stage: StageCount? get() = stages.firstOrNull { !it.finished }

        /**
         * Where [count] stands: done, working, or not started. Developing, encoding and saving alternate in chunks, so
         * once they have counts they work together until each reaches its total; joining and compressing wait their turn.
         */
        fun stateOf(count: StageCount): StageState = when {
            count.finished -> StageState.DONE
            count.stage == stage?.stage -> StageState.WORKING
            count.stage in ALTERNATING && count.total != null -> StageState.WORKING
            else -> StageState.WAITING
        }

        /** How far the stage being worked on is; null when it has no count (joining, compressing) or nothing is known yet. */
        val stageFraction: Float?
            get() = stage?.let { s -> s.total?.takeIf { it > 0 }?.let { (s.done.toFloat() / it).coerceIn(0f, 1f) } }
    }

    /** What a stage row says. */
    enum class StageState { WAITING, WORKING, DONE }

    /** [file] is the video and [photos] the photo folder; each is null when it was not saved. */
    data class Finished(val file: Path?, val frames: Int, val photos: Path? = null) : ExportRun

    /**
     * Some frames could not be made. Nothing was written to the destination. [file] is the partial video, if any;
     * [photos] is the incomplete photo set, which keeps its temporary name.
     */
    data class Incomplete(val file: Path?, val missing: List<MissingFrame>, val total: Int, val photos: Path? = null) : ExportRun

    /** [canContinue]: finished chunks are kept. [canRestart]: the earlier work does not fit and can be discarded. */
    data class Failed(val reason: String, val canContinue: Boolean = false, val canRestart: Boolean = false) : ExportRun

    data class Cancelled(val canContinue: Boolean, val done: Int, val results: List<EngineResult> = emptyList()) : ExportRun

    /**
     * The end of an export with several engines: what each engine made. [expected] is how many engines the export
     * had; fewer results are listed when a continued export made only the rest.
     */
    data class Results(val results: List<EngineResult>, val expected: Int) : ExportRun {
        val allFinished: Boolean get() = results.size == expected && results.all { it.state == EngineResult.State.FINISHED }
        val canContinue: Boolean get() = results.any { it.canContinue }
    }
}

/** The stages whose work alternates in groups of chunks. */
private val ALTERNATING = setOf(RenderStage.DEVELOP, RenderStage.ENCODE, RenderStage.SAVE_PHOTOS)

/** The stage as a row of the progress list. */
val RenderStage.title: String
    get() = when (this) {
        RenderStage.DEVELOP -> "Develop photos"
        RenderStage.ENCODE -> "Encode video"
        RenderStage.SAVE_PHOTOS -> "Save photos"
        RenderStage.JOIN -> "Join and check video"
        RenderStage.COMPRESS -> "Compress for sharing"
    }

/** What is being done in this stage, for the heading and the strip. */
val RenderStage.action: String
    get() = when (this) {
        RenderStage.DEVELOP -> "developing photos"
        RenderStage.ENCODE -> "encoding video"
        RenderStage.SAVE_PHOTOS -> "saving photos"
        RenderStage.JOIN -> "joining and checking video"
        RenderStage.COMPRESS -> "compressing for sharing"
    }

/**
 * Works out the time left for one stage from that stage's own rate in this run. The first count seen for a stage is
 * its starting point, so frames an earlier run finished (which arrive in that first count) are not in the rate.
 * Nothing is said until at least one frame of the stage was done in this run, and never for a stage without a count.
 */
internal class StageTimer(private val nanoTime: () -> Long) {
    private class Start(val at: Long, val done: Int)

    private val starts = HashMap<RenderStage, Start>()

    /** Notes a count of [stage]; the first one is the starting point. */
    fun seen(stage: RenderStage, done: Int) {
        starts.getOrPut(stage) { Start(nanoTime(), done) }
    }

    fun secondsLeft(stage: RenderStage, done: Int, total: Int?): Long? {
        val start = starts[stage] ?: return null
        val fresh = done - start.done
        if (total == null || fresh <= 0 || done >= total) return null
        val elapsed = (nanoTime() - start.at) / 1e9
        return if (elapsed <= 0.0) null else (elapsed / fresh * (total - done)).toLong()
    }
}

/** How far one stage of an export is. [total] is null while there is no count (joining and compressing). */
data class StageCount(val stage: RenderStage, val done: Int, val total: Int?, val checking: Boolean = false) {
    /** A stage whose output is still being checked is not finished. */
    val finished: Boolean get() = !checking && total != null && done >= total

    /** For diagnostics: "ENCODE 25 of 100", or just the stage when it has no count. */
    val text: String get() = (if (total == null) stage.name else "${stage.name} $done of $total") + if (checking) " checking" else ""
}

/** How one engine of an export ended. */
data class EngineResult(
    val engine: String,
    val state: State,
    val file: Path? = null,
    val photos: Path? = null,
    val total: Int = 0,
    val missing: List<MissingFrame> = emptyList(),
    val reason: String? = null,
    val canContinue: Boolean = false,
    val canRestart: Boolean = false,
) {
    enum class State { FINISHED, INCOMPLETE, FAILED, CANCELLED, NOT_STARTED }

    /** Only a finished result shows its paths as links, so an incomplete one is never taken for a finished video. */
    val hasLinks: Boolean get() = state == State.FINISHED

    /** A line for the end view: the engine and what became of it. */
    val text: String
        get() {
            val name = ExportController.engineName(engine)
            val made = listOfNotNull(file?.let { "video $it" }, photos?.let { "photos $it" }).joinToString(", ")
            return when (state) {
                State.FINISHED -> "$name: finished, $made"
                State.INCOMPLETE -> "$name: INCOMPLETE, ${missing.size} of $total frames are missing" + if (made.isEmpty()) ", nothing kept" else " ($made, not a finished result)"
                State.FAILED -> "$name: failed. ${reason.orEmpty()}"
                State.CANCELLED -> "$name: stopped before it finished"
                State.NOT_STARTED -> "$name: not started"
            }
        }
}

/** An export that stopped with finished chunks, found when the sequence is opened again. */
data class ResumeOffer(val form: ExportForm, val chunks: Int, val frames: Int, val total: Int, val engine: String = "") {
    val text: String
        get() = "An export of $total frames with ${ExportController.engineName(engine)} was stopped after $frames of them ($chunks finished chunks). " +
            (if (form.finals == FinalsProgram.LIGHTROOM && engine == EngineKind.ADOBE.id) "Lightroom Classic made its photos and is opened again, so quit it first. " else "") +
            (form.engines?.size?.takeIf { it > 1 }?.let { "It was one of $it engines; continuing also makes the ones not started. " } ?: "") +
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
    private val _records = MutableStateFlow<Map<String, RenderEntry>>(emptyMap())
    private val _programNotes = MutableStateFlow<List<String>>(emptyList())
    private val _catalogOffer = MutableStateFlow<Path?>(null)
    private val log = ArrayDeque<String>()

    /** How the last render of each engine of the open sequence ended; see [loadRecords]. */
    val records: StateFlow<Map<String, RenderEntry>> = _records

    val form: StateFlow<ExportForm> = _form
    val summary: StateFlow<ExportSummary> = _summary
    val run: StateFlow<ExportRun> = _run
    val dialogOpen: StateFlow<Boolean> = _dialog
    /** The first stopped export; [resumeOffers] has all of them, one for each engine. */
    val resumeOffer: StateFlow<ResumeOffer?> = _offer
    val resumeOffers: StateFlow<List<ResumeOffer>> = _offers
    val quitAsk: StateFlow<Boolean> = _quitAsk

    /** What Lightroom left for the user to know or do, in this export. */
    val programNotes: StateFlow<List<String>> = _programNotes

    /** The user's own Lightroom catalog, when a crash left Keylapse's as the one Lightroom opens next. */
    val catalogOffer: StateFlow<Path?> = _catalogOffer

    /** Lightroom makes photos in the export that runs, so stopping takes as long as closing it. */
    val usesLightroom: StateFlow<Boolean> get() = _usesLightroom
    private val _usesLightroom = MutableStateFlow(false)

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

    /** The engines of the export that runs or ran last, in order, and those of them this run makes. */
    @Volatile
    private var groupIds: List<String> = emptyList()

    @Volatile
    private var plan: List<String> = emptyList()

    /** How the engines of this export have ended so far, and (kept for Continue) of the last export. */
    @Volatile
    private var doneResults: List<EngineResult> = emptyList()

    @Volatile
    private var lastResults: List<EngineResult> = emptyList()

    /** Guards every read-modify-write of the form together with the default-name bookkeeping (autoKey, autoFile). */
    private val formLock = Any()

    /** The names the controller made itself, and what they were made from; a name equal to its own is not edited by the user. */
    private var autoFile: String? = null
    private var autoPhotos: String? = null
    private var autoKey: Pair<String, String>? = null

    val isRunning: Boolean get() = _run.value.let { it is ExportRun.Checking || it is ExportRun.Running }

    init {
        scope.launch {
            var was = false
            _run.collect {
                app.setExporting(isRunning)
                if (was && !isRunning) loadRecords()
                was = isRunning
            }
        }
        wiring.lightroom?.messages?.listen { text ->
            note(text)
            if (isRunning) _programNotes.update { it + text }
        }
        scope.launch { engines.status.collect { recompute() } }
        scope.launch { engines.all.collect { recompute() } }
        // The deflicker warning follows edits, undo and the deflicker run while the dialog is open.
        scope.launch { app.sequence.collect { if (_dialog.value && !isRunning) recompute() } }
        scope.launch { app.deflicker.controls.collect { if (_dialog.value && !isRunning) recompute() } }
    }

    /** Closes the dialog and starts a deflicker run of the active engine with its current options. The choices stay for the next time. */
    fun runDeflicker(): Job? {
        close()
        return app.deflicker.start(session::deflickerEngine)
    }

    private fun deflickerWarnings(project: Project, ids: List<String>, multi: Boolean, form: ExportForm): List<DeflickerWarning> {
        val last = if (form.last <= 0) project.frames.size else form.last
        val oneFrame = last - form.first < 1
        val running = app.deflicker.controls.value.progress != null
        return ids.mapNotNull { id ->
            val active = id == project.engine.id
            val view = if (active) project else project.withEngine(project.engineRef(id))
            val stale = view.analysis?.state == DeflickerState.STALE
            val neverRun = view.analysis == null && view.deflicker.offsets.isEmpty() && !oneFrame
            val name = engineName(id)
            val prefix = if (multi) "$name: " else ""
            when {
                active && running -> DeflickerWarning(id, name, prefix + "Deflicker is running now. Its result will not be in this export.", canRun = false)
                stale -> DeflickerWarning(
                    id, name,
                    prefix + "Deflicker is out of date: it was measured before your last edits. The export uses the old correction." +
                        if (active) "" else " To run it again, switch to $name first.",
                    canRun = active,
                )
                neverRun -> DeflickerWarning(id, name, prefix + NEVER_RUN_TEXT, canRun = active)
                else -> null
            }
        }
    }

    /** Reads the render record of the open sequence off the calling thread. Call it when a sequence opens; it runs itself after each export. */
    fun loadRecords() {
        val seq = app.sequence.value
        if (seq == null) {
            _records.value = emptyMap()
            return
        }
        scope.launch(ioContext) {
            val read = RenderRecordStore(session.renderRecordFile(seq.project)).load()
            // A sequence opened meanwhile has its own load.
            if (app.sequence.value?.file == seq.file) _records.value = read
        }
    }

    // ---- the dialog ----

    fun open() {
        val seq = app.sequence.value
        synchronized(formLock) { openLocked(seq) }
        _dialog.value = true
        recompute()
    }

    private fun openLocked(seq: OpenSequence?) {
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
        if (!isRunning && _run.value !is ExportRun.Idle) {
            _run.value = ExportRun.Idle
            _programNotes.value = emptyList()
        }
        // The project remembers the format; a form carried over from another project must not leak into this one.
        if (seq != null && !isRunning) f = f.copy(photoFormat = rememberedFormat(seq.project), finals = rememberedFinals(seq.project))
        _form.value = f
    }

    fun close() {
        _dialog.value = false
    }

    fun update(change: (ExportForm) -> ExportForm) {
        synchronized(formLock) { _form.value = change(_form.value) }
        recompute()
    }

    /** Chooses the photo format and remembers it in the project. This is not an edit and not an undo step. */
    fun choosePhotoFormat(format: PhotoFormat) {
        synchronized(formLock) { _form.value = _form.value.copy(photoFormat = format) }
        app.setExportPhotoFormat(format.name)
        recompute()
    }

    private fun rememberedFormat(project: Project): PhotoFormat? =
        project.exportPhotoFormat?.let { name -> PhotoFormat.entries.firstOrNull { it.name == name } }

    /** Chooses the program for the Adobe engine's finals and remembers it in the project, like the photo format. */
    fun chooseFinals(program: FinalsProgram?) {
        synchronized(formLock) { _form.value = _form.value.copy(finals = program) }
        app.setExportFinals(program?.id)
        recompute()
    }

    private fun rememberedFinals(project: Project): FinalsProgram? =
        FinalsProgram.LIGHTROOM.takeIf { it.id == project.exportFinals }

    /** Once, when the app starts: removes what a crash left in Lightroom, and may offer to open the user's catalog. */
    fun tidyLightroom(): Job? = wiring.lightroom?.let { host ->
        scope.launch(ioContext) {
            try {
                _catalogOffer.value = host.cleanUpAfterCrash()
            } catch (e: IOException) {
                note("Could not tidy up after Lightroom: ${e.message}")
            }
        }
    }

    /** The answer to [catalogOffer]. */
    fun answerCatalogOffer(open: Boolean): Job? {
        val catalog = _catalogOffer.value ?: return null
        _catalogOffer.value = null
        return if (open) scope.launch(ioContext) { wiring.lightroom?.openCatalog(catalog) } else null
    }

    private val _openNotes = MutableStateFlow<Map<Path, String>>(emptyMap())

    /** Why opening a path of the end view failed, by path; shown under that path. */
    val openNotes: StateFlow<Map<Path, String>> = _openNotes

    /** The words on the button that shows the video in the file manager. */
    val revealLabel: String get() = wiring.opener.revealLabel

    /** Plays [path] in the default program. Runs on the IO dispatcher and does not wait for the viewer to close. */
    fun openFile(path: Path): Job = handOver(path) { wiring.opener.open(path) }

    /** Shows [path] in the file manager. */
    fun revealFile(path: Path): Job = handOver(path) { wiring.opener.reveal(path) }

    private fun handOver(path: Path, ask: () -> String?): Job = scope.launch(ioContext) {
        val problem = try { ask() } catch (e: CancellationException) { throw e } catch (e: Exception) { "No program could open this file." }
        // A Path is itself an Iterable, so it is removed by filtering, never with minus.
        _openNotes.value = _openNotes.value.filterKeys { it != path } + listOfNotNull(problem?.let { path to it })
    }

    /** Back to the choices after a result has been read. */
    fun dismissResult() {
        _openNotes.value = emptyMap()
        if (!isRunning) _programNotes.value = emptyList()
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
        // With several engines ticked the name is a base: each output gets its engine id added.
        val engine = if (ticked(project, form).size > 1) null else currentEngine()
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
        // Read the project under the lock, so the names are made from the newest project and engine.
        val (project, form) = synchronized(formLock) {
            val project = app.sequence.value?.project
            if (project != null && _form.value.folder.isNotBlank()) {
                val named = withDefaultNames(_form.value, project, fillBlank = false)
                if (named != _form.value) _form.value = named
            }
            project to _form.value
        }
        _summary.value = if (project == null) ExportSummary(problems = listOf("Open a sequence first.")) else summaryOf(project, form)
    }

    /** The set-up engines the form would export with, in order; just the active one unless two or more are set up. */
    private fun ticked(project: Project, form: ExportForm): List<String> {
        val setUp = project.setUpEngines.map { it.id }
        if (setUp.size < 2) return listOf(project.engine.id)
        val chosen = form.engines ?: return listOf(project.engine.id.takeIf { it in setUp } ?: setUp.first())
        return setUp.filter { it in chosen }
    }

    private fun summaryOf(project: Project, form: ExportForm): ExportSummary {
        val ids = ticked(project, form)
        val status = engines.status.value
        val targets = if (ids == listOf(project.engine.id)) {
            listOf(Target(status.installed?.id ?: status.option?.engine?.id ?: project.engine.id, status))
        } else {
            ids.map { id -> Target(id, engines.statusOf(id) ?: EngineStatus(problem = "${engineName(id)} has not been looked at yet. Try again in a moment.")) }
        }
        val setUp = project.setUpEngines.map { it.id }
        val choices = if (setUp.size < 2) emptyList() else setUp.map { EngineTick(it, engineName(it), it in ids) }
        val warnings = deflickerWarnings(project, ids, ids.size > 1, form)
        val base = summarizeFor(project, form, targets, names = ids.size > 1)
        // An engine whose deflicker notice is showing does not get the line as well: the fact is said once.
        val warned = warnings.map { it.engineId }.toSet()
        val lines = base.engines.map { if (it.id in warned) it.copy(deflickerText = null) else it }
        return base.copy(engineChoices = choices, deflickerWarnings = warnings, engines = lines)
    }

    /** What the export will do about deflicker for [id], from that engine's own record in [project]. Never measures anything. */
    private fun deflickerLine(project: Project, id: String): String {
        val view = if (id == project.engine.id) project else project.withEngine(project.engineRef(id))
        return deflickerLineOf(view.deflicker.offsets.isNotEmpty(), view.analysis)
    }

    /** Ticks or unticks [id] in the engine list of the dialog. */
    fun toggleEngine(id: String) {
        val project = app.sequence.value?.project ?: return
        val now = ticked(project, _form.value)
        val next = if (id in now) now - id else project.setUpEngines.map { it.id }.filter { it in now || it == id }
        update { it.copy(engines = next) }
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

    /** One engine of an export, with the status it is looked at through. */
    private data class Target(val id: String, val status: EngineStatus)

    /** Checks the choices against the sequence, the engine, the destination and the disk. Reads files, writes none. */
    internal fun summarize(project: Project, form: ExportForm, status: EngineStatus): ExportSummary =
        summarizeFor(project, form, listOf(Target(status.installed?.id ?: status.option?.engine?.id ?: project.engine.id, status)), names = false)

    /**
     * The summary for [targets], which are exported one after another. With [names] (several engines) each output name
     * holds the engine id, and a problem names its engine. [formatOf] is the photo format chosen for an engine.
     */
    private fun summarizeFor(
        project: Project,
        form: ExportForm,
        targets: List<Target>,
        names: Boolean,
        formatOf: (String) -> PhotoFormat? = { form.photoFormat },
    ): ExportSummary {
        val problems = ArrayList<String>()
        if (targets.isEmpty()) problems += "Tick at least one engine to export with."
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

        // Each engine: the photo format it can make, the final bit depth, and what the user must know before starting.
        val engineSummaries = ArrayList<EngineSummary>()
        val unavailableBy = LinkedHashMap<String, Map<PhotoFormat, String>>()
        var formatNotice: String? = null
        var finalsChoices = emptyList<FinalsTick>()
        var finalsChoiceNotice: String? = null
        for (t in targets) {
            val status = t.status.withFinals(form.finals)
            val lightroom = t.status.lightroom
            if (lightroom != null) {
                val own = if (t.status.option?.finalsProgram == FinalsProgram.PHOTOSHOP) "Photoshop" else "DNG Converter"
                finalsChoices = listOf(
                    FinalsTick(null, own, t.status.bitDepth?.let(::depthWord), form.finals == null),
                    // Experimental until the long run (Gate B of docs/plans/lightroom-finals.md) has passed.
                    FinalsTick(FinalsProgram.LIGHTROOM, "$LIGHTROOM_NAME (experimental)", depthWord(lightroom.bitDepth), form.finals != null),
                )
            } else if (form.finals != null && t.status.option?.engine == EngineKind.ADOBE) {
                val own = if (t.status.option.finalsProgram == FinalsProgram.PHOTOSHOP) "Photoshop" else "DNG Converter"
                finalsChoiceNotice = "Your earlier choice, $LIGHTROOM_NAME, cannot be used on this machine now, so $own makes the finals."
            }
            val label = engineName(t.id)
            fun problem(text: String) { problems += if (names) "$label: $text" else text }
            val option = status.option
            val unavailable = unavailableFormats(option, lightroom != null)
            unavailableBy[t.id] = unavailable
            val default = if (unavailable[PhotoFormat.TIFF16] == null) PhotoFormat.TIFF16 else PhotoFormat.TIFF8
            val chosen = formatOf(t.id)
            val format = chosen?.takeIf { unavailable[it] == null } ?: default
            if (chosen != null && unavailable[chosen] != null) {
                if (names) {
                    problems += "$label cannot make ${formatTitle(chosen)} (${unavailable[chosen]}). Choose another photo format, or untick $label."
                } else {
                    formatNotice = "Your earlier choice, ${formatTitle(chosen)}, is not available with this engine (${unavailable[chosen]}), so ${formatTitle(default)} is used."
                }
            }
            val sixteen = format.bitsPerSample == 16
            var depthText = ""
            var depthWarning: String? = null
            var finalsNotice: String? = null
            var opens: String? = null
            if (option == null || status.installed == null) {
                problem(status.problem ?: "No engine is ready yet.")
            } else {
                val byLightroom = option.finalsProgram == FinalsProgram.LIGHTROOM
                // The program whose check counts, with its version.
                val engine = when {
                    byLightroom -> "$LIGHTROOM_NAME ${lightroom?.version}"
                    option.engine == EngineKind.ADOBE -> "Adobe ${status.installed.version}"
                    else -> "RawTherapee ${status.installed.version}"
                }
                when (val depth = if (sixteen) status.bitDepth else BitDepth.EightBit) {
                    BitDepth.Verified16 -> depthText = "Final bit depth: 16-bit. $engine passed the check on this machine."
                    BitDepth.EightBit -> {
                        depthText = "Final bit depth: 8-bit final" + if (format == PhotoFormat.JPEG) " (JPEG)." else " (TIFF)."
                        depthWarning = "This is an 8-bit final: the photos are developed to 8 bits before the video is made, " +
                            "so gradients such as skies can show banding." +
                            // Only when the engine left no other choice; someone who chose 8-bit is not told to install Photoshop.
                            when {
                                chosen != null || !option.isEightBitFinal -> ""
                                lightroom != null -> " Choose $LIGHTROOM_NAME above for 16-bit."
                                else -> " Install Photoshop for 16-bit."
                            }
                    }
                    BitDepth.Checking -> {
                        depthText = "Final bit depth: being checked."
                        problem("The engine's 16-bit check is still running. Start the export when it has finished.")
                    }
                    is BitDepth.CheckFailed -> {
                        depthText = "Final bit depth: not 16-bit."
                        problems += "$engine did not pass the 16-bit check: ${depth.message}" +
                            if (byLightroom) " You can check it again in the first-run guide, in the Help menu." else ""
                    }
                    BitDepth.NotChecked, null -> {
                        depthText = "Final bit depth: not checked yet."
                        depthWarning = "$engine has not been checked on this machine, so it is not called 16-bit yet. " +
                            "Keylapse checks it on your first photo when the export starts, which takes a moment, and stops if it does not pass."
                    }
                }
                if (byLightroom) {
                    opens = "Lightroom"
                    finalsNotice = "Quit $LIGHTROOM_NAME before you start. Keylapse opens it on an empty catalog of its own, and opens your catalog again " +
                        "when the export ends. Leave it alone until then." + if (mac) " macOS may ask for Automation access." else ""
                } else if (option.engine == EngineKind.ADOBE && !option.isEightBitFinal) {
                    opens = "Photoshop"
                    finalsNotice = "Keylapse will open Photoshop to render your frames and will keep it busy until the export ends." +
                        if (mac) " macOS may ask for Automation access." else ""
                }
            }
            status.versionChange?.let {
                problems += if (t.id == project.engine.id) {
                    "The engine was updated to ${it.installed.version}. Accept or decline that in the Engine panel before exporting."
                } else {
                    "$label was updated to ${it.installed.version} since its settings were made with ${it.locked.version}. " +
                        "Switch to $label and accept that in the Engine panel before exporting, or untick $label."
                }
            }
            engineSummaries += EngineSummary(
                t.id, label, depthText, depthWarning, finalsNotice, format, estimated, null, null, deflickerLine(project, t.id), opens,
            )
        }

        // Destination: never the source folder, never an existing file.
        val source = runCatching { Path.of(project.sourceFolder).toRealPath() }.getOrNull()
        if (source == null) {
            problems += "The source folder is not there, so the photos cannot be rendered."
        }
        val destinations = HashMap<String, Path>()
        if (!save.video) {
            // No video: nothing to choose here.
        } else if (form.folder.isBlank() || form.fileName.isBlank()) {
            problems += "Choose where to save the video."
        } else {
            val folder = runCatching { Path.of(form.folder).toAbsolutePath() }.getOrNull()
            val typed = form.fileName.trim()
            val stem = if (typed.endsWith(".mov", ignoreCase = true)) typed.dropLast(4) else typed
            val fileNames = targets.associate { it.id to if (names) "$stem-${it.id}.mov" else if (typed.endsWith(".mov", ignoreCase = true)) typed else "$typed.mov" }
            if (folder == null || fileNames.values.any { runCatching { Path.of(it).fileName.toString() }.getOrNull() != it }) {
                problems += "That folder or file name cannot be used."
            } else if (!Files.isDirectory(folder)) {
                problems += "The folder $folder does not exist."
            } else {
                val real = folder.toRealPath()
                if (source != null && real.startsWith(source)) {
                    problems += "That is your photo folder. Keylapse never writes there; choose another folder."
                }
                for ((id, name) in fileNames) {
                    val destination = real.resolve(name)
                    destinations[id] = destination
                    if (source == null || !real.startsWith(source)) {
                        if (Files.exists(destination, NOFOLLOW_LINKS)) problems += "$name already exists in that folder and is not replaced. Choose another name."
                    }
                }
            }
        }

        // The photo folder: new, never in the source folder, never an existing one.
        val photoDestinations = HashMap<String, Path>()
        if (save.photos) {
            val typed = form.photosName.trim()
            val parent = runCatching { Path.of(form.photosFolder).toAbsolutePath() }.getOrNull()
            val folderNames = targets.associate { it.id to if (names) "$typed-${it.id}" else typed }
            if (form.photosFolder.isBlank() || typed.isBlank()) {
                problems += "Choose a new folder for the photos."
            } else if (parent == null || folderNames.values.any { runCatching { Path.of(it).fileName.toString() }.getOrNull() != it }) {
                problems += "That photo folder or its name cannot be used."
            } else if (!Files.isDirectory(parent)) {
                problems += "The folder $parent does not exist."
            } else {
                val real = parent.toRealPath()
                if (source != null && real.startsWith(source)) {
                    problems += "That is your photo folder. Keylapse never writes there; choose another place for the exported photos."
                }
                for ((id, name) in folderNames) {
                    val photosDestination = real.resolve(name)
                    photoDestinations[id] = photosDestination
                    if (source == null || !real.startsWith(source)) {
                        if (Files.exists(photosDestination, NOFOLLOW_LINKS)) problems += "$name already exists in that folder and is not replaced. Choose another name."
                    }
                }
            }
        }

        // Disk space, before any rendering. All outputs of all the engines are counted together; the working files of
        // one engine are removed before the next starts, so the largest of them is enough.
        var spaces: Map<PhotoFormat, Long> = emptyMap()
        var photoSpaces: Map<PhotoFormat, Long> = emptyMap()
        if (frames > 0 && (size != null || !save.video) && targets.isNotEmpty()) {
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
            fun plus(a: Long, b: Long) = if (a > Long.MAX_VALUE - b) Long.MAX_VALUE else a + b
            val formats = engineSummaries.map { it.photoFormat }
            val photoTotal = if (save.photos) formats.fold(0L) { acc, f -> plus(acc, photoNeed(f)) } else 0L
            val work = nearestExisting(workRoot(project))
            val photoParent = photoDestinations.values.firstOrNull()?.parent
            // The photos and the working files may share a disk: then one budget has to hold both.
            val shared = photoParent != null && PhotoFiles.sameVolume(work, photoParent)
            val extra = if (shared) photoTotal else 0L
            val required = plus(formats.maxOf { need(it) }, extra)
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
            destinations.values.firstOrNull()?.parent?.let { folder ->
                val all = estimated * targets.size
                val room = wiring.disk.availableBytes(folder)
                if (room < all) problems += "Not enough free disk space for the video${if (names) "s" else ""}: about ${sizeText(all)} are needed in ${tilde(folder)} and ${sizeText(room)} are free."
            }
        }

        val frameText = if (frames == 0) "" else "$frames frames at ${rateText(form.rate)} fps = ${lengthText(seconds)}"
        val withOutputs = engineSummaries.map { it.copy(destination = destinations[it.id], photosDestination = photoDestinations[it.id]) }
        val one = withOutputs.singleOrNull()
        // A format is available only when every engine can make it.
        fun reason(f: PhotoFormat): String? {
            val reasons = unavailableBy.entries.mapNotNull { (id, m) -> m[f]?.let { id to it } }
            return when {
                reasons.isEmpty() -> null
                names -> reasons.joinToString("; ") { "${engineName(it.first)}: ${it.second}" }
                else -> reasons.first().second
            }
        }
        return ExportSummary(
            frames = frames, firstFrame = first, lastFrame = last, lengthSeconds = seconds, lengthText = frameText,
            size = size, estimatedBytes = estimated * targets.size, bitDepthText = one?.bitDepthText.orEmpty(), bitDepthWarning = one?.bitDepthWarning,
            finalsNotice = one?.finalsNotice, finalsChoices = finalsChoices, finalsChoiceNotice = finalsChoiceNotice, photoFormat = withOutputs.firstOrNull()?.photoFormat ?: PhotoFormat.TIFF16, formatNotice = formatNotice,
            formatChoices = PhotoFormat.entries.map { FormatChoice(it, formatTitle(it), spaces[it], photoSpaces[it], reason(it)) },
            technical = form.preset.technical, destination = withOutputs.firstOrNull()?.destination,
            photosDestination = withOutputs.firstOrNull()?.photosDestination, problems = problems,
            engines = withOutputs,
        )
    }

    /** Each photo format the engine cannot make, with the reason in words for the user. */
    private fun unavailableFormats(option: EngineOption?, lightroom: Boolean): Map<PhotoFormat, String> {
        if (option == null) return emptyMap()
        val supported = runCatching { wiring.engineFor(option, wiring.workBase.resolve("engine-probe")).supportedFormats() }
            .getOrDefault(PhotoFormat.entries.toSet())
        return PhotoFormat.entries.filter { it !in supported }.associateWith {
            if (it.bitsPerSample == 16 && option.engine == EngineKind.ADOBE) "16-bit needs Photoshop${if (lightroom) " or $LIGHTROOM_NAME" else ""}" else "this engine cannot make it"
        }
    }

    private fun tilde(path: Path): String = Diagnostics.shorten(path.toString(), listOf(home.toString()))

    // ---- running ----

    /** Starts the export of the current choices from the beginning, discarding any earlier unfinished one. */
    fun start(): Job? {
        _openNotes.value = emptyMap()
        recompute()
        val project = app.sequence.value?.project ?: return null
        if (!_summary.value.canStart) return null
        val ids = ticked(project, _form.value)
        // Remember what was ticked at the start, so a continued export makes the same ones.
        val form = _form.value.copy(engines = if (ids == listOf(project.engine.id)) null else ids)
        if (form.finals == null || _summary.value.finalsChoices.any { it.selected && it.program != null }) return begin(form, restart = true)
        // A choice that cannot be used now stays in the dialog, but this export is made without it.
        return begin(form.copy(finals = null), restart = true).also {
            synchronized(formLock) { _form.value = _form.value.copy(finals = form.finals) }
        }
    }

    /** Continues the stopped export that [resumeOffer] describes, from its last finished chunk. */
    fun resume(offer: ResumeOffer? = null): Job? {
        val chosen = offer ?: _offer.value
        return if (chosen != null) begin(chosen.form, restart = false, engine = chosen.engine.ifBlank { null })
        else lastForm?.let { begin(it, restart = false, engine = lastEngine) }
    }

    /** Starts again from the beginning with the choices of the last export; for an earlier export that cannot be continued. */
    fun restart(): Job? = lastForm?.let { begin(it, restart = true, engine = lastEngine, only = lastResults.filter { r -> r.canRestart }.map { r -> r.engine }.ifEmpty { null }) }
        ?: _offer.value?.let { begin(it.form, restart = true, engine = it.engine.ifBlank { null }) }

    /**
     * [engine]: the engine the export must be made (or, with several engines, made first) when it is a continued
     * export; null means the one in use. [only]: with several engines and [restart], the ones to make again.
     */
    private fun begin(form: ExportForm, restart: Boolean, engine: String? = null, only: List<String>? = null): Job? {
        if (isRunning) return null
        val project = app.sequence.value?.project ?: return null
        _programNotes.value = emptyList()
        _usesLightroom.value = false
        lastForm = form
        lastEngine = engine
        activeEngine = engine
        plan = emptyList()
        doneResults = emptyList()
        val group = groupOf(project, form, engine)
        groupIds = group
        if (group.size > 1) {
            // Every engine of the group is going to be made, so none of their offers stays.
            setOffers(_offers.value.filter { it.engine !in group })
        } else {
            // Only the offer being continued goes; the others stay.
            val going = _offers.value.firstOrNull { it.engine == (engine ?: "") && it.form == form }
            if (going != null) setOffers(_offers.value - going) else if (restart) setOffers(_offers.value.filter { it.engine != (engine ?: currentEngine()) })
        }
        synchronized(formLock) { _form.value = form }
        _dialog.value = true
        _run.value = ExportRun.Checking("Getting ready")
        val started = scope.launch(ioContext) {
            try {
                execute(form, restart, engine, only)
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

    /** The engines an export with [form] is made of, in order: the ticked ones, or the one wanted, or the one in use. */
    private fun groupOf(project: Project, form: ExportForm, engine: String?): List<String> =
        form.engines?.takeIf { it.isNotEmpty() } ?: listOf(engine ?: currentEngine() ?: project.engine.id)

    /** Stops the export. Finished chunks stay, so it can be continued. */
    fun cancel() {
        if (_usesLightroom.value && isRunning) _programNotes.update { if (STOPPING in it) it else it + STOPPING }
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
        _programNotes.update { it - STOPPING }
        val keep = hasFinishedChunks()
        val done = (_run.value as? ExportRun.Running)?.done ?: 0
        val project = app.sequence.value?.project
        val several = groupIds.size > 1
        // With several engines the one that was stopped, and those not started, can be continued.
        val canContinue = if (several) project != null && activeEngine?.let { Files.exists(requestFile(project, it)) } == true else keep
        val results = if (several) stoppedResults() else emptyList()
        if (!keep) discardFiles(keepRequest = several)
        note("Cancelled; ${if (canContinue) "finished chunks are kept" else "nothing was kept"}")
        _run.value = ExportRun.Cancelled(canContinue, done, results)
    }

    /** What each engine of a stopped export came to: those made, the one stopped and those not started. */
    private fun stoppedResults(): List<EngineResult> {
        val made = doneResults
        val rest = plan.filter { id -> made.none { it.engine == id } }.map { id ->
            EngineResult(id, if (id == activeEngine) EngineResult.State.CANCELLED else EngineResult.State.NOT_STARTED, canContinue = true)
        }
        return (made + rest).sortedBy { groupIds.indexOf(it.engine) }
    }

    @OptIn(ExperimentalPathApi::class)
    private fun discardFiles(keepRequest: Boolean = false) {
        val project = app.sequence.value?.project ?: return
        try {
            journal?.deleteRecursively()
            if (!keepRequest) activeEngine?.let { deleteRequest(project, it) }
        } catch (_: IOException) {
        }
        journal = null
    }

    private suspend fun execute(form: ExportForm, restart: Boolean, wanted: String?, only: List<String>?) {
        note("Export started${if (restart) "" else " (continuing)"}")
        val status = engines.refresh()
        val seq = app.sequence.value ?: return fail("No sequence is open.")
        val project = seq.project // from here on, edits and engine switches do not change this export
        val group = groupOf(project, form, wanted)
        val multi = group.size > 1
        groupIds = group
        // The engines this run makes, in order. A continued export makes the one stopped first, then the ones not
        // started (their request files are still there; a finished one has removed its own).
        val run: List<String> = when {
            !multi -> group
            restart -> only?.let { keep -> group.filter { it in keep } } ?: group
            else -> group.filter { Files.exists(requestFile(project, it)) }.let { left -> listOfNotNull(wanted?.takeIf { it in left }) + left.filter { it != wanted } }
        }
        if (run.isEmpty()) return fail("Nothing is left to continue.")
        plan = run
        doneResults = if (restart && only == null) emptyList() else lastResults.filter {
            it.engine in group && it.engine !in run && (it.state == EngineResult.State.FINISHED || it.state == EngineResult.State.INCOMPLETE)
        }
        lastResults = doneResults

        val activeStatus = run.size == 1 && (run[0] == project.engine.id || form.engines == null)
        val targets = if (activeStatus) {
            listOf(Target(status.installed?.id ?: status.option?.engine?.id ?: project.engine.id, status))
        } else {
            run.map { id -> Target(id, engines.statusOf(id) ?: EngineStatus(problem = "${engineName(id)} could not be looked at.")) }
        }
        // A continued engine keeps the format it began with; each of the others has its own request.
        val stored = if (restart || !multi) emptyMap() else run.associateWith { readRequest(requestFile(project, it))?.photoFormat }
        val summary = summarizeFor(project, form, targets, names = multi) { id -> if (restart || !multi || id == wanted) form.photoFormat else stored[id] }
        if (summary.problems.isNotEmpty()) return fail(summary.problems.joinToString(" "))
        // Checked only now that the engine has been looked at again. Another program must not go on with Lightroom's export.
        if (summary.finalsChoiceNotice != null) {
            return fail("This export was made with $LIGHTROOM_NAME, which cannot be used on this machine now. Nothing was changed.")
        }
        val installed = checkNotNull(targets[0].status.installed)
        if (form.engines == null && wanted != null && installed.id != wanted) {
            return fail("This export was made with ${engineName(wanted)}, but the sequence uses ${engineName(installed.id)}. Switch the sequence to ${engineName(wanted)} to continue it.")
        }
        val source = Path.of(project.sourceFolder).toRealPath()
        val saved = form.copy(engines = if (multi) group else form.engines)
        if (multi) {
            // Every engine of the run is written down first, so a stopped export can be continued with the ones not started.
            run.forEachIndexed { i, id -> writeRequest(requestFile(project, id), saved.copy(photoFormat = summary.engines[i].photoFormat), id) }
        }

        suspend fun makeAll() = run.forEachIndexed { i, id ->
            val result = try {
                activeEngine = id
                if (multi) lastEngine = id
                runEngine(project, id, targets[i].status.withFinals(saved.finals), summary.engines[i], saved, restart, source, doneResults.size + 1, group.size)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!multi) throw e
                note("Failed: ${e.message ?: e.javaClass.simpleName}")
                EngineResult(id, EngineResult.State.FAILED, reason = "The export could not be done: ${e.message ?: e.javaClass.simpleName}", canContinue = hasFinishedChunks())
            }
            doneResults = doneResults + result
            lastResults = doneResults
        }
        val lightroom = wiring.lightroom.takeIf { targets.any { it.status.withFinals(saved.finals).option?.finalsProgram == FinalsProgram.LIGHTROOM } }
        _usesLightroom.value = lightroom != null
        if (lightroom != null) _catalogOffer.value = null // this export opens their catalog when it ends
        // The check and the render each start Lightroom; the user's catalog is opened again once, after all of it.
        if (lightroom != null) lightroom.asOneRun(::makeAll) else makeAll()
        val results = doneResults.sortedBy { group.indexOf(it.engine) }
        if (multi) {
            lastEngine = results.firstOrNull { it.canContinue }?.engine
            _run.value = ExportRun.Results(results, group.size)
            return
        }
        val r = results.last()
        _run.value = when (r.state) {
            EngineResult.State.FINISHED -> ExportRun.Finished(r.file, r.total, r.photos)
            EngineResult.State.INCOMPLETE -> ExportRun.Incomplete(r.file, r.missing, r.total, r.photos)
            else -> ExportRun.Failed(r.reason.orEmpty(), r.canContinue, r.canRestart)
        }
    }

    /** Makes the export of one engine from its own keyframes and deflicker result, and says how it ended. Nothing else changes. */
    private suspend fun runEngine(
        project: Project, id: String, status: EngineStatus, summary: EngineSummary, form: ExportForm, restart: Boolean,
        source: Path, number: Int, count: Int,
    ): EngineResult {
        fun failed(reason: String): EngineResult {
            note("Not started: $reason")
            return EngineResult(id, EngineResult.State.FAILED, reason = reason)
        }
        val option = status.option ?: return failed("${engineName(id)} is not ready.")
        val installed = status.installed ?: return failed("${engineName(id)} is not ready.")
        val format = summary.photoFormat
        // This engine's own record: its keyframes, base values and deflicker result.
        val view = if (id == project.engine.id) project else project.withEngine(project.engineRef(id))
        val target = if (form.save.video) checkNotNull(summary.destination) else null
        val photosTarget = if (form.save.photos) checkNotNull(summary.photosDestination) else null
        val work = WorkingFolder.create(wiring.workBase, Session.workName(Path.of(project.sourceFolder)), source)
        val verifyFolder = work.finals.resolve("verify")

        // The engine-check rule: a stored record that allows this format is enough; otherwise the check runs first.
        // It is kept for the program that makes the finals, as is the version lock below.
        val finals = wiring.engineFor(option, verifyFolder).finalsRef(installed.version)
        val makerName = if (option.finalsProgram == FinalsProgram.LIGHTROOM) LIGHTROOM_NAME else finals.id
        val stored = VerificationStore(wiring.verificationFolder).lookup(finals.id, finals.version)
        if (!option.isEightBitFinal && stored?.allows(format) != true) {
            _run.value = ExportRun.Checking("Checking $makerName ${finals.version} on your first photo")
            val sample = session.sampleFile() ?: return failed("The first photo is not in the source folder, so the 16-bit check has no photo to use.")
            val record = try {
                wiring.verifier(VerificationStore(wiring.verificationFolder)).verify(wiring.engineFor(option, verifyFolder), installed.version, sample)
            } finally {
                withContext(NonCancellable) { removeTree(verifyFolder) }
            }
            engines.refresh()
            if (!record.allows(format)) {
                return failed("$makerName ${finals.version} did not pass its checks on this machine, so no export was started. ${record.bitDepthMessage}")
            }
        }

        val controls = wiring.engineFor(option, verifyFolder).controls(installed.version)
        val jobFactory = PreviewJobs(view, controls)
        val first = form.first
        val last = if (form.last <= 0) project.frames.size else form.last
        val jobs = (first..last).map { jobFactory.job(it) }
        val native = nativeSize(project, first)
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
            lockedVersion = finals.version, format = format, export = settings, proxyFolder = work.proxies, save = form.save,
        )

        // What this render is of, for the render record: the project as read now, and the frames it covers.
        val fingerprint = RenderFingerprint.of(project, id)
        fun remember(complete: Boolean) {
            try {
                RenderRecordStore(session.renderRecordFile(project)).record(
                    RenderEntry(id, fingerprint, first, last, project.frames.size, complete),
                )
            } catch (e: IOException) {
                note("Could not write the render record: ${e.message}")
            }
        }
        withContext(NonCancellable) { remember(false) }

        val failedFrames = ArrayList<MissingFrame>()
        var done = 0
        var continued = false
        var shown: String? = null
        var stages = emptyList<StageCount>()
        var result: EngineResult? = null
        val timer = StageTimer(nanoTime)
        fun publish() {
            // The time left is for the stage being worked on only, from its own rate in this run.
            val left = stages.firstOrNull { !it.finished }?.let { timer.secondsLeft(it.stage, it.done, it.total) }
            _run.value = ExportRun.Running(done, jobs.size, failedFrames.toList(), left, shown, continued, if (count > 1) id else null, number, count, stages, summary.deflickerText)
        }
        publish()
        render.render(plan, form.rate, target, dir, restart, photosTarget).flowOn(ioContext).collect { event ->
            when (event) {
                is RenderEvent.Started -> { shown = null; publish() }
                is RenderEvent.StagesPlanned -> { stages = event.stages.map { StageCount(it, 0, null) }; publish() }
                is RenderEvent.StageProgress -> {
                    timer.seen(event.stage, event.done)
                    stages = stages.map { if (it.stage == event.stage) StageCount(event.stage, event.done, event.total) else it }
                    publish()
                }
                is RenderEvent.StageChecking -> {
                    stages = stages.map { if (it.stage == event.stage) it.copy(checking = true) else it }
                    publish()
                }
                is RenderEvent.Resumed -> { continued = true; note("Continuing: ${event.chunks} chunks (${event.frames} frames) were already done and were checked"); publish() }
                is RenderEvent.Restarting -> { shown = event.reason; note(event.reason); publish() }
                is RenderEvent.Retrying -> { shown = "Trying ${event.source.fileName} again: ${event.reason}"; note("Retry ${event.source.fileName}: ${event.reason}"); publish() }
                is RenderEvent.Skipped -> {
                    failedFrames += event.frame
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
                        result = EngineResult(id, EngineResult.State.FAILED, reason = "The export reported success but the video ${tilde(video)} is missing or empty. Nothing can be trusted from it.")
                    } else if (folder != null && !photosPresent(folder, jobs.size)) {
                        note("Reported success but $folder does not hold ${jobs.size} photos")
                        result = EngineResult(id, EngineResult.State.FAILED, reason = "The export reported success but the photo folder ${tilde(folder)} does not hold all ${jobs.size} photos. Nothing can be trusted from it.")
                    } else {
                        note("Wrote ${video ?: folder}")
                        result = EngineResult(id, EngineResult.State.FINISHED, video, folder, jobs.size)
                        withContext(NonCancellable) { remember(failedFrames.isEmpty()) }
                        withContext(NonCancellable) { removeTree(dir); deleteRequest(project, installed.id) }
                    }
                }
                is RenderEvent.Incomplete -> {
                    note("Incomplete: ${event.missing.size} of ${jobs.size} frames could not be made")
                    result = EngineResult(id, EngineResult.State.INCOMPLETE, event.file, event.photos, jobs.size, event.missing)
                    withContext(NonCancellable) { deleteRequest(project, installed.id) }
                }
                is RenderEvent.ResumeRefused -> {
                    note("Earlier export cannot be continued: ${event.differences.joinToString("; ")}")
                    result = EngineResult(
                        id, EngineResult.State.FAILED,
                        reason = "The earlier export cannot be continued because " + event.differences.joinToString("; ") + ". Nothing was changed.",
                        canRestart = true,
                    )
                }
                is RenderEvent.Failed -> {
                    note("Failed: ${event.reason}")
                    result = EngineResult(id, EngineResult.State.FAILED, reason = event.reason, canContinue = hasFinishedChunks())
                }
            }
        }
        return result ?: EngineResult(id, EngineResult.State.FAILED, reason = "The export ended without saying how.", canContinue = hasFinishedChunks())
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
            // The journal says which program made the photos; it is offered only with that one.
            val maker = if (engine == EngineKind.ADOBE.id && form.finals == FinalsProgram.LIGHTROOM) LightroomFinals.MAKER_ID else engine
            if (found == null || found.journal.chunks.isEmpty() || found.journal.fingerprint.engine != maker) return@mapNotNull null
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
        form.engines?.let { p["engines"] = it.joinToString(",") }
        form.finals?.let { p["finals"] = it.id }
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
            engines = p.getProperty("engines")?.split(",")?.filter { it.isNotBlank() }?.takeIf { it.isNotEmpty() },
            finals = FinalsProgram.LIGHTROOM.takeIf { it.id == p.getProperty("finals") },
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

    /** Stops the export for quitting; finished chunks stay so the next start can continue. Waits a few seconds at most, longer while Lightroom closes. */
    fun stopForQuit() {
        val running = job ?: return
        running.cancel()
        runBlocking { withTimeoutOrNull(if (_usesLightroom.value) LIGHTROOM_QUIT_WAIT_MILLIS else QUIT_WAIT_MILLIS) { running.join() } }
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
        if (_form.value.finals != null) out.appendLine("Finals made with: $LIGHTROOM_NAME ${status.lightroom?.version ?: "(not available)"}")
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
        is ExportRun.Running -> "running, ${run.done} of ${run.total} frames, ${run.failed.size} failed" +
            (run.stage?.let { ", stage ${it.text}" } ?: "") +
            (if (run.stages.isEmpty()) "" else " (stages: ${run.stages.joinToString(", ") { it.text }})") +
            (if (run.engineCount > 1) ", engine ${run.engineNumber} of ${run.engineCount} (${run.engine})" else "") +
            (run.deflicker?.let { ", $it" } ?: "")
        is ExportRun.Finished -> "finished, ${run.frames} frames"
        is ExportRun.Incomplete -> "incomplete, ${run.missing.size} of ${run.total} frames missing"
        is ExportRun.Failed -> "failed: ${run.reason}"
        is ExportRun.Cancelled -> "cancelled after ${run.done} frames"
        is ExportRun.Results -> "${run.results.size} of ${run.expected} engines ended: " + run.results.joinToString("; ") { it.text }
    }

    companion object {
        fun formatTitle(format: PhotoFormat): String = when (format) {
            PhotoFormat.TIFF16 -> "16-bit TIFF"
            PhotoFormat.TIFF8 -> "8-bit TIFF"
            PhotoFormat.JPEG -> "JPEG"
        }

        /** The neutral deflicker line from what the record holds: whether it has offsets, and its analysis. */
        internal fun deflickerLineOf(hasOffsets: Boolean, analysis: DeflickerAnalysis?): String = when {
            hasOffsets -> when (analysis?.state) {
                DeflickerState.BEST_EFFORT -> "Deflicker: applied. It did not fully converge, so the best correction is used."
                DeflickerState.STALE -> "Deflicker: applied, but measured before your last edits."
                else -> "Deflicker: applied."
            }
            analysis != null -> "Deflicker: it was run, and no correction was needed or possible, so none is applied."
            else -> "Deflicker: not applied. It has not been run for this engine, or was cleared."
        }

        /** Said in the choices for an engine with no analysis and no offsets. After Clear the record looks the same, so it claims no more than this. */
        const val NEVER_RUN_TEXT = "Deflicker has not been run, so flicker in the photos stays in the video."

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

        /** Closing took up to 9 s [TESTED: Lightroom Classic 16.1]. What is left after this is tidied up at the next start. */
        private const val LIGHTROOM_QUIT_WAIT_MILLIS = 45_000L

        private const val LIGHTROOM_NAME = "Lightroom Classic"
        private const val STOPPING = "Stopping: $LIGHTROOM_NAME finishes its photo and closes, and then your catalog is opened again. This can take up to a minute."

        /** [depth] in a few words, without the message of a failed check. */
        private fun depthWord(depth: BitDepth): String = if (depth is BitDepth.CheckFailed) "did not pass its check" else depth.text

        private fun engineLead(run: ExportRun.Running): String =
            if (run.engineCount > 1 && run.engine != null) "${engineName(run.engine)}, engine ${run.engineNumber} of ${run.engineCount}: " else ""

        /** What is being done now, for the dialog's heading: "developing photos", "compressing for sharing". */
        fun headline(run: ExportRun.Running): String {
            val what = when {
                run.stages.isEmpty() -> "getting ready"
                else -> run.stage?.stage?.action ?: "finishing"
            }
            return engineLead(run) + what
        }

        /** A line for the strip: the stage and its count, "developing photos, 640 of 1569"; without a count, the stage alone. */
        fun progressLine(run: ExportRun.Running): String {
            val stage = run.stage
            if (run.stages.isEmpty()) return "${engineLead(run)}${run.done} of ${run.total} frames"
            if (stage == null) return "${engineLead(run)}finishing"
            val count = stage.total?.let { ", ${stage.done} of $it" } ?: ""
            return "${engineLead(run)}${stage.stage.action}$count"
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
