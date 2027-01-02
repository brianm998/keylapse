package io.github.brianm998.keylapse.app.state

import io.github.brianm998.keylapse.app.Wiring
import io.github.brianm998.keylapse.engine.ControlSpec
import io.github.brianm998.keylapse.engine.Detection
import io.github.brianm998.keylapse.engine.boostValues
import io.github.brianm998.keylapse.core.SettingValue
import io.github.brianm998.keylapse.core.whitebalance.CameraColour
import io.github.brianm998.keylapse.project.EngineLockStatus
import io.github.brianm998.keylapse.project.EngineRef
import io.github.brianm998.keylapse.project.Project
import io.github.brianm998.keylapse.verify.EngineChoice
import io.github.brianm998.keylapse.verify.EngineFacts
import io.github.brianm998.keylapse.verify.EngineKind
import io.github.brianm998.keylapse.verify.EngineOption
import io.github.brianm998.keylapse.verify.EngineSelection
import io.github.brianm998.keylapse.verify.FinalsProgram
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

/** The Adobe engine with Lightroom Classic making its finals: how it is used, its version and its own 16-bit check. */
data class LightroomRoute(val option: EngineOption, val version: String, val bitDepth: BitDepth)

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
    /** Why the last switch to another engine was refused, in words for the user. */
    val switchProblem: String? = null,
    /** Set when Lightroom Classic can make this engine's finals. [option] and [bitDepth] are those without it. */
    val lightroom: LightroomRoute? = null,
) {
    /** The same engine at the same version, with [program] making its finals when that is possible. */
    fun withFinals(program: FinalsProgram?): EngineStatus {
        val route = lightroom?.takeIf { program == FinalsProgram.LIGHTROOM } ?: return this
        return copy(option = route.option, bitDepth = route.bitDepth)
    }
}

/** A switch that waits for the user's answer: [keyframeFrames] frames would get keyframes for [name]. */
data class PendingSwitch(
    val kind: EngineKind,
    val name: String,
    val keyframeFrames: Int,
    /** The engine that is active now; the switch is dropped if that changes. */
    val from: EngineRef,
)

/** What [EngineController.choose] did. */
sealed interface SwitchOutcome {
    /** Nothing to do: the engine is the active one, or no sequence is open (it is kept for the next import). */
    data object Unchanged : SwitchOutcome

    data object Switched : SwitchOutcome

    /** The user is asked first; see [EngineController.pending]. */
    data class Asked(val pending: PendingSwitch) : SwitchOutcome

    /** Nothing changed; [reason] is shown to the user. */
    data class Refused(val reason: String) : SwitchOutcome
}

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
    /** The camera colour of the open sequence for Re-create; may throw or return null, which means the typical camera. */
    private val cameraColour: suspend () -> CameraColour? = { null },
) {
    private val _status = MutableStateFlow(EngineStatus())
    val status: StateFlow<EngineStatus> = _status

    private val _all = MutableStateFlow<Map<String, EngineStatus>>(emptyMap())

    /**
     * The status of every engine that is set up for the open sequence, by engine id, as of the last refresh: the
     * installed version, bit depth, problem and version change of each one, whether or not it is the active engine.
     */
    val all: StateFlow<Map<String, EngineStatus>> = _all

    /** The status of engine [id] for the open sequence without switching to it; null when it is not known (yet). */
    fun statusOf(id: String): EngineStatus? {
        val active = _status.value
        if (active.installed?.id == id || active.option?.engine?.id == id) return active
        return _all.value[id]
    }

    @Volatile
    private var requested: EngineKind? = null

    @Volatile
    private var checking: Job? = null

    @Volatile
    private var checkError: String? = null

    @Volatile
    private var switchProblem: String? = null

    private val _pending = MutableStateFlow<PendingSwitch?>(null)

    /** A switch to an engine without keyframes, waiting for Re-create or Cancel. Nothing has changed yet. */
    val pending: StateFlow<PendingSwitch?> = _pending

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
        scope.launch {
            app.sequence.collect { now ->
                val waiting = _pending.value
                if (waiting != null && now?.project?.engine != waiting.from) _pending.value = null
            }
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
        val want = if (project != null) EngineKind.parse(project.engine.id) else requested
        val next = evaluate(project, want).copy(switchProblem = switchProblem)
        // The other engines that are set up are looked at too, each through its own record, without switching.
        val others = LinkedHashMap<String, EngineStatus>()
        if (project != null) {
            for (ref in project.setUpEngines) {
                val kind = EngineKind.parse(ref.id) ?: continue
                if (ref.id == project.engine.id) continue
                others[ref.id] = evaluate(project.withEngine(project.engineRef(ref.id)), kind)
            }
        }
        synchronized(generation) {
            if (generation.get() == mine) {
                _status.value = next
                _all.value = others
            }
        }
        next
    }

    /** The status for [want] as it would be, without publishing it. */
    private suspend fun evaluate(project: Project?, want: EngineKind?): EngineStatus {
        val store = VerificationStore(wiring.verificationFolder)
        val facts = wiring.facts(store)
        val decision = EngineChoice.decide(facts)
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
        if (chosen == null) return EngineStatus(rows, problem = (selection as EngineSelection.Refused).reason)
        val engine = wiring.engineFor(chosen, probeFolder)
        return when (val d = engine.detect()) {
            Detection.NotInstalled -> EngineStatus(rows, chosen, problem = "The ${engine.id} engine is not installed.")
            is Detection.Broken -> EngineStatus(rows, chosen, problem = "The ${engine.id} engine does not work: ${d.reason}.")
            is Detection.Installed -> {
                val ref = EngineRef(engine.id, d.version)
                EngineStatus(rows, chosen, ref, bitDepth(chosen, ref, store), null, versionChange(project, ref), checkError, lightroom = lightroomRoute(facts, chosen, store))
            }
        }
    }

    private suspend fun lightroomRoute(facts: EngineFacts, option: EngineOption, store: VerificationStore): LightroomRoute? {
        val route = EngineChoice.lightroomFinals(facts, option) ?: return null
        val maker = wiring.engineFor(route, probeFolder).separateFinalsMaker() ?: return null
        val version = (maker.detection as? Detection.Installed)?.version ?: return null
        val record = store.lookup(maker.id, version)
        val depth = if (record == null) BitDepth.NotChecked else if (record.passed) BitDepth.Verified16 else BitDepth.CheckFailed(record.bitDepthMessage)
        return LightroomRoute(route, version, depth)
    }

    /** The controls the engine in use publishes for the installed version; empty when no engine can be used. */
    fun controls(): List<ControlSpec> {
        val current = _status.value
        val option = current.option ?: return emptyList()
        val ref = current.installed ?: return emptyList()
        return wiring.engineFor(option, probeFolder).controls(ref.version)
    }

    /** What Boost forces, by engine key, for the engine in use; null when it has no Boost. */
    fun boostValues(): Map<String, SettingValue>? {
        val current = _status.value
        val option = current.option ?: return null
        val ref = current.installed ?: return null
        return wiring.engineFor(option, probeFolder).boostValues(ref.version)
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
        // An engine whose version is not known yet takes the installed one: that is no change.
        if (project == null || project.engine.version.isBlank()) null else project.checkEngine(ref) as? EngineLockStatus.VersionChanged

    /**
     * Uses [kind] from now on: for the next import, and for the open project. Every way of switching comes here.
     * An engine that is already set up for the project (or when the active one has no keyframes) is switched to at
     * once. Otherwise [pending] asks first and nothing changes until [confirmSwitch]. A target that is not installed
     * or does not work refuses the switch with the reason and changes nothing.
     */
    suspend fun choose(kind: EngineKind): SwitchOutcome {
        clearSwitchProblem()
        _pending.value = null
        val project = app.sequence.value?.project
        if (project == null) {
            requested = kind
            checkError = null
            refresh(followProject = false)
            return SwitchOutcome.Unchanged
        }
        if (project.engine.id == kind.id) {
            refresh()
            return SwitchOutcome.Unchanged
        }
        val target = withContext(ioContext) { evaluate(null, kind) }
        val ref = target.installed
        if (ref == null) return refuse(target.problem ?: "The ${kind.id} engine cannot be used.")
        val frames = keyframeFrames(project.keyframes)
        if (frames.isEmpty() || project.recordOf(kind.id).isSetUp) {
            requested = kind
            checkError = null
            app.switchEngine(ref)
            refresh()
            return SwitchOutcome.Switched
        }
        val waiting = PendingSwitch(kind, displayName(kind).substringBefore(" ("), frames.size, project.engine)
        _pending.value = waiting
        return SwitchOutcome.Asked(waiting)
    }

    private fun clearSwitchProblem() {
        switchProblem = null
        if (_status.value.switchProblem != null) _status.value = _status.value.copy(switchProblem = null)
    }

    private suspend fun refuse(reason: String): SwitchOutcome {
        switchProblem = reason
        refresh()
        return SwitchOutcome.Refused(reason)
    }

    /** Re-create: switches to the pending engine and makes its keyframes from the active engine's, one undo step. */
    suspend fun confirmSwitch(): SwitchOutcome {
        val waiting = _pending.value ?: return SwitchOutcome.Unchanged
        _pending.value = null
        clearSwitchProblem()
        val opened = app.sequence.value
        val project = opened?.project
        if (project == null || project.engine != waiting.from) return SwitchOutcome.Unchanged
        val target = withContext(ioContext) { evaluate(null, waiting.kind) }
        val ref = target.installed ?: return refuse(target.problem ?: "The ${waiting.kind.id} engine cannot be used.")
        val option = checkNotNull(target.option)
        val oldOption = _status.value.option
        val oldRef = _status.value.installed
        val lookup = withContext(ioContext) {
            val newEngine = wiring.engineFor(option, probeFolder)
            val newControls = newEngine.controls(ref.version)
            val oldEngine = if (oldOption != null && oldRef != null) wiring.engineFor(oldOption, probeFolder) else null
            val oldControls = oldEngine?.controls(oldRef!!.version).orEmpty()
            val scales = oldEngine?.whiteBalanceScale()?.let { a -> newEngine.whiteBalanceScale()?.let { b -> a to b } }
            // A failed lookup never blocks the switch: the typical camera is used.
            val camera = if (scales == null) null else (try { cameraColour() } catch (e: CancellationException) { throw e } catch (e: Exception) {
                System.err.println("camera colour lookup failed: converting with a typical camera")
                null
            } ?: CameraColour.TYPICAL)
            Triple(newControls, oldControls, scales?.let { (a, b) -> WhiteBalanceConversion(a, b, camera!!) })
        }
        val (newControls, oldControls, conversion) = lookup
        if (oldControls.isEmpty()) return refuse("The ${project.engine.id} engine is not ready, so its keyframes cannot be read.")
        // Something else may have changed the project while the lookup ran: edit nothing then.
        val now = app.sequence.value
        if (opened == null || now == null || now.file != opened.file || now.project.engine != waiting.from) return SwitchOutcome.Unchanged
        return when (val result = app.execute(EditCommand.RecreateKeyframes(ref, oldControls, newControls, conversion))) {
            is EditResult.Rejected -> refuse(result.reason)
            else -> {
                requested = waiting.kind
                checkError = null
                refresh()
                SwitchOutcome.Switched
            }
        }
    }

    fun cancelSwitch() {
        _pending.value = null
    }

    fun chooseInBackground(kind: EngineKind): Job = scope.launch { choose(kind) }

    fun confirmSwitchInBackground(): Job = scope.launch { confirmSwitch() }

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
