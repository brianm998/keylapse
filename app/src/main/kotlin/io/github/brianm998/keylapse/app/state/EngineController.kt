package io.github.brianm998.keylapse.app.state

import io.github.brianm998.keylapse.app.Wiring
import io.github.brianm998.keylapse.engine.ControlSpec
import io.github.brianm998.keylapse.engine.Detection
import io.github.brianm998.keylapse.engine.boostValues
import io.github.brianm998.keylapse.project.EngineLockStatus
import io.github.brianm998.keylapse.project.EngineRef
import io.github.brianm998.keylapse.project.Project
import io.github.brianm998.keylapse.verify.EngineChoice
import io.github.brianm998.keylapse.verify.EngineKind
import io.github.brianm998.keylapse.verify.EngineOption
import io.github.brianm998.keylapse.verify.EngineSelection
import io.github.brianm998.keylapse.verify.VerificationStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.CoroutineContext

/** What the panel says about the final bit depth. Only [Verified16] may be shown as "16-bit". */
sealed interface BitDepth {
    val text: String

    /** A stored check passed for this engine version on this machine. */
    data object Verified16 : BitDepth { override val text = "16-bit" }

    data object NotChecked : BitDepth { override val text = "not checked yet" }

    data object Checking : BitDepth { override val text = "checking…" }

    /** A stored check did not pass. The message is the check's own. */
    data class CheckFailed(val message: String) : BitDepth { override val text get() = "not 16-bit: $message" }

    /** The explicit route without Photoshop. */
    data object EightBit : BitDepth { override val text = EngineChoice.EIGHT_BIT_LABEL }
}

/** One line of the engine choice: available or not, and why. */
data class EngineRow(
    val kind: EngineKind,
    val name: String,
    val available: Boolean,
    val isDefault: Boolean,
    val selected: Boolean,
    /** How it works when available, or why it is not. */
    val note: String,
)

data class EngineStatus(
    val rows: List<EngineRow> = emptyList(),
    val option: EngineOption? = null,
    /** The installed engine and version the sequence would use. Null when none can be used. */
    val installed: EngineRef? = null,
    val bitDepth: BitDepth? = null,
    /** Why no engine is in use, in words for the user. */
    val problem: String? = null,
    /** The project is locked to another version than the installed one. */
    val versionChange: EngineLockStatus.VersionChanged? = null,
    /** Words about a run of the bit-depth check that could not finish. */
    val checkError: String? = null,
)

/**
 * The engine choice of the left panel. It applies the default-engine table to this machine through
 * [EngineChoice], finds the installed version, and reads the stored check result. It never says 16-bit
 * without a stored pass for exactly this version on this machine.
 */
class EngineController(
    private val scope: CoroutineScope,
    private val wiring: Wiring,
    private val app: AppState,
    private val ioContext: CoroutineContext = Dispatchers.IO,
) {
    private val _status = MutableStateFlow(EngineStatus())
    val status: StateFlow<EngineStatus> = _status

    @Volatile
    private var requested: EngineKind? = null

    @Volatile
    private var checking: Job? = null

    @Volatile
    private var checkError: String? = null

    private val probeFolder: Path get() = wiring.workBase.resolve("engine-probe")

    /** Counts refreshes as they start. A result of an older one is dropped, so the newest change wins. */
    private val generation = AtomicLong()

    init {
        // The project's engine and version can change by undo, redo, a history jump, open or close, not only by choose.
        scope.launch {
            app.sequence
                .map { it?.project?.engine }
                .distinctUntilChanged()
                .drop(1)
                .collect { refresh() }
        }
    }

    /**
     * Works out the status again. With [followProject] and a sequence open, the engine of its project is the one
     * wanted and the preference in [requested] is ignored. Without a sequence, or for a new import
     * ([followProject] false), [requested] is the engine wanted. A newer refresh makes an older result stale:
     * it is returned but not published.
     */
    suspend fun refresh(followProject: Boolean = true): EngineStatus = withContext(ioContext) {
        val mine = generation.incrementAndGet()
        val project = if (followProject) app.sequence.value?.project else null
        val store = VerificationStore(wiring.verificationFolder)
        val facts = wiring.facts(store)
        val decision = EngineChoice.decide(facts)
        val want = if (project != null) EngineKind.parse(project.engine.id) else requested
        val selection = EngineChoice.select(facts, want)
        val chosen = (selection as? EngineSelection.Chosen)?.option
        val rows = EngineKind.entries.map { kind ->
            val option = decision.options.firstOrNull { it.engine == kind }
            EngineRow(
                kind = kind,
                name = displayName(kind),
                available = option != null,
                isDefault = option != null && option == decision.default,
                selected = chosen?.engine == kind,
                note = option?.let { "previews: ${it.previews}; finals: ${it.finals}" }
                    ?: (EngineChoice.select(facts, kind) as? EngineSelection.Refused)?.reason.orEmpty(),
            )
        }
        val next = if (chosen == null) {
            EngineStatus(rows, problem = (selection as EngineSelection.Refused).reason)
        } else {
            val engine = wiring.engineFor(chosen, probeFolder)
            when (val d = engine.detect()) {
                Detection.NotInstalled -> EngineStatus(rows, chosen, problem = "The ${engine.id} engine is not installed.")
                is Detection.Broken -> EngineStatus(rows, chosen, problem = "The ${engine.id} engine does not work: ${d.reason}.")
                is Detection.Installed -> {
                    val ref = EngineRef(engine.id, d.version)
                    EngineStatus(rows, chosen, ref, bitDepth(chosen, ref, store), null, versionChange(project, ref), checkError)
                }
            }
        }
        synchronized(generation) { if (generation.get() == mine) _status.value = next }
        next
    }

    /** The controls the engine in use publishes for the installed version; empty when no engine can be used. */
    fun controls(): List<ControlSpec> {
        val current = _status.value
        val option = current.option ?: return emptyList()
        val ref = current.installed ?: return emptyList()
        return wiring.engineFor(option, probeFolder).controls(ref.version)
    }

    /** Why Boost cannot be used with the engine in use, or null when it can. */
    fun boostBlock(): String? {
        val current = _status.value
        val option = current.option ?: return "No engine is ready"
        val ref = current.installed ?: return "No engine is ready"
        val engine = wiring.engineFor(option, probeFolder)
        return if (engine.boostValues(ref.version) != null) null
        else "The ${engine.id} engine does not expose both Vibrance and Saturation"
    }

    fun refreshInBackground(): Job = scope.launch { refresh() }

    private fun bitDepth(option: EngineOption, ref: EngineRef, store: VerificationStore): BitDepth {
        if (checking?.isActive == true) return BitDepth.Checking
        if (option.isEightBitFinal) return BitDepth.EightBit
        val record = store.lookup(ref.id, ref.version) ?: return BitDepth.NotChecked
        return if (record.passed) BitDepth.Verified16 else BitDepth.CheckFailed(record.bitDepthMessage)
    }

    private fun versionChange(project: Project?, ref: EngineRef): EngineLockStatus.VersionChanged? =
        project?.checkEngine(ref) as? EngineLockStatus.VersionChanged

    /** Uses [kind] from now on: for the next import, and for the open project, which is then locked to it. */
    suspend fun choose(kind: EngineKind) {
        requested = kind
        checkError = null
        val after = refresh(followProject = false)
        val ref = after.installed
        val project = app.sequence.value?.project
        if (ref != null && project != null && project.engine.id != ref.id) {
            app.execute(EditCommand.ChangeEngine(ref))
        }
        refresh()
    }

    fun chooseInBackground(kind: EngineKind): Job = scope.launch { choose(kind) }

    /** The user accepted the new version: the project is locked to it, and every frame is rendered again. */
    suspend fun acceptVersionChange() {
        val ref = _status.value.versionChange?.installed ?: return
        app.execute(EditCommand.ChangeEngine(ref))
        refresh()
    }

    fun acceptVersionChangeInBackground(): Job = scope.launch { acceptVersionChange() }

    /** The user declined the new version: the project is closed, unchanged. */
    fun declineVersionChange() {
        app.closeSequence()
        _status.value = _status.value.copy(versionChange = null)
    }

    /**
     * Runs the bit-depth and settings checks for the installed version on [sample] and stores the result.
     * The engine writes only into [workFolder]. The check can be cancelled with [cancelCheck].
     */
    fun runCheck(sample: Path, workFolder: Path): Job {
        checking?.takeIf { it.isActive }?.let { return it }
        val current = _status.value
        val option = current.option
        val ref = current.installed
        val job = scope.launch(ioContext) {
            if (option == null || ref == null || option.isEightBitFinal) return@launch
            checkError = null
            try {
                val store = VerificationStore(wiring.verificationFolder)
                wiring.verifier(store).verify(wiring.engineFor(option, workFolder), ref.version, sample)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                checkError = "The check could not run: ${e.message ?: e.javaClass.simpleName}"
            }
        }
        checking = job
        _status.value = current.copy(bitDepth = BitDepth.Checking, checkError = null)
        job.invokeOnCompletion { scope.launch { refresh() } }
        return job
    }

    /** Tells the user why the check cannot start. */
    fun reportCheckProblem(message: String) {
        checkError = message
        _status.value = _status.value.copy(checkError = message)
    }

    fun cancelCheck() {
        checking?.cancel()
    }

    private fun displayName(kind: EngineKind) = when (kind) {
        EngineKind.ADOBE -> "Adobe (DNG Converter, Photoshop)"
        EngineKind.RAWTHERAPEE -> "RawTherapee"
    }
}
