package io.github.brianm998.keylapse.app.state

import io.github.brianm998.keylapse.app.ui.export.sizeText
import io.github.brianm998.keylapse.core.corpus.ResolutionClass
import io.github.brianm998.keylapse.core.corpus.SequenceId
import io.github.brianm998.keylapse.core.corpus.keypoints
import io.github.brianm998.keylapse.core.corpus.requireEndKeypoints
import io.github.brianm998.keylapse.corpus.CorpusFormatException
import io.github.brianm998.keylapse.corpus.CorpusRefused
import io.github.brianm998.keylapse.corpus.CorpusSequence
import io.github.brianm998.keylapse.corpus.CorpusStore
import io.github.brianm998.keylapse.corpus.EngineSettings
import io.github.brianm998.keylapse.corpus.FrameHashing
import io.github.brianm998.keylapse.corpus.github.GithubRefused
import io.github.brianm998.keylapse.corpus.github.PackPlanner
import io.github.brianm998.keylapse.platform.DiskSpace
import io.github.brianm998.keylapse.platform.FileCloner
import io.github.brianm998.keylapse.project.EngineRef
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.coroutines.CoroutineContext

/** What an upload does when it is asked to run. */
sealed interface UploadOutcome {
    /** There is no key, so nothing was sent. */
    data object NotConfigured : UploadOutcome

    data class Done(val packsUploaded: Int, val packsSkipped: Int) : UploadOutcome
}

/**
 * The upload of a stored sequence to the private repository. The one production implementation is the only code that
 * builds the GitHub client; tests use a fake. [upload] throws [GithubRefused] (or its subclass for an interrupted transfer);
 * a finished pack is kept, so calling it again continues.
 */
interface TestDataUpload {
    /** True when a key is available (the environment or `github.env`). */
    fun isConfigured(): Boolean

    fun upload(
        sequence: CorpusSequence,
        files: List<Path>,
        staging: Path,
        capBytes: Long,
        isCancelled: () -> Boolean,
        progress: (String) -> Unit,
    ): UploadOutcome
}

enum class UploadMode { LOCAL_AND_UPLOAD, LOCAL_ONLY }

/** One engine's part of the copy, as the dialog lists it. */
data class EngineLine(val id: String, val version: String, val rendered: Boolean, val keypoints: Int)

/** What Proceed will do and what it needs, worked out without writing anything. */
data class TestDataSummary(
    val frames: Int,
    val width: Int,
    val height: Int,
    val label: String,
    val engines: List<EngineLine>,
    /** Bytes the local copy needs (0 when the sequence is already stored). */
    val neededBytes: Long,
    /** Bytes the upload stages locally (its largest pack); 0 when nothing is uploaded. */
    val stagingBytes: Long,
    val marginBytes: Long,
    /** Null when the free space is not known. */
    val freeBytes: Long?,
    val uploadBytes: Long,
    val capBytes: Long,
    val mode: UploadMode,
    /** Why the data stays local although it could not be uploaded; null when it is uploaded. */
    val localOnlyReason: String?,
    val alreadyStored: Boolean,
    /** Each stops Proceed. */
    val blocking: List<String>,
) {
    val spaceOk: Boolean get() = freeBytes == null || freeBytes >= neededBytes + stagingBytes + marginBytes
    val canProceed: Boolean get() = blocking.isEmpty()

    /** The sentences of the dialog under the numbers, in order. Every one is shown. */
    fun sentences(): List<String> = buildList {
        for (b in blocking) add(b)
        if (alreadyStored) add("This sequence is already stored here, so only its settings will be updated.")
        when {
            localOnlyReason != null -> add(localOnlyReason)
            mode == UploadMode.LOCAL_AND_UPLOAD ->
                add("GitHub publishes no remaining-space figure for release files, so Keylapse cannot check beforehand that the repository has room.")
        }
        add(METADATA_NOTE)
    }

    companion object {
        const val METADATA_NOTE = "The photos keep their metadata (serial number, location, name) and go to a private repository."
    }
}

sealed interface TestDataCopyState {
    data object Idle : TestDataCopyState

    data class Preparing(val text: String) : TestDataCopyState

    data class Ready(val summary: TestDataSummary) : TestDataCopyState

    /** [phase] is "Copying" or "Uploading". */
    data class Running(val phase: String, val text: String, val done: Int, val total: Int, val stopping: Boolean) : TestDataCopyState {
        val fraction: Float get() = if (total <= 0) 0f else (done.toFloat() / total).coerceIn(0f, 1f)
    }

    /** [complete] is true only when the local copy is verified and, when asked for, the upload finished. */
    data class Done(val message: String, val complete: Boolean) : TestDataCopyState
}

/** Everything Proceed needs, taken when the dialog opened. Later edits of the open sequence are not in it. */
private class Snapshot(
    val files: List<Path>,
    val label: String,
    val width: Int,
    val height: Int,
    val engines: List<EngineSettings>,
    val summary: TestDataSummary,
)

/**
 * The confirmation, the copy into the local corpus and the upload of File > Export Test Data…. Opening it reads files and
 * writes nothing. Proceed works on a snapshot taken at opening, so the user may keep editing; the open project and its
 * undo history are never changed. Both parts continue where they stopped when Proceed is used again, also after quitting.
 */
class TestDataCopyController(
    private val scope: CoroutineScope,
    private val session: Session,
    private val data: TestDataController,
    private val settings: () -> Settings,
    private val dataDir: Path,
    private val disk: DiskSpace,
    private val cloner: FileCloner,
    private val upload: TestDataUpload,
    private val ioContext: CoroutineContext = Dispatchers.IO,
    private val planner: PackPlanner = PackPlanner(),
    private val margin: Long = CorpusStore.DEFAULT_MARGIN,
    /** Bytes in one "GB" of the size cap: a GiB, as the planner counts. Tests make it small. */
    private val capUnit: Long = PackPlanner.GIB,
) {
    private val _state = MutableStateFlow<TestDataCopyState>(TestDataCopyState.Idle)
    private val _quitAsk = MutableStateFlow(false)

    val state: StateFlow<TestDataCopyState> = _state
    val quitAsk: StateFlow<Boolean> = _quitAsk

    @Volatile private var job: Job? = null

    @Volatile private var stop = false

    @Volatile private var snapshot: Snapshot? = null

    @Volatile private var generation = 0

    val isRunning: Boolean get() = _state.value is TestDataCopyState.Running

    private fun root(): Path = settings().corpusFolder.trim().takeIf { it.isNotEmpty() }?.let { Path.of(it) } ?: dataDir.resolve("test-corpus")

    /** Shows the confirmation. Reads the photos to describe them; writes nothing anywhere. */
    fun open(): Job? {
        if (_state.value is TestDataCopyState.Running || _state.value is TestDataCopyState.Preparing) return null
        val mine = ++generation
        snapshot = null
        _state.value = TestDataCopyState.Preparing("Reading the photos…")
        return scope.launch(ioContext) {
            val result = try {
                prepare()
            } catch (e: Exception) {
                TestDataCopyState.Done("The test data could not be prepared: ${e.message ?: e.javaClass.simpleName}", false)
            }
            if (mine == generation) _state.value = result
        }.also { job = it }
    }

    private fun prepare(): TestDataCopyState {
        if (data.menu() != TestDataMenu.Ready) {
            return TestDataCopyState.Done((data.menu() as? TestDataMenu.Disabled)?.reason ?: "The test data is not available now.", false)
        }
        val td = data.prepare() ?: return TestDataCopyState.Done("The test data is not available now.", false)
        val project = session.app.sequence.value?.project ?: return TestDataCopyState.Done("Open a sequence first.", false)
        val current = settings()
        val blocking = ArrayList<String>()
        val n = project.frames.size
        val folder = Path.of(project.sourceFolder)
        val files = project.frames.map { folder.resolve(it.name) }
        val missing = files.filterNot { Files.isRegularFile(it) }
        if (missing.isNotEmpty()) blocking += "${missing.size} source photo(s) are missing, such as ${missing.first().fileName}. Nothing can be copied."

        // Picture size from the first frame's metadata; every frame must agree.
        val infos = session.details.value?.infos.orEmpty()
        val sizes = project.frames.map { f -> infos[f.name]?.let { i -> if (i.width != null && i.height != null) i.width!! to i.height!! else null } }
        val size = sizes.firstOrNull()
        if (size == null || sizes.any { it == null }) {
            blocking += "The picture size of every photo is not known, so the sequence cannot be filed under a resolution class."
        } else if (sizes.any { it != size }) {
            blocking += "The photos have different picture sizes, so the sequence cannot be filed under one resolution class."
        }
        val (width, height) = size ?: (0 to 0)

        val engineSettings = ArrayList<EngineSettings>()
        val lines = ArrayList<EngineLine>()
        for (e in td.engines) {
            val record = project.recordOf(e.engineId)
            val points = try {
                requireEndKeypoints(e.keyframes, n, e.engineId)
                keypoints(e.keyframes, n).size
            } catch (ex: IllegalArgumentException) {
                val open = td.openEnds.filter { it.startsWith("${e.engineId}/") }.joinToString(", ") { it.substringAfter('/') }
                blocking += "${e.engineId} has no keyframe at the first and last frame" +
                    (if (open.isNotEmpty()) " and one cannot be added for $open without changing the result" else "") +
                    ", so it cannot be stored. Add keyframes there first."
                runCatching { keypoints(e.keyframes, n).size }.getOrDefault(0)
            }
            lines += EngineLine(e.engineId, e.version, e.rendered, points)
            engineSettings += EngineSettings(EngineRef(e.engineId, e.version), e.base, e.keyframes, record.deflicker, project.export)
        }

        val root = root()
        val store = CorpusStore(root, disk, cloner, margin = margin)
        var label = ""
        var alreadyStored = false
        var needed = 0L
        var uploadBytes = 0L
        var largestPack = 0L
        var free: Long? = null
        var localOnlyReason: String? = null
        val cap = current.sizeCapGb.coerceAtLeast(1) * capUnit
        val configured = upload.isConfigured()
        var fits = true
        if (missing.isEmpty() && n >= 2) {
            val frames = FrameHashing.describe(files)
            val id = SequenceId.of(frames.map { it.sha256 })
            alreadyStored = store.checkSequence(id, deep = false) == null
            label = if (alreadyStored) {
                store.open(id, deep = false)?.label ?: ""
            } else if (width > 0) {
                nextLabel(store, ResolutionClass.of(width, height))
            } else {
                ""
            }
            val space = try {
                store.space(files)
            } catch (ex: CorpusRefused) {
                blocking += ex.message ?: "The corpus folder cannot be used."
                null
            }
            free = space?.free ?: disk.freeBytes(root)
            needed = if (alreadyStored) 0L else space?.needed ?: 0L
            val plan = planner.plan(id, frames, cap)
            uploadBytes = plan.totalBytes
            fits = plan.fits
            largestPack = plan.packs.maxOfOrNull { it.size } ?: 0L
            if (!configured) {
                localOnlyReason = "There is no github.env with a key, so the data will be saved locally only."
            } else if (!fits) {
                localOnlyReason = "The upload is over GitHub's limits or your size cap (${plan.problems.joinToString(" ")}), " +
                    "so Proceed will save locally only. Nothing is sent."
            }
        } else if (n < 2) {
            blocking += "A sequence needs at least 2 photos."
        }
        val mode = if (configured && fits) UploadMode.LOCAL_AND_UPLOAD else UploadMode.LOCAL_ONLY
        val staging = if (mode == UploadMode.LOCAL_AND_UPLOAD) largestPack else 0L
        var summary = TestDataSummary(
            n, width, height, label, lines, needed, staging, margin, free, uploadBytes, cap, mode, localOnlyReason, alreadyStored, blocking,
        )
        if (!summary.spaceOk) {
            summary = summary.copy(
                blocking = blocking + "There is not enough free space here: ${sizeText(needed + staging + margin)} are needed " +
                    "(including a ${sizeText(margin)} margin) and ${sizeText(free ?: 0)} are free.",
            )
        }
        snapshot = Snapshot(files, label, width, height, engineSettings, summary)
        return TestDataCopyState.Ready(summary)
    }

    private fun nextLabel(store: CorpusStore, cls: ResolutionClass): String {
        val prefix = "seq-${cls.megapixels}mp-"
        val taken = store.list(deep = false).usable.mapNotNull { s ->
            s.label.takeIf { it.startsWith(prefix) }?.removePrefix(prefix)?.toIntOrNull()
        }
        return prefix + "%02d".format((taken.maxOrNull() ?: 0) + 1)
    }

    /** Cancel in the confirmation (or in the result): closes it. Nothing was written. While running it stops the work. */
    fun cancel() {
        when (_state.value) {
            is TestDataCopyState.Running -> {
                stop = true
                (_state.value as? TestDataCopyState.Running)?.let { _state.value = it.copy(stopping = true) }
            }
            else -> {
                generation++
                snapshot = null
                _state.value = TestDataCopyState.Idle
            }
        }
    }

    fun dismiss() = cancel()

    /** Stores the sequence in the local corpus, then uploads it. Returns the job, or null when there is nothing to proceed with. */
    fun proceed(): Job? {
        val ready = _state.value as? TestDataCopyState.Ready ?: return null
        val shot = snapshot ?: return null
        if (!ready.summary.canProceed) return null
        stop = false
        _state.value = TestDataCopyState.Running("Copying", "Copying the photos…", 0, shot.files.size, false)
        val run = scope.launch(ioContext) { _state.value = work(shot) }
        job = run
        return run
    }

    private fun work(shot: Snapshot): TestDataCopyState {
        val store = CorpusStore(root(), disk, cloner, margin = margin)
        val sequence = try {
            val added = store.add(
                shot.files, shot.label, shot.width, shot.height, shot.engines,
                isCancelled = { stop },
                progress = { done, total ->
                    _state.value = TestDataCopyState.Running("Copying", "Copying photo $done of $total…", done, total, stop)
                },
            )
            if (store.checkSequence(added.sequence.id, deep = true) != null) {
                return TestDataCopyState.Done("The copy did not pass its check. Proceed again to repeat it.", false)
            }
            added.sequence
        } catch (e: CorpusRefused) {
            return if (stop) {
                TestDataCopyState.Done("Stopped. The photos copied so far are kept; Proceed again to continue.", false)
            } else {
                TestDataCopyState.Done("The photos were not copied: ${e.message}", false)
            }
        } catch (e: CorpusFormatException) {
            return TestDataCopyState.Done("The sequence could not be stored: ${e.message}", false)
        } catch (e: IOException) {
            return TestDataCopyState.Done("The photos were not copied: ${e.message}", false)
        }
        val settingsOnly = shot.summary.alreadyStored
        val stored = if (settingsOnly) "The sequence was already stored; its settings are updated." else "The sequence is saved locally and verified."
        if (shot.summary.mode == UploadMode.LOCAL_ONLY) {
            return TestDataCopyState.Done("$stored It was not uploaded: ${shot.summary.localOnlyReason ?: "it stays local."}", true)
        }
        _state.value = TestDataCopyState.Running("Uploading", "Uploading…", 0, 0, stop)
        return try {
            when (
                upload.upload(
                    sequence, store.frameFiles(sequence), store.root.resolve(".upload"), shot.summary.capBytes, { stop },
                    { text -> _state.value = TestDataCopyState.Running("Uploading", text, 0, 0, stop) },
                )
            ) {
                UploadOutcome.NotConfigured -> TestDataCopyState.Done("$stored There is no key, so it was not uploaded.", true)
                is UploadOutcome.Done -> {
                    try {
                        store.markSynced(sequence)
                    } catch (_: IOException) {
                        // The upload itself is complete; the next corpus sync records the state when both sides are still the same.
                    }
                    TestDataCopyState.Done("$stored It is uploaded to the private repository.", true)
                }
            }
        } catch (e: GithubRefused) {
            TestDataCopyState.Done(
                "$stored The upload did not finish: ${e.message} The local copy is kept; Proceed again to continue the upload.", false,
            )
        } catch (e: IOException) {
            TestDataCopyState.Done("$stored The upload did not finish (${e.javaClass.simpleName}). The local copy is kept; Proceed again to continue.", false)
        }
    }

    // ---- quitting ----

    /** True when the app may quit now. While copying or uploading it asks first and returns false. */
    fun requestQuit(): Boolean {
        if (!isRunning) return true
        _quitAsk.value = true
        return false
    }

    fun stayOpen() {
        _quitAsk.value = false
    }

    /** Stops the work for quitting; what is done stays, and Proceed continues later. Waits a few seconds at most. */
    fun stopForQuit() {
        val running = job ?: return
        stop = true
        runBlocking { withTimeoutOrNull(QUIT_WAIT_MILLIS) { running.join() } }
    }

    private companion object {
        const val QUIT_WAIT_MILLIS = 5_000L
    }
}
