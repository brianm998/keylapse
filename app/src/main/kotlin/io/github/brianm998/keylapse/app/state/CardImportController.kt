package io.github.brianm998.keylapse.app.state

import io.github.brianm998.keylapse.app.MissingToolException
import io.github.brianm998.keylapse.app.Wiring
import io.github.brianm998.keylapse.core.ImportNaming
import io.github.brianm998.keylapse.metadata.CardPhoto
import io.github.brianm998.keylapse.metadata.CardScan
import io.github.brianm998.keylapse.metadata.ImportIssue
import io.github.brianm998.keylapse.platform.DiskSpace
import io.github.brianm998.keylapse.transfer.CardCopy
import io.github.brianm998.keylapse.transfer.CopyFailure
import io.github.brianm998.keylapse.transfer.CopyRefused
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.time.LocalDate
import kotlin.coroutines.CoroutineContext

/** What the user chose in the card import dialog. The sequence name and the source are never saved. */
data class CardImportForm(
    val source: String = "",
    /** The folder the new sequence folder is made in. */
    val destination: String = "",
    val sequenceName: String = "",
    val datePrefix: Boolean = true,
    val renamePhotos: Boolean = true,
)

/** What a scan found on the card. */
class CardContents(
    val root: Path,
    /** In copy order: capture time, photos without one last, then path. */
    val photos: List<CardPhoto>,
    val skipped: Int,
    val issues: List<ImportIssue>,
) {
    val totalBytes: Long = photos.sumOf { it.size }
    val firstDate: LocalDate? = photos.firstNotNullOfOrNull { it.localCaptureTime }?.toLocalDate()
    val lastDate: LocalDate? = photos.mapNotNull { it.localCaptureTime }.maxOrNull()?.toLocalDate()
}

sealed interface CardScanState {
    data object Idle : CardScanState
    data class Scanning(val what: String, val done: Int, val total: Int) : CardScanState
    data object Cancelled : CardScanState
    data class Failed(val message: String) : CardScanState
    /** ExifTool is missing: the dialog shows where to get it. */
    data class NoExifTool(val message: String) : CardScanState
    data class Ready(val contents: CardContents) : CardScanState
}

/** What the choices come to. [problems] stop the import; each is a plain sentence. */
data class CardImportSummary(
    val folderName: String? = null,
    /** The full folder that will hold the photos. */
    val folder: Path? = null,
    /** A real file name of the first photo as it will be written. */
    val exampleName: String? = null,
    val folderExists: Boolean = false,
    val notes: List<String> = emptyList(),
    val problems: List<String> = emptyList(),
) {
    val canStart: Boolean get() = problems.isEmpty()
}

/** The result of a copy that has ended, for the final summary. */
class CardImportOutcome(
    val folder: Path,
    val copied: Int,
    val alreadyThere: Int,
    val renamedForClash: Int,
    val withoutCaptureDate: Int,
    val failed: List<CopyFailure>,
    val notAttempted: Int,
    val cancelled: Boolean,
    val stopped: String?,
    val warnings: List<String>,
    /** True only when every photo was copied and checked, or was already there. */
    val complete: Boolean,
)

sealed interface CardRun {
    data object Idle : CardRun

    data class Running(
        val filesDone: Int,
        val filesTotal: Int,
        val bytesDone: Long,
        val bytesTotal: Long,
        val current: String?,
        val secondsLeft: Long?,
        val cancelling: Boolean,
    ) : CardRun {
        val fraction: Float get() = if (bytesTotal <= 0) 0f else (bytesDone.toFloat() / bytesTotal).coerceIn(0f, 1f)
    }

    data class Finished(val outcome: CardImportOutcome) : CardRun

    /** The import did not start or stopped for a reason that is not a photo's. Nothing is claimed as copied. */
    data class Failed(val reason: String) : CardRun
}

/**
 * Import from a camera card (D15), following [ExportController]: the form, the scan, a summary with problems and the
 * run are state flows. Scanning, reading metadata and copying run on [ioContext]. The card is only read.
 */
class CardImportController(
    private val scope: CoroutineScope,
    private val wiring: Wiring,
    private val store: CardImportStore = CardImportStore(wiring.importOptionsFile),
    private val ioContext: CoroutineContext = Dispatchers.IO,
    private val nanoTime: () -> Long = System::nanoTime,
    private val disk: DiskSpace = object : DiskSpace {
        override fun freeBytes(path: Path): Long? {
            var p: Path? = path.toAbsolutePath()
            while (p != null && !Files.exists(p)) p = p.parent
            return p?.let { runCatching { wiring.disk.availableBytes(it) }.getOrNull() }
        }
    },
    private val copier: CardCopy = CardCopy(disk),
    private val batchSize: Int = 50,
) {
    private val _form = MutableStateFlow(store.load().let { CardImportForm(destination = it.destination, datePrefix = it.datePrefix, renamePhotos = it.renamePhotos) })
    private val _scan = MutableStateFlow<CardScanState>(CardScanState.Idle)
    private val _summary = MutableStateFlow(CardImportSummary(problems = listOf(NO_SOURCE)))
    private val _run = MutableStateFlow<CardRun>(CardRun.Idle)
    private val _dialog = MutableStateFlow(false)
    private val _notice = MutableStateFlow<String?>(null)

    val form: StateFlow<CardImportForm> = _form
    val scan: StateFlow<CardScanState> = _scan
    val summary: StateFlow<CardImportSummary> = _summary
    val run: StateFlow<CardRun> = _run
    val dialogOpen: StateFlow<Boolean> = _dialog

    /** A line for the user about something refused while the dialog is busy. */
    val notice: StateFlow<String?> = _notice

    /** Missing programs, to show where to get them. Only ExifTool matters here. */
    val toolProblems = wiring.toolProblems.filter { it.tool.equals("exiftool", ignoreCase = true) }

    @Volatile
    private var scanJob: Job? = null

    @Volatile
    private var copyJob: Job? = null

    @Volatile
    private var generation = 0

    @Volatile
    private var cancelCopy = false

    val isRunning: Boolean get() = copyJob?.isActive == true

    init {
        recompute()
    }

    // ---- the dialog ----

    fun open() {
        if (!isRunning && _run.value !is CardRun.Idle) _run.value = CardRun.Idle
        _notice.value = null
        _dialog.value = true
        if (toolProblems.isNotEmpty() && _scan.value is CardScanState.Idle) {
            _scan.value = CardScanState.NoExifTool(toolProblems.first().why)
        }
        recompute()
    }

    fun close() {
        _dialog.value = false
    }

    /** The reason to refuse opening another folder now, or null. */
    fun refusal(): String? =
        if (!isRunning) null
        else "A card import is running. Cancel it or wait for it to finish before opening another folder.".also { _notice.value = it }

    fun update(change: (CardImportForm) -> CardImportForm) {
        val before = _form.value
        val after = change(before)
        _form.value = after
        if (after.destination != before.destination || after.datePrefix != before.datePrefix || after.renamePhotos != before.renamePhotos) {
            try {
                store.save(ImportOptions(after.destination, after.datePrefix, after.renamePhotos))
            } catch (e: IOException) {
                System.err.println("Could not save the import options: ${e.message}")
            }
        }
        recompute()
    }

    /** Back to the choices after a result has been read. */
    fun dismissResult() {
        if (!isRunning) _run.value = CardRun.Idle
        recompute()
    }

    // ---- scanning ----

    /** Chooses the card or folder to read from. Stops a scan that is still running and starts a new one. */
    fun setSource(source: Path) {
        if (isRunning) return
        scanJob?.cancel()
        val id = ++generation
        _form.value = _form.value.copy(source = source.toString())
        val metadata = try {
            wiring.metadata(wiring.workBase.toAbsolutePath().resolve(WORK_FOLDER))
        } catch (e: MissingToolException) {
            _scan.value = CardScanState.NoExifTool(e.message.orEmpty())
            recompute()
            return
        }
        _scan.value = CardScanState.Scanning("Looking for photos", 0, 0)
        recompute()
        fun mine() = id == generation
        scanJob = scope.launch(ioContext) {
            try {
                if (!Files.isDirectory(source)) throw IOException("That folder is not there: $source")
                val listing = CardScan.list(source)
                ensureActive()
                if (mine()) _scan.value = CardScanState.Scanning("Reading capture times", 0, listing.files.size)
                val photos = CardScan.read(source, listing.files, metadata, batchSize) { done, total ->
                    if (mine()) _scan.value = CardScanState.Scanning("Reading capture times", done, total)
                }
                ensureActive()
                if (mine()) {
                    val ordered = photos.sortedWith(
                        compareBy<CardPhoto, java.time.LocalDateTime?>(nullsLast()) { it.localCaptureTime }.thenBy { it.relativePath },
                    )
                    _scan.value = CardScanState.Ready(CardContents(source, ordered, listing.skippedCount, listing.issues))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: MissingToolException) {
                if (mine()) _scan.value = CardScanState.NoExifTool(e.message.orEmpty())
            } catch (e: Exception) {
                if (mine()) _scan.value = CardScanState.Failed("The card could not be read: ${e.message ?: e.javaClass.simpleName}")
            }
            if (mine()) recompute()
        }
    }

    // ---- the summary ----

    fun recompute() {
        _summary.value = summarize(_form.value, _scan.value)
    }

    /** Checks the choices against the scan, the destination and the disk. Reads files, writes none. */
    internal fun summarize(form: CardImportForm, scan: CardScanState): CardImportSummary {
        val problems = ArrayList<String>()
        val notes = ArrayList<String>()
        val contents = (scan as? CardScanState.Ready)?.contents
        when {
            form.source.isBlank() -> problems += NO_SOURCE
            scan is CardScanState.Scanning -> problems += "Wait for the card to be read."
            scan is CardScanState.NoExifTool -> problems += "ExifTool is needed to read the photos' capture times. See where to get it below."
            scan is CardScanState.Failed -> problems += scan.message
            scan is CardScanState.Cancelled -> problems += "Reading the card was cancelled. Choose the card again."
            contents != null && contents.photos.isEmpty() -> problems += "There are no raw photos in that folder. Choose the card's folder, or the folder that holds the photos."
        }
        if (contents != null && contents.issues.isNotEmpty()) {
            notes += "${contents.issues.size} places on the card could not be read, so photos in them are not included."
        }
        val cleaned = ImportNaming.cleanName(form.sequenceName)
        if (cleaned == null) problems += "Give the sequence a name."
        else if (cleaned != form.sequenceName.trim()) notes += "The name is used as \"$cleaned\" because the system does not allow some characters."
        val first = contents?.photos?.firstNotNullOfOrNull { it.localCaptureTime }
        if (form.datePrefix && contents != null && contents.photos.isNotEmpty() && first == null) {
            notes += "No photo has a capture date, so the folder name cannot start with the date."
        }
        val folderName = cleaned?.let { ImportNaming.folderName(it, first, form.datePrefix) }
        val parent: Path? = if (form.destination.isBlank()) {
            problems += "Choose the folder to put the new sequence folder in."
            null
        } else {
            val p = runCatching { Path.of(form.destination.trim()).toAbsolutePath().normalize() }.getOrNull()
            if (p == null) problems += "That destination is not a usable folder path."
            else if (Files.exists(p) && !Files.isDirectory(p)) problems += "The destination is a file, not a folder."
            else if (!Files.exists(p)) problems += "The destination folder does not exist."
            p?.takeIf { Files.isDirectory(it) }
        }
        val folder = if (parent != null && folderName != null) parent.resolve(folderName) else null
        val exists = folder != null && Files.exists(folder, LinkOption.NOFOLLOW_LINKS)
        if (folder != null && exists && !Files.isDirectory(folder)) {
            problems += "A file named $folderName is already in the destination. Choose another name."
        } else if (exists) {
            notes += "This folder already exists. Photos will be added to it and nothing there will be replaced."
        }
        if (contents != null && contents.photos.isNotEmpty() && folder != null && problems.isEmpty()) {
            try {
                notes += copier.preflight(contents.root, folder, contents.photos, form.renamePhotos)
            } catch (e: CopyRefused) {
                problems += e.message ?: "The import cannot start."
            } catch (e: IOException) {
                problems += "The destination cannot be used: ${e.message ?: e.javaClass.simpleName}"
            }
        }
        val example = contents?.photos?.firstOrNull()?.let {
            ImportNaming.fileName(it.path.fileName.toString(), it.localCaptureTime, form.renamePhotos)
        }
        return CardImportSummary(folderName, folder, example, exists, notes, problems)
    }

    // ---- running ----

    /** Copies the photos. Returns null when the choices do not allow it. */
    fun start(): Job? {
        if (isRunning) return null
        recompute()
        val contents = (_scan.value as? CardScanState.Ready)?.contents ?: return null
        val s = _summary.value
        val folder = s.folder
        if (!s.canStart || folder == null) return null
        val rename = _form.value.renamePhotos
        cancelCopy = false
        val begun = nanoTime()
        _run.value = CardRun.Running(0, contents.photos.size, 0, contents.totalBytes, null, null, false)
        val job = scope.launch(ioContext) {
            try {
                val result = copier.copy(
                    contents.root, folder, contents.photos, rename,
                    isCancelled = { cancelCopy },
                    progress = { p ->
                        val elapsed = (nanoTime() - begun) / 1e9
                        val left = if (p.bytesDone > 0 && elapsed >= MIN_SECONDS_FOR_ESTIMATE && p.bytesTotal >= p.bytesDone) {
                            ((p.bytesTotal - p.bytesDone) * elapsed / p.bytesDone).toLong()
                        } else null
                        _run.value = CardRun.Running(p.filesDone, p.filesTotal, p.bytesDone, p.bytesTotal, p.current, left, cancelCopy)
                    },
                )
                _run.value = CardRun.Finished(
                    CardImportOutcome(
                        folder, result.copied.size, result.alreadyThere.size, result.renamed.size,
                        result.withoutCaptureTime.size, result.failed, result.notAttempted.size,
                        result.cancelled, result.stopped, result.warnings, result.complete,
                    ),
                )
            } catch (e: CopyRefused) {
                _run.value = CardRun.Failed(e.message ?: "The import cannot start.")
            } catch (e: Exception) {
                _run.value = CardRun.Failed("The import stopped: ${e.message ?: e.javaClass.simpleName}")
            }
        }
        copyJob = job
        return job
    }

    /** Cancels the scan or the copy. A copy stops within a few megabytes and removes its part file. */
    fun cancel() {
        val running = _run.value
        if (isRunning) {
            cancelCopy = true
            if (running is CardRun.Running) _run.value = running.copy(cancelling = true)
            return
        }
        if (scanJob?.isActive == true) {
            generation++
            scanJob?.cancel()
            _scan.value = CardScanState.Cancelled
            recompute()
        }
    }

    /** Stops what is running for quitting and waits until the part file is gone. */
    fun stopForQuit() {
        scanJob?.cancel()
        val running = copyJob?.takeIf { it.isActive } ?: return
        cancelCopy = true
        runBlocking { withTimeoutOrNull(QUIT_WAIT_MILLIS) { running.join() } }
    }

    companion object {
        const val WORK_FOLDER = "card-import"
        private const val NO_SOURCE = "Choose the card or folder to import from."
        private const val MIN_SECONDS_FOR_ESTIMATE = 2.0
        private const val QUIT_WAIT_MILLIS = 20_000L
    }
}
