package io.github.brianm998.keylapse.app.ui.export

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.brianm998.keylapse.app.state.ExportController
import io.github.brianm998.keylapse.app.state.ExportRun
import io.github.brianm998.keylapse.app.theme.KeylapseColors
import io.github.brianm998.keylapse.app.ui.left.ActionButton
import io.github.brianm998.keylapse.app.ui.shell.Label
import io.github.brianm998.keylapse.app.ui.start.Note
import java.nio.file.Path

/**
 * The export dialog, drawn inside the window (never as a window of its own, so it renders offscreen too).
 * It asks for a purpose, not a codec; the codec is under "Technical details".
 */
@Composable
fun ExportOverlay(
    controller: ExportController,
    chooseFolder: (startFolder: String) -> Path? = { null },
    copy: (String) -> Unit = {},
    quit: () -> Unit = {},
) {
    val open by controller.dialogOpen.collectAsState()
    val ask by controller.quitAsk.collectAsState()
    val offer by controller.resumeOffer.collectAsState()
    val run by controller.run.collectAsState()
    if (!open && !ask && offer == null) return
    Box(Modifier.fillMaxSize().background(Color(0xAA000000)).clickable(enabled = false) {}, contentAlignment = Alignment.Center) {
        Column(
            Modifier.width(620.dp).heightIn(max = 760.dp).background(KeylapseColors.Panel).border(1.dp, KeylapseColors.Border)
                .verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            when {
                ask -> QuitQuestion(controller, quit)
                offer != null && run !is ExportRun.Running -> {
                    val o = offer!!
                    Label("Continue the earlier export?", dim = false)
                    Note(o.text)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        ActionButton("Continue", controller::resume)
                        ActionButton("Leave it") { controller.discardStopped() }
                    }
                }
                run !is ExportRun.Idle -> ExportProgressView(controller, copy)
                else -> ExportChoices(controller, chooseFolder)
            }
        }
    }
}

@Composable
private fun QuitQuestion(controller: ExportController, quit: () -> Unit) {
    Label("An export is running", dim = false)
    Note("If you quit now it stops. The chunks it has finished are kept, and the next time you open this sequence Keylapse offers to continue from the last one.")
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        ActionButton("Keep exporting", controller::stayOpen)
        ActionButton("Stop and quit") { controller.stopForQuit(); quit() }
    }
}

@Composable
private fun ExportChoices(controller: ExportController, chooseFolder: (startFolder: String) -> Path?) {
    val form by controller.form.collectAsState()
    val summary by controller.summary.collectAsState()
    var technical by remember { mutableStateOf(false) }

    Label("Export a video", dim = false)
    Note("What is the video for?")
    ExportPreset.entries.forEach { preset ->
        val selected = preset == form.preset
        Column(
            Modifier.fillMaxWidth().background(if (selected) KeylapseColors.Selected else KeylapseColors.Background, RoundedCornerShape(4.dp))
                .selectable(selected, role = Role.RadioButton) { controller.update { it.copy(preset = preset) } }.padding(8.dp),
        ) {
            Row {
                Box(Modifier.weight(1f)) { Label(preset.title, dim = false) }
                summary.size?.takeIf { summary.frames > 0 }?.let { Label("about ${sizeText(preset.estimatedBytes(it, summary.frames))}", dim = !selected) }
            }
            Note(preset.purpose)
        }
    }

    Label("Frames")
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Note("From")
        NumberField(form.first, 70) { n -> controller.update { it.copy(first = n) } }
        Note("to")
        NumberField(if (form.last <= 0) summary.lastFrame else form.last, 70) { n -> controller.update { it.copy(last = n) } }
    }

    Label("Frames per second")
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        exportRates.forEach { (name, rate) -> Choice(name, form.rate == rate) { controller.update { it.copy(rate = rate) } } }
    }

    Label("Photo format")
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        summary.formatChoices.forEach { choice ->
            val detail = choice.unavailable ?: choice.spaceBytes?.let { "about ${sizeText(it)} temporary working space" }
            Choice(
                choice.title, summary.photoFormat == choice.format, enabled = choice.available, detail = detail,
                modifier = Modifier.weight(1f),
            ) { controller.choosePhotoFormat(choice.format) }
        }
    }
    Note("The photos are temporary working files and are deleted after the video is made. 8-bit uses less space but can show banding in skies.")
    summary.formatNotice?.let { Note(it, bright = true) }

    Label("Picture width")
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Choice("Suits the purpose", form.width == WidthChoice.PresetDefault) { controller.update { it.copy(width = WidthChoice.PresetDefault) } }
        Choice("Original", form.width == WidthChoice.Original) { controller.update { it.copy(width = WidthChoice.Original) } }
        listOf(3840, 1920, 1280).forEach { w ->
            Choice("$w", form.width == WidthChoice.Fixed(w)) { controller.update { it.copy(width = WidthChoice.Fixed(w)) } }
        }
    }
    summary.size?.let { Note("The video will be ${it.width} × ${it.height} pixels.") }

    Label("Save as")
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(Modifier.weight(1f)) { TextBox(form.folder) { v -> controller.update { it.copy(folder = v) } } }
        ActionButton("Choose…") { chooseFolder(form.folder)?.let { f -> controller.update { it.copy(folder = f.toString()) } } }
    }
    TextBox(form.fileName) { v -> controller.update { it.copy(fileName = v) } }

    Column(Modifier.fillMaxWidth().background(KeylapseColors.Canvas).padding(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (summary.lengthText.isNotEmpty()) Label("Length of the video: ${summary.lengthText}", dim = false)
        if (summary.estimatedBytes > 0) Note("Estimated file size: about ${sizeText(summary.estimatedBytes)}")
        Note(summary.bitDepthText, bright = true)
        summary.bitDepthWarning?.let { Note(it, bright = true) }
        summary.photoshopNotice?.let { Note(it, bright = true) }
    }
    summary.problems.forEach { Note("Cannot start: $it", bright = true) }

    Box(Modifier.clickable { technical = !technical }.padding(vertical = 2.dp)) { Label((if (technical) "▾  " else "▸  ") + "Technical details") }
    if (technical) Note(summary.technical + (summary.size?.let { ", ${it.width}×${it.height}" } ?: ""))

    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (summary.canStart) ActionButton(if (summary.photoshopNotice != null) "Start export (opens Photoshop)" else "Start export") { controller.start() }
        ActionButton("Close", controller::close)
    }
}

/** A choice button. A disabled one cannot be clicked and is dimmed; its [detail] says why or what it costs. */
@Composable
internal fun Choice(
    text: String,
    selected: Boolean,
    enabled: Boolean = true,
    detail: String? = null,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Column(
        modifier.background(if (selected) KeylapseColors.Selected else KeylapseColors.Background, RoundedCornerShape(4.dp))
            .selectable(selected, enabled = enabled, role = Role.RadioButton, onClick = onClick).padding(horizontal = 9.dp, vertical = 4.dp),
    ) {
        Label(text, dim = !selected || !enabled)
        detail?.let { Note(it, bright = !enabled) }
    }
}

@Composable
internal fun TextBox(value: String, onChange: (String) -> Unit) {
    BasicTextField(
        value, onChange, singleLine = true,
        textStyle = TextStyle(color = KeylapseColors.Text, fontSize = 13.sp),
        cursorBrush = SolidColor(KeylapseColors.Text),
        modifier = Modifier.fillMaxWidth().background(KeylapseColors.Canvas).padding(6.dp),
    )
}

@Composable
private fun NumberField(value: Int, width: Int, onChange: (Int) -> Unit) {
    var text by remember(value) { mutableStateOf(value.toString()) }
    BasicTextField(
        text, { v -> text = v; v.trim().toIntOrNull()?.let(onChange) }, singleLine = true,
        textStyle = TextStyle(color = KeylapseColors.Text, fontSize = 13.sp),
        cursorBrush = SolidColor(KeylapseColors.Text),
        modifier = Modifier.width(width.dp).background(KeylapseColors.Canvas).padding(6.dp),
    )
}
