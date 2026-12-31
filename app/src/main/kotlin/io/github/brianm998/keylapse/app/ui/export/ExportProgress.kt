package io.github.brianm998.keylapse.app.ui.export

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.brianm998.keylapse.app.state.EngineResult
import io.github.brianm998.keylapse.app.state.ExportController
import io.github.brianm998.keylapse.app.state.ExportRun
import io.github.brianm998.keylapse.app.theme.KeylapseColors
import io.github.brianm998.keylapse.app.ui.left.ActionButton
import io.github.brianm998.keylapse.app.ui.shell.Label
import io.github.brianm998.keylapse.app.ui.start.Note
import io.github.brianm998.keylapse.render.MissingFrame

/** What the export is doing, with the buttons that fit. Shown in the dialog in place of the choices. */
@Composable
internal fun ExportProgressView(controller: ExportController, copyDiagnostics: (String) -> Unit) {
    val run by controller.run.collectAsState()
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        when (val r = run) {
            ExportRun.Idle -> {}
            is ExportRun.Checking -> {
                Label("Getting ready", dim = false)
                Note(r.what)
                LinearProgressIndicator(Modifier.fillMaxWidth())
                ActionButton("Cancel", controller::cancel)
            }
            is ExportRun.Running -> {
                Label("Exporting: ${ExportController.progressLine(r)}", dim = false)
                LinearProgressIndicator(progress = { r.fraction }, modifier = Modifier.fillMaxWidth())
                if (r.continued) Note("Continuing an earlier export from its last finished chunk.")
                r.note?.let { Note(it) }
                if (r.failed.isNotEmpty()) {
                    Note("${r.failed.size} frames failed so far. The result will be announced as incomplete.", bright = true)
                    FrameList(r.failed)
                }
                Note("You can close this window and keep looking around the sequence. Edits you make now do not change this export.")
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ActionButton("Cancel export", controller::cancel)
                    ActionButton("Hide", controller::close)
                    ActionButton("Copy diagnostics") { copyDiagnostics(controller.diagnostics()) }
                }
            }
            is ExportRun.Finished -> {
                Label(
                    when {
                        r.file != null && r.photos != null -> "The video and the photos are ready"
                        r.photos != null -> "The photos are ready"
                        else -> "The video is ready"
                    },
                    dim = false,
                )
                r.file?.let { Note("${r.frames} frames: $it") }
                r.photos?.let { Note("${r.frames} photos: $it") }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ActionButton("Done") { controller.dismissResult(); controller.close() }
                }
            }
            is ExportRun.Incomplete -> {
                Label("INCOMPLETE: ${r.missing.size} of ${r.total} frames are missing", dim = false)
                Note(
                    "This is not a finished result, and nothing was saved to the place you chose. " +
                        (r.file?.let { "The video without these frames is kept at $it until the next export. " } ?: "") +
                        (r.photos?.let { "The photo set is incomplete: the file names keep the frame numbers, so there are gaps. It keeps the temporary name $it and was not renamed. " } ?: "") +
                        (if (r.file == null && r.photos == null) "No frame could be made, so there is nothing to keep." else ""),
                    bright = true,
                )
                FrameList(r.missing)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ActionButton("Back to the choices", controller::dismissResult)
                    ActionButton("Copy diagnostics") { copyDiagnostics(controller.diagnostics()) }
                }
            }
            is ExportRun.Failed -> {
                Label("The export did not finish", dim = false)
                Note(r.reason, bright = true)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (r.canContinue) ActionButton("Continue from the last finished chunk") { controller.resume() }
                    if (r.canRestart) ActionButton("Start again from the beginning") { controller.restart() }
                    ActionButton("Back to the choices", controller::dismissResult)
                    ActionButton("Copy diagnostics") { copyDiagnostics(controller.diagnostics()) }
                }
            }
            is ExportRun.Cancelled -> {
                Label("The export was cancelled", dim = false)
                Note(
                    if (r.canContinue) "The finished chunks are kept. You can continue from them now or the next time you open this sequence."
                    else "Nothing was kept, and nothing was saved to the place you chose.",
                )
                r.results.forEach { Note(it.text, bright = it.state != EngineResult.State.FINISHED) }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (r.canContinue) ActionButton("Continue") { controller.resume() }
                    ActionButton("Back to the choices", controller::dismissResult)
                }
            }
            is ExportRun.Results -> {
                Label(
                    when {
                        r.allFinished -> "All ${r.expected} exports are ready"
                        r.results.any { it.state == EngineResult.State.FINISHED } -> "Not every export is ready: ${r.results.count { it.state == EngineResult.State.FINISHED }} of ${r.expected} finished"
                        else -> "No export is ready"
                    },
                    dim = false,
                )
                if (r.results.size < r.expected) Note("This shows the ${r.results.size} engines made in this go; the others of the export are not listed here.")
                r.results.forEach { res ->
                    Note(res.text, bright = res.state != EngineResult.State.FINISHED)
                    if (res.state == EngineResult.State.INCOMPLETE) FrameList(res.missing)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (r.canContinue) ActionButton("Continue from the last finished chunk") { controller.resume() }
                    if (r.results.any { it.canRestart }) ActionButton("Start again from the beginning") { controller.restart() }
                    ActionButton("Back to the choices", controller::dismissResult)
                    ActionButton("Copy diagnostics") { copyDiagnostics(controller.diagnostics()) }
                }
            }
        }
    }
}

@Composable
private fun FrameList(frames: List<MissingFrame>) {
    Column(Modifier.fillMaxWidth().heightIn(max = 160.dp).background(KeylapseColors.Canvas).padding(6.dp)) {
        frames.take(LISTED).forEach { Note("Frame ${it.index} ${it.source.fileName}: ${it.reason}") }
        if (frames.size > LISTED) Note("and ${frames.size - LISTED} more (see the diagnostics)")
    }
}

private const val LISTED = 8

/** A slim bar under the top bar while an export runs, so the sequence stays usable. */
@Composable
internal fun ExportStrip(controller: ExportController) {
    val run by controller.run.collectAsState()
    val text = when (val r = run) {
        is ExportRun.Checking -> "Export: getting ready"
        is ExportRun.Running -> "Export: ${ExportController.progressLine(r)}" + if (r.failed.isEmpty()) "" else ", ${r.failed.size} failed"
        else -> return
    }
    Row(Modifier.fillMaxWidth().background(KeylapseColors.Selected).padding(horizontal = 14.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Box(Modifier.weight(1f)) { Label(text, dim = false) }
        (run as? ExportRun.Running)?.let {
            LinearProgressIndicator(progress = { it.fraction }, modifier = Modifier.width(160.dp))
        }
        ActionButton("Details", controller::open)
        ActionButton("Cancel", controller::cancel)
    }
}
