package io.github.brianm998.keylapse.app.ui.right

import androidx.compose.foundation.layout.*
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.brianm998.keylapse.app.state.*
import io.github.brianm998.keylapse.app.theme.KeylapseColors
import io.github.brianm998.keylapse.app.ui.export.durationText
import io.github.brianm998.keylapse.app.ui.frame.Action
import io.github.brianm998.keylapse.core.deflicker.DeflickerState
import io.github.brianm998.keylapse.core.deflicker.FrameJump
import io.github.brianm998.keylapse.core.deflicker.lines
import io.github.brianm998.keylapse.core.deflicker.Smoothing
import io.github.brianm998.keylapse.render.deflicker.DeflickerStage
import kotlin.math.roundToInt

@Composable
private fun Note(text: String) = Text(text, color = KeylapseColors.Text, fontSize = 12.sp)

/** "Pass 2 of at most 5 · 240 of 832 · about 4 min left in this pass". The total time is not known: the passes are not. */
internal fun deflickerStatusLine(p: DeflickerProgress): String {
    val label = when (p.stage) {
        DeflickerStage.MEASURE -> "Measuring before correction"
        DeflickerStage.RESPONSE -> "Testing the photos’ response"
        DeflickerStage.PASS -> "Pass ${p.pass} of at most $DEFLICKER_MAX_PASSES"
    }
    if (p.total == 0) return "$label…"
    val where = if (p.stage == DeflickerStage.PASS) "this pass" else "this stage"
    val left = p.secondsLeft?.let { " · about ${durationText(it)} left in $where" } ?: ""
    return "$label · ${p.done} of ${p.total}$left"
}

@Composable
internal fun DeflickerPanel(app: AppState, updateAndPreview: () -> Unit = {}, start: () -> Unit) {
    val project = app.sequence.collectAsState().value?.project ?: return Note("Open a sequence")
    val controller = app.deflicker
    val controls by controller.controls.collectAsState()
    val options = controls.options
    val result = project.analysis
    val pass = controls.progress
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        val fixed = options.smoothing as? Smoothing.Fixed
        Note(if (fixed == null) "Smoothing · Auto" else "Smoothing · ${fixed.frames} frames")
        // Moving the slider chooses a fixed window; Auto brings the adaptive smoothing back.
        KeylapseSlider((fixed?.frames ?: AUTO_SLIDER_START).toFloat(), { controller.window(it.roundToInt()) },
            enabled = pass == null, valueRange = 1f..maxOf(101, (result?.smoothing as? Smoothing.Fixed)?.frames ?: 1).toFloat())
        if (fixed != null && pass == null) Action("Auto") { controller.auto() }
        val reference = when {
            options.reference != null -> "Custom"
            options.area != null -> "Saved pixels"
            else -> "Whole frame"
        }
        Note("Reference area · $reference")
        if (pass != null) {
            Note(deflickerStatusLine(pass))
            if (pass.total > 0) LinearProgressIndicator(progress = { pass.done.toFloat() / pass.total }, modifier = Modifier.fillMaxWidth())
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
                    result.smoothing != options.smoothing || result.reference != options.reference || result.area != options.area ->
                        "Settings changed. Run again to apply them."
                    result.state == DeflickerState.CONVERGED -> "Converged. The error is within tolerance."
                    result.after.isEmpty() && result.skipped.isNotEmpty() -> "Did not converge. No usable frames."
                    else -> "Did not converge. Kept the best correction."
                })
                result.rms?.let { Note("Pass ${result.passes} · ${format(it)} EV RMS remaining") }
                if (result.skipped.isNotEmpty()) Note("Frames skipped · ${result.skipped.size} (× on graph)")
                result.flicker?.let { f ->
                    f.lines().forEach { Note(it) }
                    StillJumping(f.stillJumping) { app.chooseFrame(it) }
                }
            }
            Action(if (result == null) "Start" else "Run again", click = start)
            // Offered after a run, never started by itself: it plays the corrected pictures from frame 1.
            if (result != null && result.state != DeflickerState.STALE) Action("Preview Sequence") { app.sequencePreview.request() }
            else if (result != null) Action("Update and preview") { updateAndPreview() }
            if (result != null || project.deflicker.offsets.isNotEmpty()) {
                Action("Clear") { app.execute(EditCommand.ClearDeflicker) }
            }
        }
    }
}

/** The frames that still jump, worst first (at most [SHOWN]); clicking one goes to it. */
@Composable
internal fun StillJumping(jumps: List<FrameJump>, go: (Int) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        for (j in jumps.take(SHOWN)) Action("Frame ${j.frame} · ${"%.3f".format(java.util.Locale.ROOT, j.jumpEv)} EV") { go(j.frame) }
        if (jumps.size > SHOWN) Note("and ${jumps.size - SHOWN} more")
    }
}

private const val SHOWN = 10

/** Where the slider rests while smoothing is Auto; touching it then chooses a fixed window from here. */
private const val AUTO_SLIDER_START = 15
