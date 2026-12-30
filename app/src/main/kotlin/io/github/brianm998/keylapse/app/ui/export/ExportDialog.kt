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
import io.github.brianm998.keylapse.render.SaveMode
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
    val offers by controller.resumeOffers.collectAsState()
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
                    Label(if (offers.size > 1) "Continue an earlier export?" else "Continue the earlier export?", dim = false)
                    for (o in offers) {
                        Note(o.text)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            ActionButton("Continue with ${ExportController.engineName(o.engine)}") { controller.resume(o) }
                            ActionButton("Leave it") { controller.discardStopped(o) }
                        }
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

    val video = form.save.video
    val photos = form.save.photos
    Label("Export", dim = false)
    Label("Save")
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        saveChoices.forEach { (mode, title) ->
            Choice(title, form.save == mode, modifier = Modifier.weight(1f)) { controller.update { it.copy(save = mode) } }
        }
    }
    Note(
        when (form.save) {
            SaveMode.VIDEO -> "The video only. The developed photos are temporary and are deleted after the video is made."
            SaveMode.PHOTOS -> "The developed photos only, full size, in a new folder you choose. No video is made, so FFmpeg is not needed."
            SaveMode.BOTH -> "The video and the developed photos, which are kept in a new folder you choose."
        },
    )
    if (video) Note("What is the video for?")
    if (video) ExportPreset.entries.forEach { preset ->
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

    if (video) {
        Label("Frames per second")
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            exportRates.forEach { (name, rate) -> Choice(name, form.rate == rate) { controller.update { it.copy(rate = rate) } } }
        }
    }

    Label("Photo format")
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        summary.formatChoices.forEach { choice ->
            val detail = choice.unavailable ?: if (photos) {
                choice.photoBytes?.let { "about ${sizeText(it)} for the photos" }
            } else {
                choice.spaceBytes?.let { "about ${sizeText(it)} temporary working space" }
            }
            Choice(
                choice.title, summary.photoFormat == choice.format, enabled = choice.available, detail = detail,
                modifier = Modifier.weight(1f),
            ) { controller.choosePhotoFormat(choice.format) }
        }
    }
    Note(
        (if (photos) "The photos are kept in the folder you choose below. " else "The photos are temporary working files and are deleted after the video is made. ") +
            "8-bit uses less space but can show banding in skies.",
    )
    summary.formatNotice?.let { Note(it, bright = true) }

    if (video) {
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
    }

    if (photos) {
        Label("Photo folder (a new folder)")
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Box(Modifier.weight(1f)) { TextBox(form.photosFolder) { v -> controller.update { it.copy(photosFolder = v) } } }
            ActionButton("Choose…") { chooseFolder(form.photosFolder)?.let { f -> controller.update { it.copy(photosFolder = f.toString()) } } }
        }
        TextBox(form.photosName) { v -> controller.update { it.copy(photosName = v) } }
        Note("The photos are named after this folder and the frame number, for example ${form.photosName.trim().ifEmpty { "folder" }}_00001. Photos are always full size.")
    }

    Column(Modifier.fillMaxWidth().background(KeylapseColors.Canvas).padding(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (video && summary.lengthText.isNotEmpty()) Label("Length of the video: ${summary.lengthText}", dim = false)
        if (!video && summary.frames > 0) Label("${summary.frames} photos", dim = false)
        if (summary.estimatedBytes > 0) Note("Estimated file size: about ${sizeText(summary.estimatedBytes)}")
        if (photos) summary.formatChoices.firstOrNull { it.format == summary.photoFormat }?.photoBytes?.let {
            Note("The photos will take about ${sizeText(it)}.")
        }
        Note(summary.bitDepthText, bright = true)
        summary.bitDepthWarning?.let { Note(it, bright = true) }
        summary.photoshopNotice?.let { Note(it, bright = true) }
    }
    summary.problems.forEach { Note("Cannot start: $it", bright = true) }

    if (video) Box(Modifier.clickable { technical = !technical }.padding(vertical = 2.dp)) { Label((if (technical) "▾  " else "▸  ") + "Technical details") }
    if (video && technical) Note(summary.technical + (summary.size?.let { ", ${it.width}×${it.height}" } ?: ""))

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

private val saveChoices = listOf(SaveMode.VIDEO to "Video", SaveMode.PHOTOS to "Photos", SaveMode.BOTH to "Both")
