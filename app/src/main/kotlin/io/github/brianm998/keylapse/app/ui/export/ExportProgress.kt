package io.github.brianm998.keylapse.app.ui.export

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextDecoration
import java.nio.file.Path
import androidx.compose.foundation.layout.*
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.material3.Text
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.sp
import io.github.brianm998.keylapse.app.state.StageCount
import io.github.brianm998.keylapse.app.state.title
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
    val notes by controller.programNotes.collectAsState()
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        notes.forEach { Note(it, bright = true) }
        when (val r = run) {
            ExportRun.Idle -> {}
            is ExportRun.Checking -> {
                Label("Getting ready", dim = false)
                Note(r.what)
                LinearProgressIndicator(Modifier.fillMaxWidth())
                ActionButton("Cancel", controller::cancel)
            }
            is ExportRun.Running -> {
                Label("Exporting: ${ExportController.headline(r)}", dim = false)
                if (r.stages.isEmpty()) {
                    Note("${r.done} of ${r.total} frames")
                    LinearProgressIndicator(progress = { r.fraction }, modifier = Modifier.fillMaxWidth())
                } else {
                    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        r.stages.forEach { StageRow(it, r.stateOf(it), if (it.stage == r.stage?.stage) r.secondsLeft else null) }
                    }
                }
                r.deflicker?.let { Note(it) }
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
                r.file?.let { VideoLinks(controller, "${r.frames} frames: ", it) }
                r.photos?.let { PhotosLinks(controller, "${r.frames} photos: ", it) }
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
                    if (res.hasLinks) {
                        Note("${ExportController.engineName(res.engine)}: finished")
                        res.file?.let { VideoLinks(controller, "video ", it) }
                        res.photos?.let { PhotosLinks(controller, "photos ", it) }
                    } else {
                        Note(res.text, bright = true)
                    }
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

/** The finished video: its path plays it, and a button beside it shows it in the file manager. */
@Composable
private fun VideoLinks(controller: ExportController, prefix: String, file: Path) {
    val notes by controller.openNotes.collectAsState()
    Column(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Note(prefix)
            Box(Modifier.weight(1f, fill = false)) { PathLink(file, "Play video ${file.fileName}") { controller.openFile(file) } }
            ActionButton(controller.revealLabel) { controller.revealFile(file) }
        }
        notes[file]?.let { Note(it, bright = true) }
    }
}

/** The finished photo folder: its path opens the folder. */
@Composable
private fun PhotosLinks(controller: ExportController, prefix: String, folder: Path) {
    val notes by controller.openNotes.collectAsState()
    Column(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Note(prefix)
            Box(Modifier.weight(1f, fill = false)) { PathLink(folder, "Open photo folder ${folder.fileName}") { controller.openFile(folder) } }
        }
        notes[folder]?.let { Note(it, bright = true) }
    }
}

/** A path as a link: pointer cursor, underline, keyboard focus (Enter clicks it) and a spoken name. */
@Composable
private fun PathLink(path: Path, description: String, onClick: () -> Unit) {
    Text(
        path.toString(), color = KeylapseColors.Text, fontSize = 12.sp, textDecoration = TextDecoration.Underline,
        modifier = Modifier.pointerHoverIcon(PointerIcon.Hand)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { contentDescription = description },
    )
}

/** One stage of the export: a symbol as well as colour, its count, the time left for the current one, and a bar while it works. */
@Composable
private fun StageRow(count: StageCount, state: ExportRun.StageState, secondsLeft: Long?) {
    val symbol = when (state) {
        ExportRun.StageState.DONE -> "●"
        ExportRun.StageState.WORKING -> "◐"
        ExportRun.StageState.WAITING -> "○"
    }
    val words = when (state) {
        ExportRun.StageState.DONE -> "done"
        ExportRun.StageState.WORKING -> "working"
        ExportRun.StageState.WAITING -> "not started"
    }
    val counted = count.total?.takeIf { state != ExportRun.StageState.WAITING }?.let { "${count.done} of $it" }
    val checking = "checking".takeIf { count.checking && state == ExportRun.StageState.WORKING }
    val left = secondsLeft?.takeIf { checking == null }?.let { "about ${durationText(it)} left" }
    val detail = listOfNotNull(counted, checking, left).joinToString(" · ")
    val color = if (state == ExportRun.StageState.WAITING) KeylapseColors.TextDim else KeylapseColors.Text
    Column(
        Modifier.fillMaxWidth().semantics(mergeDescendants = true) {
            contentDescription = "${count.stage.title}, $words" + if (detail.isEmpty()) "" else ", $detail"
        },
    ) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(symbol, color = color, fontSize = 13.sp)
            Text(count.stage.title, color = color, fontSize = 13.sp, modifier = Modifier.weight(1f))
            if (detail.isNotEmpty()) Text(detail, color = color, fontSize = 12.sp)
        }
        if (state == ExportRun.StageState.WORKING) {
            val total = count.total
            if (total != null && total > 0) {
                LinearProgressIndicator(progress = { (count.done.toFloat() / total).coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
            } else {
                LinearProgressIndicator(Modifier.fillMaxWidth())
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

/**
 * A slim bar under the top bar while an export runs, so the sequence stays usable. It only watches whether an export
 * is active; the frequently changing run state is collected in [StripBody], so the workspace is not recomposed by it.
 */
@Composable
internal fun ExportStrip(controller: ExportController) {
    val run = controller.run.collectAsState()
    val active by remember { derivedStateOf { run.value.let { it is ExportRun.Checking || it is ExportRun.Running } } }
    if (active) StripBody(controller)
}

@Composable
private fun StripBody(controller: ExportController) {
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
            val fraction = it.stageFraction
            if (fraction != null) LinearProgressIndicator(progress = { fraction }, modifier = Modifier.width(120.dp))
            else LinearProgressIndicator(Modifier.width(120.dp))
        }
        ActionButton("Details", controller::open)
        ActionButton("Cancel", controller::cancel)
    }
}
