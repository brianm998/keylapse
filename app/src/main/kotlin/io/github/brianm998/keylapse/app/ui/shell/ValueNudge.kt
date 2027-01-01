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

/**
 * Up and Down on a hovered slider value as a short drag: the viewer's drag ([begin], [drag], [end]) shows each step
 * from the prepared ladder instead of waiting for an engine render. It opens on the first press that changes the value
 * and ends [releaseDelayMs] after the key is released, [idleDelayMs] after the last press whatever the key state (a
 * key-up can be lost), or at once by [end] (pointer left, other control, frame or engine changed, slider drag began).
 * Undo is not touched: it keeps merging edits of one control and frame less than a second apart.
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
) {
    private class Open(val control: String, val frame: Int, val engine: EngineRef)

    private var open: Open? = null
    private var releaseTimer: Job? = null
    private var idleTimer: Job? = null

    /** True while a nudge is open. */
    val active: Boolean get() = open != null

    /** A press or key repeat: [steps] of the control's step. Starts nothing at a limit. */
    fun press(spec: ControlSpec, steps: Int) {
        val latest = app.sequence.value ?: return
        val frame = app.currentFrame.value
        val now = ControlsModel(latest.project, controls(), frame)
        val to = ControlsModel.stepped(spec, now.state(spec).value, steps) ?: return
        val current = open
        if (current == null || current.control != spec.cliName || current.frame != frame || current.engine != latest.project.engine) {
            end()
            // The viewer must see the settings from before the edit.
            begin(spec)
            open = Open(spec.cliName, frame, latest.project.engine)
        }
        app.execute(now.setValue(spec, to))
        app.sequence.value?.let { drag(it.project) }
        releaseTimer?.cancel(); releaseTimer = null
        idleTimer?.cancel()
        val mine = open
        idleTimer = scope.launch { delay(idleDelayMs); if (open === mine) end() }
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
        if (open == null) return
        open = null
        app.sequence.value?.let { drag(it.project) }
        finish()
    }
}
