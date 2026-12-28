package io.github.brianm998.keylapse.app.ui.right

import androidx.compose.foundation.layout.*
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.brianm998.keylapse.app.state.*
import io.github.brianm998.keylapse.app.theme.KeylapseColors
import io.github.brianm998.keylapse.app.ui.frame.Action
import io.github.brianm998.keylapse.core.deflicker.DeflickerState
import kotlin.math.roundToInt

@Composable
private fun Note(text: String) = Text(text, color = KeylapseColors.Text, fontSize = 12.sp)

@Composable
internal fun DeflickerPanel(app: AppState, start: () -> Unit) {
    val project = app.sequence.collectAsState().value?.project ?: return Note("Open a sequence")
    val controller = app.deflicker
    val controls by controller.controls.collectAsState()
    val options = controls.options
    val result = project.analysis
    val pass = controls.progress
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Note("Smoothing · ${options.window} frames")
        Slider(options.window.toFloat(), { controller.window(it.roundToInt()) },
            enabled = pass == null, valueRange = 1f..maxOf(101, result?.window ?: 1).toFloat())
        val reference = when {
            options.reference != null -> "Custom"
            options.area != null -> "Saved pixels"
            else -> "Whole frame"
        }
        Note("Reference area · $reference")
        if (pass != null) {
            Note(if (pass.number == 0) "Measuring before correction…" else "Pass ${pass.number} of 5")
            pass.rms?.let { Note("Remaining error · ${format(it)} EV RMS") }
            Action("Cancel") { controller.cancel() }
        } else {
            Action(if (controls.editing) "Done" else "Edit area", controls.editing) {
                if (!controls.editing) {
                    app.setPlayback(PlaybackState.STOPPED)
                    app.setViewMode(ViewMode.FRAME)
                }
                controller.edit(!controls.editing)
            }
            if (controls.editing) Note("Drag on the photo to draw. Drag inside to move or drag an edge to resize.")
            if (options.reference != null || options.area != null) Action("Whole frame") { controller.area(null) }
            controls.message?.let { Note(it) }
            if (result != null) {
                Note(when {
                    result.state == DeflickerState.STALE -> "Out of date. Run again to include your edits."
                    result.window != options.window || result.reference != options.reference || result.area != options.area ->
                        "Settings changed. Run again to apply them."
                    result.state == DeflickerState.CONVERGED -> "Converged. The error is within tolerance."
                    result.after.isEmpty() && result.skipped.isNotEmpty() -> "Did not converge. No usable frames."
                    else -> "Did not converge. Kept the best correction."
                })
                result.rms?.let { Note("Pass ${result.passes} · ${format(it)} EV RMS remaining") }
                if (result.skipped.isNotEmpty()) Note("Frames skipped · ${result.skipped.size} (× on graph)")
            }
            Action(if (result == null) "Start" else "Run again", click = start)
            if (result != null || project.deflicker.offsets.isNotEmpty()) {
                Action("Clear") { app.execute(EditCommand.ClearDeflicker) }
            }
        }
    }
}
