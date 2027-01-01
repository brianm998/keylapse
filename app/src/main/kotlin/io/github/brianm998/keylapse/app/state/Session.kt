package io.github.brianm998.keylapse.app.state

import io.github.brianm998.keylapse.app.MissingToolException
import io.github.brianm998.keylapse.app.Wiring
import io.github.brianm998.keylapse.core.FrameInfo
import io.github.brianm998.keylapse.metadata.ExifRecord
import io.github.brianm998.keylapse.metadata.ExifToolException
import io.github.brianm998.keylapse.metadata.FolderImport
import io.github.brianm998.keylapse.metadata.ImportIssue
import io.github.brianm998.keylapse.metadata.IssueKind
import io.github.brianm998.keylapse.metadata.MetadataSource
import io.github.brianm998.keylapse.project.FrameDiff
import io.github.brianm998.keylapse.project.FrameRecord
import io.github.brianm998.keylapse.project.Project
import io.github.brianm998.keylapse.project.ProjectFile
import io.github.brianm998.keylapse.project.ProjectFormatException
import io.github.brianm998.keylapse.project.WorkingFolder
import io.github.brianm998.keylapse.project.WorkingFolderException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import io.github.brianm998.keylapse.app.thumbs.EngineProgress
import io.github.brianm998.keylapse.project.RenderEntry
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.coroutines.CoroutineContext

/** What the user sees of an import or reopen that is going on, or how the last one ended. */
sealed interface ImportState {
    data object Idle : ImportState

    data class Running(val what: String, val done: Int, val total: Int) : ImportState {
        val fraction: Float get() = if (total <= 0) 0f else (done.toFloat() / total).coerceIn(0f, 1f)
    }

    data class Finished(val frames: Int) : ImportState

    /** The message is in words for the user and says what to do next when there is something to do. */
    data class Failed(val message: String) : ImportState

    data object Cancelled : ImportState
}

/** What was read from the files of the open sequence. Not saved in the project: it is read again on opening. */
data class SequenceDetails(
    val folder: Path?,
    /** Metadata by file name. */
    val infos: Map<String, FrameInfo>,
    val issues: List<ImportIssue>,
)

/** How the source folder differs from what the project recorded. Reported when a project is reopened. */
data class SourceReport(
    val folderMissing: Boolean,
    val missing: List<String>,
    val changed: List<String>,
    val added: List<String>,
) {
    val isClean: Boolean get() = !folderMissing && missing.isEmpty() && changed.isEmpty() && added.isEmpty()

    /** Plain sentences, one per problem. Empty when [isClean]. */
    fun sentences(folder: String?): List<String> = buildList {
        if (folderMissing) add("The source folder${folder?.let { " $it" }.orEmpty()} is not there. Nothing can be rendered until it is back.")
        if (missing.isNotEmpty()) add("${count(missing.size)} no longer in the source folder: ${list(missing)}.")
        if (changed.isNotEmpty()) add("${count(changed.size)} changed since the project was saved: ${list(changed)}.")
        if (added.isNotEmpty()) add("${count(added.size)} new in the source folder and not in the project: ${list(added)}.")
    }

    private fun count(n: Int) = if (n == 1) "1 file is" else "$n files are"

    private fun list(names: List<String>) =
        names.take(LIST_LIMIT).joinToString(", ") + if (names.size > LIST_LIMIT) " and ${names.size - LIST_LIMIT} more" else ""

    private companion object {
        const val LIST_LIMIT = 5
    }
}

/**
 * Opens folders and projects in the background: reads the metadata with progress, lists what is wrong in plain
 * words, builds the project, and hands it to [app]. Everything here runs in [scope] and can be cancelled with
 * [cancel]. It reads the source folder only; its own files go to the working folder.
 */
class Session(
    private val scope: CoroutineScope,
    internal val wiring: Wiring,
    val app: AppState,
    val engines: EngineController,
    val recents: RecentProjects = RecentProjects(wiring.recentFile),
    private val ioContext: CoroutineContext = Dispatchers.IO,
    private val batchSize: Int = 50,
    private val statusDelayMillis: Long = 3_000,
) {
    private val _importState = MutableStateFlow<ImportState>(ImportState.Idle)
    private val _details = MutableStateFlow<SequenceDetails?>(null)
    private val _sourceReport = MutableStateFlow<SourceReport?>(null)
    private val _recent = MutableStateFlow(recents.list())

    val importState: StateFlow<ImportState> = _importState
    val details: StateFlow<SequenceDetails?> = _details
    val sourceReport: StateFlow<SourceReport?> = _sourceReport
    val recent: StateFlow<List<RecentEntry>> = _recent

    private val _newProjects = MutableStateFlow(0)

    // The last known status of each sequence, for the Recent list. It is read from one small file; no project is loaded.
    private val statusStore = SequenceStatusStore(wiring.recentFile.toAbsolutePath().resolveSibling("sequence-status.json"))
    private val statusLock = Any()
    private val summaries = HashMap(statusStore.load())
    private val _status = MutableStateFlow<Map<String, SequenceSummary>>(HashMap(summaries))
    private val live = HashMap<String, Pair<EngineProgress?, RenderEntry?>>()
    private var statusSeen: OpenSequence? = null
    private var statusWrite: Job? = null
    private var asyncWrite: Job? = null

    /** The summaries by [SequenceStatusStore.key]; an entry without one shows only its name. */
    val status: StateFlow<Map<String, SequenceSummary>> = _status

    init {
        scope.launch { app.sequence.collect { noteSequence(it) } }
    }

    /** Tells the session what the views know: the preview count and last render of the open sequence's engine. */
    internal fun updateLive(file: Path, progress: EngineProgress?, record: RenderEntry?) {
        synchronized(statusLock) { live[SequenceStatusStore.key(file)] = progress to record }
        val seq = app.sequence.value
        if (seq != null && seq.file == file) noteSequence(seq)
    }

    private fun noteSequence(seq: OpenSequence?) {
        val closed = synchronized(statusLock) {
            val before = statusSeen
            statusSeen = seq
            if (seq != null) summarize(seq)
            before != null && before.file != seq?.file
        }
        if (closed) writeStatusAsync() else if (seq != null) scheduleStatusWrite()
    }

    private fun summarize(seq: OpenSequence) {
        val key = SequenceStatusStore.key(seq.file)
        val (progress, record) = live[key] ?: (null to null)
        val next = SequenceSummary.of(seq.project, progress, record, summaries[key])
        if (summaries[key] != next) {
            summaries[key] = next
            _status.value = HashMap(summaries)
        }
    }

    private fun scheduleStatusWrite() {
        synchronized(statusLock) {
            if (statusWrite?.isActive == true) return
            statusWrite = scope.launch(ioContext) {
                delay(statusDelayMillis)
                writeStatus()
            }
        }
    }

    private fun writeStatusAsync() {
        val job = scope.launch(ioContext) { writeStatus() }
        synchronized(statusLock) { asyncWrite = job }
    }

    /** Waits for the status writes started so far; tests use it before they touch the status file. */
    internal suspend fun awaitStatusWrites() {
        val jobs = synchronized(statusLock) { listOfNotNull(asyncWrite, statusWrite) }
        jobs.forEach { it.join() }
    }

    private fun writeStatus() {
        synchronized(statusLock) {
            val keep = recents.list().map { SequenceStatusStore.key(it.file) }.toSet()
            statusStore.save(summaries, keep)
        }
    }

    /** Writes the status now, including the open sequence. For quitting; a failure never stops anything. */
    fun flushStatus() {
        synchronized(statusLock) { app.sequence.value?.let { summarize(it) } }
        writeStatus()
    }

    /** Counts the projects made by importing a new folder. It does not change when a saved project is opened. */
    val newProjects: StateFlow<Int> = _newProjects

    @Volatile
    private var job: Job? = null

    val isBusy: Boolean get() = job?.isActive == true

    /** Returns a reason when no other folder may be opened now (a card import is running), else null. */
    @Volatile
    var openGuard: () -> String? = { null }

    /** The first frame's source file, for the engine check; null when no sequence is open or the file is not there. */
    fun sampleFile(): Path? {
        val seq = app.sequence.value ?: return null
        val name = seq.project.frames.firstOrNull()?.name ?: return null
        return Path.of(seq.project.sourceFolder).resolve(name).takeIf { Files.isRegularFile(it) }
    }

    /** The file that records how the last final render of [project] ended, in its working folder. */
    fun renderRecordFile(project: Project): Path =
        wiring.workBase.toAbsolutePath().resolve(workName(Path.of(project.sourceFolder))).resolve(io.github.brianm998.keylapse.project.RenderRecordStore.FILE_NAME)

    /** The folder for the engine's test renders of the open project. */
    fun checkFolder(): Path? = app.sequence.value?.project?.let {
        wiring.workBase.toAbsolutePath().resolve(workName(Path.of(it.sourceFolder))).resolve("finals").resolve("verify")
    }

    /** Runs the engine's bit-depth check on the first frame of the open sequence, in the background. */
    fun runEngineCheck(): Job? {
        val sample = sampleFile()
        val folder = checkFolder()
        if (sample == null || folder == null) {
            engines.reportCheckProblem("The first photo is not in the source folder, so the check has no photo to use.")
            return null
        }
        return engines.runCheck(sample, folder)
    }

    /** Stops the import or reopen that is running. The source folder is untouched; the state becomes Cancelled. */
    fun cancel() {
        job?.cancel()
    }

    /** Shows [message] as a failed open, for a request that cannot be started. */
    fun failWith(message: String) {
        _importState.value = ImportState.Failed(message)
    }

    /** Dismisses a Failed or Cancelled message. */
    fun clearMessage() {
        if (_importState.value is ImportState.Failed || _importState.value is ImportState.Cancelled) _importState.value = ImportState.Idle
    }

    /** Opens [folder]. If it has a saved project, that project is opened with its edits; otherwise a new one is made. */
    fun importFolder(folder: Path): Job = start { importNow(folder) }

    fun openProject(file: Path): Job = start { openNow(file) }

    private fun start(body: suspend () -> Unit): Job {
        openGuard()?.let { reason ->
            failWith(reason)
            return Job().also { it.complete() }
        }
        job?.takeIf { it.isActive }?.let { return it }
        _importState.value = ImportState.Running("Starting", 0, 0)
        val started = scope.launch(ioContext) {
            try {
                body()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Failure) {
                _importState.value = ImportState.Failed(e.message.orEmpty())
            } catch (e: MissingToolException) {
                _importState.value = ImportState.Failed(e.message.orEmpty())
            } catch (e: Exception) {
                _importState.value = ImportState.Failed("Something went wrong: ${e.message ?: e.javaClass.simpleName}")
            }
        }
        // A job cancelled before its first line ran never reaches the catch above, so the state is set here.
        started.invokeOnCompletion { if (it is CancellationException) _importState.value = ImportState.Cancelled }
        job = started
        return started
    }

    private class Failure(message: String) : Exception(message)

    private suspend fun importNow(folder: Path) {
        if (!Files.isDirectory(folder)) throw Failure("$folder is not a folder.")
        val file = projectFile(wiring.projectBase, workName(folder))
        // Anything at either place may hold the user's edits, so it is opened or refused, never replaced.
        listOf(file, projectFile(wiring.workBase, workName(folder))).firstOrNull { Files.exists(it) }?.let { return openNow(it) }
        // A new project replaces the open one, so the open one's edits must be on disk first.
        requireSaved()
        val files = try {
            FolderImport.listRaws(folder)
        } catch (e: IOException) {
            throw Failure("The folder $folder cannot be read: ${e.message}")
        }
        if (files.isEmpty()) {
            throw Failure("No raw photos were found directly in $folder. Choose the folder that holds the photos themselves, not a folder of folders.")
        }
        _importState.value = ImportState.Running("Checking the engine", 0, files.size)
        val engine = engines.refresh(followProject = false)
        val ref = engine.installed ?: throw Failure(
            (engine.problem ?: "No engine is available.") + " See the list of missing programs for where to get them.",
        )
        val work = try {
            WorkingFolder.requireOutside(file.parent, folder)
            WorkingFolder.create(wiring.workBase, workName(folder), folder)
        } catch (e: WorkingFolderException) {
            throw Failure(e.message.orEmpty())
        } catch (e: IOException) {
            throw Failure("The working folder cannot be made: ${e.message}")
        }
        val source = wiring.metadata(work.settings)
        val names = files.map { it.fileName.toString() }
        val records = readAll(files, source, "Reading photo information")
        val imported = FolderImport.assemble(names, records)
        val sequence = imported.sequence
        if (sequence.size == 0) {
            throw Failure("None of the ${files.size} raw files in $folder could be read, so there is nothing to open.")
        }
        val onDisk = FrameDiff.scan(folder) { FolderImport.isSupportedRaw(it.fileName.toString()) }.associateBy { it.name }
        val frames = sequence.frames.mapNotNull { onDisk[it.fileName] }
        val project = Project(sourceFolder = folder.toAbsolutePath().toString(), frames = frames, engine = ref)
        try {
            ProjectFile.save(file, project)
        } catch (e: IOException) {
            throw Failure("The project could not be saved in ${file.parent}: ${e.message}")
        }
        currentCoroutineContext().ensureActive()
        _sourceReport.value = null
        _details.value = SequenceDetails(folder, sequence.frames.associateBy { it.fileName }, imported.issues)
        app.open(file, project)
        engines.refresh()
        remember(file, folder)
        _importState.value = ImportState.Finished(frames.size)
        _newProjects.value += 1
    }

    private fun requireSaved() {
        app.save()
        (app.saveStatus.value as? SaveStatus.Failed)?.let {
            throw Failure("The open project has edits that could not be saved, so nothing else was opened: ${it.message}")
        }
    }

    private suspend fun openNow(chosen: Path) {
        // The chosen project may be the open one, so its latest edits must be on disk before it is read.
        requireSaved()
        val file = outOfCache(chosen)
        val project = load(file)
        val folder = Path.of(project.sourceFolder)
        val folderThere = Files.isDirectory(folder)
        _details.value = null
        _sourceReport.value = null
        app.open(file, project)
        engines.refresh()
        remember(file, folder)
        if (!folderThere) {
            _sourceReport.value = SourceReport(true, emptyList(), emptyList(), emptyList())
            _details.value = SequenceDetails(folder, emptyMap(), emptyList())
            _importState.value = ImportState.Finished(project.frames.size)
            return
        }
        val diff = FrameDiff.compare(project, folder) { FolderImport.isSupportedRaw(it.fileName.toString()) }
        val wanted = FolderImport.listRaws(folder)
        val work = try {
            WorkingFolder.create(wiring.workBase, workName(folder), folder)
        } catch (e: WorkingFolderException) {
            throw Failure(e.message.orEmpty())
        } catch (e: IOException) {
            throw Failure("The working folder cannot be made: ${e.message}")
        }
        val source = wiring.metadata(work.settings)
        val records = readAll(wanted, source, "Reading photo information")
        val imported = FolderImport.assemble(wanted.map { it.fileName.toString() }, records)
        val unreadable = imported.issuesOf(IssueKind.UNREADABLE).map { it.fileName }.toSet()
        _details.value = SequenceDetails(folder, imported.sequence.frames.associateBy { it.fileName }, imported.issues)
        _sourceReport.value = SourceReport(
            false,
            missing = diff.missing.map { it.name },
            changed = diff.changed.map { it.name },
            added = diff.added.map { it.name }.filter { it !in unreadable },
        )
        _importState.value = ImportState.Finished(project.frames.size)
    }

    private fun load(file: Path): Project = try {
        ProjectFile.load(file)
    } catch (e: ProjectFormatException) {
        throw Failure("The project $file cannot be opened: ${e.message}")
    } catch (e: IOException) {
        throw Failure("The project $file cannot be read: ${e.message}")
    }

    /**
     * Projects used to be saved in the cache. Moves such a [file] to the projects folder and returns its new place;
     * any other file is returned as it is. The old file goes only once the new one has been read back.
     */
    private fun outOfCache(file: Path): Path {
        val old = file.toAbsolutePath().normalize()
        val name = old.parent?.fileName?.toString() ?: return file
        if (old != projectFile(wiring.workBase, name)) return file
        val target = projectFile(wiring.projectBase, name)
        if (Files.exists(target)) return target
        val project = load(old)
        try {
            val source = Path.of(project.sourceFolder)
            if (Files.isDirectory(source)) WorkingFolder.requireOutside(target.parent, source)
            ProjectFile.save(target, project)
        } catch (e: WorkingFolderException) {
            throw Failure(e.message.orEmpty())
        } catch (e: IOException) {
            throw Failure("The project could not be moved to ${target.parent}: ${e.message}")
        }
        if (ProjectFile.encode(load(target)) == ProjectFile.encode(project)) {
            try {
                Files.deleteIfExists(old)
            } catch (_: IOException) {
                // The new copy is used from now on; a leftover does no harm.
            }
        }
        return target
    }

    private suspend fun readAll(files: List<Path>, source: MetadataSource, what: String): List<ExifRecord> {
        val out = ArrayList<ExifRecord>(files.size)
        var done = 0
        _importState.value = ImportState.Running(what, 0, files.size)
        for (batch in files.chunked(batchSize)) {
            currentCoroutineContext().ensureActive()
            try {
                out += source.read(batch)
            } catch (e: ExifToolException) {
                throw Failure("ExifTool could not read the photos: ${e.message}")
            }
            done += batch.size
            _importState.value = ImportState.Running(what, done, files.size)
        }
        return out
    }

    private fun remember(file: Path, folder: Path) {
        _recent.value = recents.add(file, folder.fileName?.toString() ?: folder.toString())
    }

    companion object {
        const val PROJECT_FILE = "sequence.keylapse.json"

        private fun projectFile(base: Path, name: String): Path = base.toAbsolutePath().normalize().resolve(name).resolve(PROJECT_FILE)

        /** A folder name for the working folder: the source folder's name and a short code of its full path. */
        fun workName(folder: Path): String {
            val full = folder.toAbsolutePath().normalize().toString()
            val plain = (folder.fileName?.toString() ?: "sequence").replace(Regex("[^A-Za-z0-9._-]"), "_").trimStart('.').ifEmpty { "sequence" }
            return "$plain-" + "%08x".format(full.hashCode())
        }
    }
}
