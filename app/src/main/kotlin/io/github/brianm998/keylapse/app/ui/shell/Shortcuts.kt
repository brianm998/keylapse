package io.github.brianm998.keylapse.app.ui.shell

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyShortcut
import io.github.brianm998.keylapse.app.state.AppState
import io.github.brianm998.keylapse.app.state.FrameFilter
import io.github.brianm998.keylapse.app.state.ViewMode

/** [title] is the label to show now (it may depend on state; [label] is the idle one) and [enabled] says whether the item can be used now. */
class Shortcut(
    val menu: String,
    val label: String,
    val keys: KeyShortcut?,
    val title: () -> String = { label },
    val enabled: () -> Boolean = { true },
    val invoke: () -> Unit,
)

/** Command on macOS (`meta`), Ctrl elsewhere. */
fun chord(meta: Boolean, key: Key, shift: Boolean = false) =
    KeyShortcut(key, ctrl = !meta, meta = meta, shift = shift)

/** File > Open Folder…; the File menu is built by hand in Main.kt. */
fun openFolderShortcut(meta: Boolean) = chord(meta, Key.O)

/** [nextEngine] goes to the next engine that is set up; the caller switches through the engine controller, as the left panel does. */
fun shortcuts(meta: Boolean, app: AppState, nextEngine: () -> Unit = {}, updateAndPreview: () -> Unit = {}, toggle: (Area) -> Unit): List<Shortcut> {
    fun chord(key: Key, shift: Boolean = false, alt: Boolean = false) =
        KeyShortcut(key, ctrl = !meta, meta = meta, shift = shift, alt = alt)
    return listOf(
        Shortcut("Edit", "Undo", chord(Key.Z)) { app.undo() },
        Shortcut("Edit", "Redo", chord(Key.Z, shift = true)) { app.redo() },
        Shortcut("Edit", "Previous keyframe", chord(Key.DirectionLeft, alt = true)) { app.jumpToPreviousKeyframe() },
        Shortcut("Edit", "Next keyframe", chord(Key.DirectionRight, alt = true)) { app.jumpToNextKeyframe() },
        Shortcut("Edit", "Copy settings to next keyframe", chord(Key.C, alt = true)) { app.copySettingsToNextKeyframe() },
        Shortcut("View", "Frame", chord(Key.One)) { app.setViewMode(ViewMode.FRAME) },
        Shortcut("View", "Grid", chord(Key.Two)) { app.setViewMode(ViewMode.GRID) },
        Shortcut("View", "Compare", chord(Key.Three)) { app.setViewMode(ViewMode.COMPARE) },
        Shortcut("View", "Show only keyframes", chord(Key.K)) {
            app.setFrameFilter(if (app.frameFilter.value == FrameFilter.ALL) FrameFilter.KEYFRAMES else FrameFilter.ALL)
        },
        Shortcut("View", "Preview Sequence", chord(Key.P, shift = true)) { app.sequencePreview.request() },
        // Deflicker, then the previews, then playback; no shortcut key.
        Shortcut("View", "Update and Preview", null, enabled = { app.sequence.value != null }) { updateAndPreview() },
        // The same as the icon button on the frame; does nothing with no sequence open.
        Shortcut("View", "Open Frame in New Window", chord(Key.F, shift = true),
            title = { if (app.frameDetached.value) "Close Frame Window" else "Open Frame in New Window" },
            enabled = { app.sequence.value != null },
        ) { if (app.frameDetached.value) app.closeFrameWindow() else app.openFrameWindow() },
        Shortcut("View", "Next engine", chord(Key.E)) { nextEngine() },
        Shortcut("View", "Boost", chord(Key.B)) { app.toggleBoost() },
        // The same switch as the Deflicker button on the playback bar; no shortcut key.
        Shortcut("View", "Show Deflicker", null, enabled = { app.hasDeflickerOffsets() }) { app.toggleDeflicker() },
        Shortcut("View", "Toggle left panel", chord(Key.L)) { toggle(Area.LEFT) },
        Shortcut("View", "Toggle right panel", chord(Key.R)) { toggle(Area.RIGHT) },
        Shortcut("View", "Toggle curves", chord(Key.J)) { toggle(Area.CURVES) },
        Shortcut("View", "Toggle thumbnails", chord(Key.T)) { toggle(Area.STRIP) },
    )
}
