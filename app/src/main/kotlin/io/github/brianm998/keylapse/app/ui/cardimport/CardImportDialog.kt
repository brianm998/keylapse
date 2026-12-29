package io.github.brianm998.keylapse.app.ui.cardimport

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import io.github.brianm998.keylapse.app.state.CardContents
import io.github.brianm998.keylapse.app.state.CardGroupPlan
import io.github.brianm998.keylapse.app.state.CardImportForm
import io.github.brianm998.keylapse.app.state.CardImportSummary
import io.github.brianm998.keylapse.app.state.CardImportController
import io.github.brianm998.keylapse.app.state.CardImportOutcome
import io.github.brianm998.keylapse.app.state.CardOpen
import io.github.brianm998.keylapse.app.state.CardRun
import io.github.brianm998.keylapse.app.state.CardSearch
import io.github.brianm998.keylapse.app.state.CardScanState
import io.github.brianm998.keylapse.app.theme.KeylapseColors
import io.github.brianm998.keylapse.app.ui.export.TextBox
import io.github.brianm998.keylapse.app.ui.export.lengthText
import io.github.brianm998.keylapse.app.ui.export.sizeText
import io.github.brianm998.keylapse.app.ui.left.ActionButton
import io.github.brianm998.keylapse.app.ui.shell.Label
import io.github.brianm998.keylapse.app.ui.start.Note
import io.github.brianm998.keylapse.app.ui.start.ToolHelp
import java.nio.file.Path

/**
 * The card import dialog, drawn inside the window like the export dialog (never a window of its own, so it
 * renders offscreen too). It only ever reads the card.
 */
@Composable
fun CardImportOverlay(
    controller: CardImportController,
    /** Asks for a folder with a title; null when the user cancels. The second value is where to start. */
    chooseFolder: (title: String, startFolder: String) -> Path? = { _, _ -> null },
) {
    val open by controller.dialogOpen.collectAsState()
    val run by controller.run.collectAsState()
    if (!open) return
    Box(Modifier.fillMaxSize().background(Color(0xAA000000)).clickable(enabled = false) {}, contentAlignment = Alignment.Center) {
        Column(
            Modifier.width(620.dp).heightIn(max = 760.dp).background(KeylapseColors.Panel).border(1.dp, KeylapseColors.Border)
                .verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (run is CardRun.Idle) CardImportChoices(controller, chooseFolder) else CardImportProgress(controller)
        }
    }
}

@Composable
private fun CardImportChoices(controller: CardImportController, chooseFolder: (String, String) -> Path?) {
    val form by controller.form.collectAsState()
    val scan by controller.scan.collectAsState()
    val summary by controller.summary.collectAsState()

    Label("Import from a card", dim = false)
    Note("Photos are copied and checked. The card is never changed.")

    Label("From")
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(Modifier.weight(1f)) { Note(form.source.ifBlank { "No card chosen" }, bright = form.source.isNotBlank()) }
        ActionButton("Choose…") {
            chooseFolder("Choose the card or its folder", form.source)?.let { controller.setSource(it) }
        }
    }
    CardFinder(controller)
    val inPlace by controller.openWithoutCopying.collectAsState()
    if (inPlace != null) {
        Note("This folder already holds photos. You can open it as it is, without copying.")
        ActionButton("Open without copying", controller::openInPlace)
    }
    when (val s = scan) {
        CardScanState.Idle -> {}
        is CardScanState.Scanning -> {
            Note(if (s.total > 0) "${s.what}: ${s.done} of ${s.total}" else s.what, bright = true)
            if (s.total > 0) LinearProgressIndicator(progress = { s.done.toFloat() / s.total }, modifier = Modifier.fillMaxWidth())
            else LinearProgressIndicator(Modifier.fillMaxWidth())
            ActionButton("Cancel", controller::cancel)
        }
        CardScanState.Cancelled -> Note("Reading the card was cancelled.", bright = true)
        is CardScanState.Failed -> Note(s.message, bright = true)
        is CardScanState.NoExifTool -> {
            Note(s.message, bright = true)
            ToolHelp(controller.toolProblems)
        }
        is CardScanState.Ready -> Contents(s.contents)
    }

    Label("To")
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(Modifier.weight(1f)) { TextBox(form.destination) { v -> controller.update { it.copy(destination = v) } } }
        ActionButton("Choose…") {
            chooseFolder("Choose where to put the new folder", form.destination)?.let { f -> controller.update { it.copy(destination = f.toString()) } }
        }
    }

    Label("Sequence name")
    TextBox(form.sequenceName) { v -> controller.update { it.copy(sequenceName = v) } }

    if (summary.foundGroups > 1) SplitChoices(controller, form, summary)

    CheckRow("Start the folder name with the date", form.datePrefix) { on -> controller.update { it.copy(datePrefix = on) } }
    CheckRow("Start each photo's name with its capture date and time", form.renamePhotos) { on -> controller.update { it.copy(renamePhotos = on) } }

    Column(Modifier.fillMaxWidth().background(KeylapseColors.Canvas).padding(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (!summary.split) Note("Folder: " + (summary.folder?.toString() ?: "—"), bright = true)
        Note("Example photo name: " + (summary.exampleName ?: "—"), bright = true)
    }
    summary.notes.forEach { Note(it) }
    summary.problems.forEach { Note("Cannot start: $it", bright = true) }

    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (summary.canStart) ActionButton("Import") { controller.start() }
        ActionButton("Close", controller::close)
    }
}

/** The cards found among the mounted volumes: a button for each when there are several, "Look again" always. */
@Composable
private fun CardFinder(controller: CardImportController) {
    val search by controller.cards.collectAsState()
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        when (val c = search) {
            CardSearch.Idle -> {}
            CardSearch.Looking -> Box(Modifier.weight(1f)) { Note("Looking for cards…") }
            is CardSearch.Found -> Box(Modifier.weight(1f)) {
                when {
                    c.cards.isEmpty() -> Note("No card was found. Insert one and press Look again, or choose a folder.")
                    c.cards.size == 1 -> Note("Card found: ${volumeName(c.cards.first())}")
                    else -> Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Note("Several cards were found. Pick one.")
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            c.cards.forEach { card -> ActionButton(volumeName(card)) { controller.setSource(card) } }
                        }
                    }
                }
            }
        }
        ActionButton("Look again") { controller.lookForCards() }
    }
}

internal fun volumeName(volume: Path): String = volume.fileName?.toString() ?: volume.toString()

private val timeFormat = java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", java.util.Locale.ROOT)

internal fun groupTimes(g: CardGroupPlan): String {
    val a = g.start
    val b = g.end
    return if (a == null || b == null) "No capture time" else "${timeFormat.format(a)} to ${timeFormat.format(b)}"
}

/** The gap setting and, when the card holds several timelapses, the list of them. */
@Composable
private fun SplitChoices(controller: CardImportController, form: CardImportForm, summary: CardImportSummary) {
    Column(Modifier.fillMaxWidth().background(KeylapseColors.Canvas).padding(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Label("The card holds ${summary.foundGroups} separate shoots", dim = false)
        CheckRow("Import as one sequence", form.oneSequence) { on -> controller.update { it.copy(oneSequence = on) } }
        if (!form.oneSequence) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Label("New sequence after a gap of")
                Box(Modifier.width(70.dp)) {
                    TextBox(form.gapMinutes?.toString() ?: summary.gapMinutes.toString()) { v ->
                        val minutes = v.trim().toIntOrNull()
                        if (v.isBlank()) controller.update { it.copy(gapMinutes = null) }
                        else if (minutes != null && minutes in 1..MAX_GAP_MINUTES) controller.update { it.copy(gapMinutes = minutes) }
                    }
                }
                Label("minutes")
            }
            summary.groups.forEach { g -> GroupRow(controller, g) }
        }
    }
}

@Composable
private fun GroupRow(controller: CardImportController, g: CardGroupPlan) {
    Column(Modifier.fillMaxWidth().border(1.dp, KeylapseColors.Border).padding(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        CheckRow(
            "${groupTimes(g)}: ${g.photos.size} ${if (g.photos.size == 1) "photo" else "photos"}, ${sizeText(g.bytes)}", g.ticked,
        ) { on -> controller.update { f -> f.copy(unticked = if (on) f.unticked - g.key else f.unticked + g.key) } }
        if (g.ticked) {
            TextBox(g.name) { v -> controller.update { f -> f.copy(groupNames = f.groupNames + (g.key to v)) } }
            Note("Folder: " + (g.folder?.toString() ?: "—"))
        }
    }
}

private const val MAX_GAP_MINUTES = 100_000

@Composable
private fun Contents(c: CardContents) {
    Column(Modifier.fillMaxWidth().background(KeylapseColors.Canvas).padding(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Label("${c.photos.size} ${if (c.photos.size == 1) "photo" else "photos"}, ${sizeText(c.totalBytes)}", dim = false)
        val first = c.firstDate
        val last = c.lastDate
        if (first != null && last != null) Note(if (first == last) "Taken on $first" else "Taken from $first to $last")
        else if (c.photos.isNotEmpty()) Note("No capture dates could be read.")
        if (c.skipped > 0) Note("${c.skipped} other ${if (c.skipped == 1) "file is" else "files are"} not photos and will be left on the card.")
    }
}

@Composable
private fun CheckRow(text: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.clickable { onChange(!checked) }, verticalAlignment = Alignment.CenterVertically) {
        Checkbox(
            checked, onChange,
            colors = CheckboxDefaults.colors(
                checkedColor = KeylapseColors.Text, uncheckedColor = KeylapseColors.TextDim, checkmarkColor = KeylapseColors.Background,
            ),
        )
        Label(text, dim = false)
    }
}

@Composable
private fun CardImportProgress(controller: CardImportController) {
    val run by controller.run.collectAsState()
    val notice by controller.notice.collectAsState()
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        when (val r = run) {
            CardRun.Idle -> {}
            is CardRun.Running -> {
                Label("Copying: ${r.filesDone} of ${r.filesTotal} photos, ${sizeText(r.bytesDone)} of ${sizeText(r.bytesTotal)}", dim = false)
                LinearProgressIndicator(progress = { r.fraction }, modifier = Modifier.fillMaxWidth())
                r.current?.let { Note("Now: $it") }
                r.secondsLeft?.let { Note("About ${lengthText(it.toDouble())} left") }
                if (r.cancelling) Note("Stopping after the photo that is being copied…", bright = true)
                notice?.let { Note(it, bright = true) }
                Note("The card is only read. Photos are copied to the new folder and checked against the originals.")
                if (!r.cancelling) ActionButton("Cancel", controller::cancel)
            }
            is CardRun.Failed -> {
                Label("The import did not run", dim = false)
                Note(r.reason, bright = true)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ActionButton("Back to the choices", controller::dismissResult)
                    ActionButton("Close") { controller.dismissResult(); controller.close() }
                }
            }
            is CardRun.Finished -> if (r.groups.size > 1) {
                GroupsResult(controller, r)
            } else {
                Result(r.outcome)
                if (r.notSelected > 0) Note(notSelectedText(r.notSelected))
                FinishedActions(controller, r.outcome)
            }
        }
    }
}

@Composable
private fun FinishedActions(controller: CardImportController, o: CardImportOutcome) {
    val opening by controller.opening.collectAsState()
    fun close() { controller.dismissResult(); controller.close() }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        when (val state = opening) {
            CardOpen.Opening -> Note("Opening the sequence…", bright = true)
            is CardOpen.OpenedWithNote -> {
                Note(state.note, bright = true)
                ActionButton("Close", ::close)
            }
            is CardOpen.Failed -> {
                Note("The photos were copied safely to ${o.folder}. Opening them failed: ${state.message}", bright = true)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (o.complete && controller.canOpen) ActionButton("Try opening again", controller::retryOpen)
                    ActionButton("Close", ::close)
                }
            }
            CardOpen.ConfirmAnyway -> {
                Note(
                    "A project keeps the frames it started with. Photos imported later are reported as new and do not join it. " +
                        "Opening now makes the project from the photos that are in the folder, without the ones still missing.",
                    bright = true,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ActionButton("Open anyway", controller::confirmOpenAnyway)
                    ActionButton("Back", controller::declineOpenAnyway)
                }
            }
            CardOpen.Idle -> if (o.complete) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ActionButton("Back to the choices", controller::dismissResult)
                    ActionButton("Close", ::close)
                }
            } else {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ActionButton("Try again") { controller.tryAgain() }
                    if (controller.canOpen) ActionButton("Open anyway", controller::openAnyway)
                    ActionButton("Close", ::close)
                }
            }
        }
    }
}

internal fun notSelectedText(n: Int) =
    "$n ${if (n == 1) "photo" else "photos"} on the card ${if (n == 1) "was" else "were"} not selected and ${if (n == 1) "is" else "are"} left on the card."

@Composable
private fun GroupsResult(controller: CardImportController, r: CardRun.Finished) {
    val opening by controller.opening.collectAsState()
    fun close() { controller.dismissResult(); controller.close() }
    val o = r.outcome
    Label(
        if (o.complete) "All ${r.groups.size} sequences were copied and checked" else "Some sequences are not complete",
        dim = false,
    )
    r.groups.forEach { g ->
        Column(Modifier.fillMaxWidth().background(KeylapseColors.Canvas).padding(8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Label("${g.name}: " + if (g.outcome.complete) "complete" else resultTitle(g.outcome), dim = false)
            Note("Folder: ${g.outcome.folder}", bright = true)
            Note("${g.outcome.copied} copied and checked of ${g.photos}" +
                (if (g.outcome.alreadyThere > 0) ", ${g.outcome.alreadyThere} already there" else "") +
                (if (g.outcome.failed.isNotEmpty()) ", ${g.outcome.failed.size} failed" else "") +
                (if (g.outcome.notAttempted > 0) ", ${g.outcome.notAttempted} not copied" else ""))
            g.outcome.stopped?.let { Note(it, bright = true) }
            g.outcome.failed.take(LISTED).forEach { Note("${it.cardPath}: ${it.reason}", bright = true) }
            if (g.outcome.complete && controller.canOpen) ActionButton("Open") { controller.openGroup(g.key) }
        }
    }
    if (r.notSelected > 0) Note(notSelectedText(r.notSelected))
    if (!o.complete) Note("Not every photo is in its folder yet, so the card is still needed. Do not erase it. Try again copies only what is missing.", bright = true)
    when (val state = opening) {
        CardOpen.Opening -> Note("Opening the sequence…", bright = true)
        is CardOpen.OpenedWithNote -> Note(state.note, bright = true)
        is CardOpen.Failed -> Note("Opening failed: ${state.message}", bright = true)
        else -> {}
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (!o.complete) ActionButton("Try again") { controller.tryAgain() }
        ActionButton("Back to the choices", controller::dismissResult)
        ActionButton("Close", ::close)
    }
}

/** The words of the final summary. Only a complete result says every photo was copied and checked. */
internal fun resultTitle(o: CardImportOutcome): String = when {
    o.complete -> "All photos were copied and checked"
    o.cancelled -> "The import was cancelled"
    o.stopped != null -> "The import stopped early"
    else -> "Some photos were not copied"
}

@Composable
private fun Result(o: CardImportOutcome) {
    Label(resultTitle(o), dim = false)
    Note("Folder: ${o.folder}", bright = true)
    val lines = ArrayList<String>()
    lines += "${o.copied} copied and checked"
    if (o.alreadyThere > 0) lines += "${o.alreadyThere} already there, identical, left as they were"
    if (o.renamedForClash > 0) lines += "${o.renamedForClash} renamed because a different file had the same name"
    if (o.withoutCaptureDate > 0) lines += "${o.withoutCaptureDate} without a capture date, so their names were not changed"
    if (o.failed.isNotEmpty()) lines += "${o.failed.size} failed"
    if (o.notAttempted > 0) lines += "${o.notAttempted} not copied"
    Column(Modifier.fillMaxWidth().background(KeylapseColors.Canvas).padding(8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        lines.forEach { Note(it) }
    }
    o.stopped?.let { Note(it, bright = true) }
    if (o.cancelled) Note("Photos copied before you cancelled are kept. The part being copied was removed.")
    if (o.failed.isNotEmpty()) {
        Column(Modifier.fillMaxWidth().heightIn(max = 160.dp).background(KeylapseColors.Canvas).padding(6.dp)) {
            o.failed.take(LISTED).forEach { Note("${it.cardPath}: ${it.reason}", bright = true) }
            if (o.failed.size > LISTED) Note("and ${o.failed.size - LISTED} more")
        }
    }
    o.warnings.forEach { Note(it) }
    if (!o.complete) Note("Not every photo is in the folder yet, so the card is still needed. Do not erase it. Try again copies only what is missing.", bright = true)
}

private const val LISTED = 8
