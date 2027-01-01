package io.github.brianm998.keylapse.app.ui.shell

import io.github.brianm998.keylapse.app.state.AppState
import io.github.brianm998.keylapse.app.ui.right.ControlsModel
import io.github.brianm998.keylapse.engine.ControlSpec
import io.github.brianm998.keylapse.project.EngineRef
import io.github.brianm998.keylapse.project.Project
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs

/**
 * Up and Down on a hovered slider value as a short drag: the viewer's drag ([begin], [drag], [end]) shows each step
 * from the prepared ladder instead of waiting for an engine render. It opens on the first press that changes the value
 * and ends [releaseDelayMs] after the key is released, [idleDelayMs] after the last press whatever the key state (a
 * key-up can be lost), or at once by [end] (pointer left, other control, frame or engine changed, slider drag began).
 * Typing a number and the Reset button use the same gesture ([type], [reset]). Undo is not touched: it keeps merging edits of one control and frame less than a second apart.
 */
internal class ValueNudge(
    private val app: AppState,
    private val controls: () -> List<ControlSpec>,
    private val scope: CoroutineScope,
    private val begin: (ControlSpec) -> Unit,
    private val drag: (Project) -> Unit,
    private val finish: () -> Unit,
    private val releaseDelayMs: Long = 500,
    private val idleDelayMs: Long = 2000,
    private val typeDelayMs: Long = 300,
    private val typeEndDelayMs: Long = 500,
) {
    private class Open(val control: String, val frame: Int, val engine: EngineRef)

    private var open: Open? = null
    private var releaseTimer: Job? = null
    private var idleTimer: Job? = null
    private var typeTimer: Job? = null

    /** True while a nudge is open. */
    val active: Boolean get() = open != null

    /** A press or key repeat: [steps] of the control's step. Starts nothing at a limit. */
    fun press(spec: ControlSpec, steps: Int) {
        val latest = app.sequence.value ?: return
        val frame = app.currentFrame.value
        val now = ControlsModel(latest.project, controls(), frame)
        val to = ControlsModel.stepped(spec, now.state(spec).value, steps) ?: return
        open(spec, latest.project, frame)
        app.execute(now.setValue(spec, to))
        app.sequence.value?.let { drag(it.project) }
        releaseTimer?.cancel(); releaseTimer = null
        idleTimer?.cancel()
        val mine = open
        idleTimer = scope.launch { delay(idleDelayMs); if (open === mine) end() }
    }

    /**
     * A valid number typed in the value field. It is saved at once; the live picture follows once typing has paused
     * for [typeDelayMs], and the nudge ends [typeEndDelayMs] after the last keystroke (or at once by [end]).
     * Starts nothing when the value does not change.
     */
    fun type(spec: ControlSpec, value: Double) {
        val latest = app.sequence.value ?: return
        val frame = app.currentFrame.value
        val now = ControlsModel(latest.project, controls(), frame)
        if (abs(now.state(spec).value - value) < 1e-9) return
        open(spec, latest.project, frame)
        app.execute(now.setValue(spec, value))
        idleTimer?.cancel(); idleTimer = null
        releaseTimer?.cancel()
        typeTimer?.cancel()
        val mine = open
        typeTimer = scope.launch { delay(typeDelayMs); if (open === mine) app.sequence.value?.let { drag(it.project) } }
        releaseTimer = scope.launch { delay(typeEndDelayMs); if (open === mine) end() }
    }

    /** The Reset button: one step of the nudge that shows the default at once and ends straight away. */
    fun reset(spec: ControlSpec) {
        val latest = app.sequence.value ?: return
        val frame = app.currentFrame.value
        val now = ControlsModel(latest.project, controls(), frame)
        if (abs(now.state(spec).value - spec.default) < 1e-9) return
        open(spec, latest.project, frame)
        app.execute(now.reset(spec))
        end()
    }

    private fun open(spec: ControlSpec, project: Project, frame: Int) {
        val current = open
        if (current == null || current.control != spec.cliName || current.frame != frame || current.engine != project.engine) {
            end()
            // The viewer must see the settings from before the edit.
            begin(spec)
            open = Open(spec.cliName, frame, project.engine)
        }
    }

    /** The key went up: the nudge ends [releaseDelayMs] later unless another press comes. */
    fun release() {
        val mine = open ?: return
        releaseTimer?.cancel()
        releaseTimer = scope.launch { delay(releaseDelayMs); if (open === mine) end() }
    }

    /** Ends the nudge now, handing the viewer the project as it is, so an undo made meanwhile is not missed. */
    fun end() {
        releaseTimer?.cancel(); releaseTimer = null
        idleTimer?.cancel(); idleTimer = null
        typeTimer?.cancel(); typeTimer = null
        if (open == null) return
        open = null
        app.sequence.value?.let { drag(it.project) }
        finish()
    }
}
