package io.github.brianm998.keylapse.app.state

import io.github.brianm998.keylapse.app.thumbs.previewJobs
import io.github.brianm998.keylapse.core.ControlKey
import io.github.brianm998.keylapse.core.DeflickerLayer
import io.github.brianm998.keylapse.core.KeyframeLayer
import io.github.brianm998.keylapse.core.SettingValue
import io.github.brianm998.keylapse.core.suggest.KeyframePlanner
import io.github.brianm998.keylapse.core.suggest.FrameSignature
import io.github.brianm998.keylapse.core.suggest.PlannedKeyframe
import io.github.brianm998.keylapse.core.suggest.PlannerStep
import io.github.brianm998.keylapse.core.suggest.SuggestOptions
import io.github.brianm998.keylapse.core.suggest.cameraExposures
import io.github.brianm998.keylapse.engine.ControlSpec
import io.github.brianm998.keylapse.engine.Detection
import io.github.brianm998.keylapse.engine.FrameJob
import io.github.brianm998.keylapse.engine.RawEngine
import io.github.brianm998.keylapse.engine.SharedControl
import io.github.brianm998.keylapse.project.Project
import io.github.brianm998.keylapse.render.suggest.SuggestResult
import io.github.brianm998.keylapse.render.suggest.SuggestRun
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.nio.file.Files
import java.nio.file.Path
import kotlin.coroutines.CoroutineContext
import kotlin.math.pow

/** What the user chose in the Suggest Keyframes dialog. */
internal data class SuggestForm(
    /** Empty means no limit. */
    val maximumText: String = "",
    /** 0 (fewer) to [SENSITIVITY_LEVELS] - 1 (more). */
    val sensitivity: Int = SENSITIVITY_DEFAULT,
    /** Ids of the sliders that get keyframes. */
    val controls: Set<String> = emptySet(),
    val mode: EditCommand.SuggestMode = EditCommand.SuggestMode.ADD,
) {
    /** True when [maximumText] is empty or a whole number of 2 or more. */
    val maximumValid: Boolean get() = maximumText.isBlank() || (maximumText.trim().toIntOrNull() ?: 0) >= 2
    val maximum: Int? get() = maximumText.trim().toIntOrNull()?.takeIf { it >= 2 }

    fun options() = SuggestOptions(maximum = maximum, sensitivity = 2.0.pow((sensitivity - SENSITIVITY_DEFAULT) / 2.0))

    companion object {
        const val SENSITIVITY_LEVELS = 5
        const val SENSITIVITY_DEFAULT = 2
    }
}

internal data class SuggestState(
    val open: Boolean = false,
    val measuring: Boolean = false,
    /** Frames measured so far. */
    val measured: Int = 0,
    val frameCount: Int = 0,
    /** The suggested keyframes, as frame numbers from 1; null until the first plan is ready. */
    val plan: List<PlannedKeyframe>? = null,
    /** Set when the plan is by length alone: says why, in plain words. */
    val byLength: String? = null,
    /** Set when some frames were replaced by their neighbours. */
    val substitution: String? = null,
    val message: String? = null,
    /** Frames the last run rendered; 0 when all were already measured. */
    val rendered: Int = 0,
    /** The project already has keyframes, so Add or Replace is asked. */
    val hasKeyframes: Boolean = false,
)

private class Prepared(val jobs: List<FrameJob>, val run: SuggestRun?, val byLength: String?)

/**
 * The Suggest Keyframes dialog: owns its state and runs [SuggestRun] in the background. Measuring is kept
 * across changes of the maximum and sensitivity, so those re-plan without rendering again. A result is only
 * published or applied while the dialog is open for the same sequence it was started for.
 */
class SuggestController(
    private val scope: CoroutineScope,
    private val session: Session,
    private val ioContext: CoroutineContext = Dispatchers.IO,
    private val engineFor: (Project) -> Pair<RawEngine, io.github.brianm998.keylapse.render.preview.PreviewCache> = { session.suggestEngine(it) },
) {
    private val app get() = session.app
    private val lock = Any()
    private val _state = MutableStateFlow(SuggestState())
    private val _form = MutableStateFlow(SuggestForm())
    private val _controls = MutableStateFlow<List<ControlSpec>>(emptyList())
    internal val state: StateFlow<SuggestState> = _state.asStateFlow()
    internal val form: StateFlow<SuggestForm> = _form.asStateFlow()

    /** The sliders the engine offers; the ones ticked are in [form]. */
    internal val controls: StateFlow<List<ControlSpec>> = _controls.asStateFlow()

    private var job: Job? = null
    private var generation = 0
    private var origin: OpenSequence? = null
    private var prepared: Prepared? = null

    init {
        var seen = session.newProjects.value
        scope.launch {
            session.newProjects.collect {
                if (it != seen) {
                    seen = it
                    open()
                }
            }
        }
        scope.launch {
            app.sequence.collect { now ->
                val from = synchronized(lock) { origin } ?: return@collect
                if (now == null || now.file != from.file || now.project.frames != from.project.frames || now.project.engine != from.project.engine) stop()
                else synchronized(lock) { if (_state.value.open) _state.value = _state.value.copy(hasKeyframes = hasKeyframes(now.project)) }
            }
        }
    }

    private fun hasKeyframes(project: Project) = project.keyframes.byControl.values.any { it.frames.isNotEmpty() }

    /** Opens the dialog for the open sequence and starts measuring. False when no sequence is open. */
    fun open(): Boolean {
        val sequence = app.sequence.value ?: return false
        if (sequence.frameCount == 0) return false
        synchronized(lock) {
            if (_state.value.open) return true
            val offered = try {
                session.engines.controls()
            } catch (e: Exception) {
                emptyList()
            }
            _controls.value = offered
            val defaults = offered.filter { it.shared in DEFAULT_SHARED }.map { it.cliName }.toSet()
            _form.value = SuggestForm(controls = defaults)
            origin = sequence
            prepared = null
            _state.value = SuggestState(open = true, measuring = true, frameCount = sequence.frameCount, hasKeyframes = hasKeyframes(sequence.project))
            start()
        }
        return true
    }

    /** Closes the dialog and stops the run, changing nothing in the project. */
    fun skip() = stop()

    /** Stops the run and closes the dialog. A late result is dropped. */
    fun stop() {
        val running = synchronized(lock) {
            generation++
            origin = null
            prepared = null
            _state.value = SuggestState()
            job.also { job = null }
        }
        running?.cancel()
    }

    /** Stops for good, for quitting. Waits briefly for the render jobs to end. */
    fun stopForQuit() {
        val running = synchronized(lock) { job }
        stop()
        if (running != null) kotlinx.coroutines.runBlocking { kotlinx.coroutines.withTimeoutOrNull(QUIT_WAIT_MILLIS) { running.join() } }
    }

    internal fun setMaximum(text: String) = change { copy(maximumText = text) }
    internal fun setSensitivity(level: Int) = change { copy(sensitivity = level.coerceIn(0, SuggestForm.SENSITIVITY_LEVELS - 1)) }
    internal fun setMode(mode: EditCommand.SuggestMode) = change { copy(mode = mode) }

    internal fun toggle(control: String) = change { copy(controls = if (control in controls) controls - control else controls + control) }

    private fun change(block: SuggestForm.() -> SuggestForm) = synchronized(lock) {
        if (!_state.value.open) return@synchronized
        val before = _form.value
        val after = before.block()
        _form.value = after
        if (after.maximumText != before.maximumText || after.sensitivity != before.sensitivity) {
            if (after.maximumValid) start() else _state.value = _state.value.copy(message = null)
        }
    }

    /** Whether Add keyframes can be pressed. */
    internal fun canApply(): Boolean = synchronized(lock) {
        val s = _state.value
        s.open && !s.measuring && s.plan?.isNotEmpty() == true && _form.value.controls.isNotEmpty() && _form.value.maximumValid
    }

    /** Puts the suggested keyframes on the ticked sliders in one undo step and closes the dialog. */
    fun apply(): EditResult {
        val (command, from) = synchronized(lock) {
            val s = _state.value
            val form = _form.value
            val from = origin
            val plan = s.plan
            if (!s.open || from == null || plan == null || s.measuring) return EditResult.Rejected("The suggestion is not ready.")
            if (form.controls.isEmpty()) return EditResult.Rejected("Tick at least one slider.")
            if (!form.maximumValid) return EditResult.Rejected("The maximum must be empty or 2 or more.")
            val keys = _controls.value.filter { it.cliName in form.controls }
                .map { ControlKey(it.cliName, it.interpolation, SettingValue.Numeric(it.default)) }
            val mode = if (hasKeyframes(from.project) || s.hasKeyframes) form.mode else EditCommand.SuggestMode.ADD
            EditCommand.ApplySuggestedKeyframes(keys, plan.map { it.frame }, mode) to from
        }
        val now = app.sequence.value
        if (now == null || now.file != from.file || now.project.frames != from.project.frames || now.project.engine != from.project.engine) {
            stop()
            return EditResult.Rejected("The project changed. Suggest again.")
        }
        val result = app.execute(command)
        if (result !is EditResult.Rejected) {
            stop()
            // Show the new keyframes: the keypoint view. The current frame and the frame window are left as they are.
            app.setPlayback(PlaybackState.STOPPED)
            app.showKeyframes()
        }
        return result
    }

    /** Plans again with what is measured, measuring more only where the plan asks for it. */
    private fun start() {
        val sequence = origin ?: return
        val options = _form.value.options()
        val gen = ++generation
        val before = job
        _state.value = _state.value.copy(measuring = true, message = null)
        job = scope.launch(ioContext) {
            before?.cancelAndJoin()
            try {
                val setup = synchronized(lock) { prepared } ?: prepare(sequence.project).also { p ->
                    synchronized(lock) { if (gen == generation) prepared = p }
                }
                val infos = session.details.value?.infos.orEmpty()
                val result = if (setup.run == null) null else {
                    val exposure = if (infos.isEmpty()) null else cameraExposures(sequence.project.frames.map { infos[it.name] })
                    setup.run.run(setup.jobs, options, exposure) { p ->
                        synchronized(lock) {
                            if (gen == generation) _state.value = _state.value.copy(measured = p.measured)
                        }
                    }
                }
                val plan: List<PlannedKeyframe>
                var byLength = setup.byLength
                var substitution: String? = null
                var rendered = 0
                if (result == null) {
                    plan = planByLength(sequence.frameCount, options)
                } else {
                    plan = result.keyframes
                    rendered = result.rendered
                    if (!result.measured) byLength = "None of the photos could be read, so the keyframes are suggested by length alone."
                    substitution = substitutionText(result)
                }
                synchronized(lock) {
                    if (gen != generation || !isActive) return@launch
                    _state.value = _state.value.copy(
                        measuring = false, plan = plan, byLength = byLength, substitution = substitution,
                        measured = if (result == null) 0 else _state.value.measured, rendered = rendered,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                synchronized(lock) {
                    if (gen == generation) _state.value = _state.value.copy(measuring = false, message = e.message ?: "The suggestion failed.")
                }
            }
        }
    }

    private fun substitutionText(result: SuggestResult): String? {
        val n = result.substitutions.size + result.unmeasurable.size
        if (n == 0) return null
        val replaced = result.substitutions.size
        return buildString {
            if (replaced > 0) append(if (replaced == 1) "1 photo could not be read, so its neighbour was measured instead." else "$replaced photos could not be read, so their neighbours were measured instead.")
            if (result.unmeasurable.isNotEmpty()) {
                if (isNotEmpty()) append(' ')
                append("${result.unmeasurable.size} could not be measured at all and count by length only.")
            }
        }
    }

    private suspend fun prepare(project: Project): Prepared {
        val reason = unavailable(project)
        if (reason != null) return Prepared(emptyList(), null, "$reason The keyframes are suggested by length alone, so they will not follow changes in brightness or colour.")
        return try {
            val (engine, cache) = engineFor(project)
            val version = project.engine.version
            if ((engine.detect() as? Detection.Installed)?.version != version) {
                return Prepared(emptyList(), null, "The installed engine is not the version this project uses ($version). The keyframes are suggested by length alone, so they will not follow changes in brightness or colour.")
            }
            val base = project.withDeflicker(DeflickerLayer(), project.analysis).withKeyframes(KeyframeLayer())
            Prepared(base.previewJobs(engine.controls(version)), SuggestRun(engine, version, cache), null)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Prepared(emptyList(), null, "The engine could not be started (${e.message ?: e.javaClass.simpleName}). The keyframes are suggested by length alone, so they will not follow changes in brightness or colour.")
        }
    }

    private fun unavailable(project: Project): String? {
        val status = session.engines.status.value
        if (status.installed == null || status.option == null) return "No engine is available."
        if (status.installed != project.engine) return "The installed engine is not the one this project uses."
        if (!Files.isDirectory(Path.of(project.sourceFolder))) return "The source folder is not there."
        return null
    }

    companion object {
        private val DEFAULT_SHARED = setOf(SharedControl.EXPOSURE, SharedControl.TEMPERATURE, SharedControl.TINT)
        private const val QUIT_WAIT_MILLIS = 3000L

        /** The plan when nothing is measured: only the length rule applies. Frame numbers start at 1. */
        internal fun planByLength(count: Int, options: SuggestOptions): List<PlannedKeyframe> {
            val signatures = HashMap<Int, FrameSignature?>()
            while (true) {
                when (val step = KeyframePlanner.step(count, options, signatures)) {
                    is PlannerStep.Plan -> return step.keyframes.map { PlannedKeyframe(it.frame + 1, it.reason) }
                    is PlannerStep.NeedMeasurements -> step.frames.forEach { signatures[it] = null }
                }
            }
        }
    }
}

internal fun Session.suggestEngine(project: Project) = workEngine(project, "suggest-engine", "suggest")
