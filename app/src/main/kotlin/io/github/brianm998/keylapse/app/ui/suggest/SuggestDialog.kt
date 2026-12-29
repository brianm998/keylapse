package io.github.brianm998.keylapse.app.ui.suggest

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.horizontalScroll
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
import io.github.brianm998.keylapse.app.state.EditCommand
import io.github.brianm998.keylapse.app.state.SuggestController
import io.github.brianm998.keylapse.app.state.SuggestForm
import io.github.brianm998.keylapse.app.theme.KeylapseColors
import io.github.brianm998.keylapse.app.ui.left.ActionButton
import io.github.brianm998.keylapse.app.ui.shell.Label
import io.github.brianm998.keylapse.app.ui.start.Note

/** What the dialog says about the keyframes when it asks Replace or Add. */
internal const val REPLACE_NOTE =
    "Replace affects only the ticked sliders. It keeps the look roughly, but loses detail between the new keyframes."

/**
 * The Suggest Keyframes dialog, drawn inside the window (never as a window of its own, so it renders offscreen).
 * [thumbnail] draws one suggested frame's picture; the dialog adds the frame number.
 */
@Composable
internal fun SuggestOverlay(
    controller: SuggestController,
    thumbnail: @Composable (frame: Int, modifier: Modifier) -> Unit = { _, modifier -> Box(modifier.background(KeylapseColors.Graph)) },
) {
    val state by controller.state.collectAsState()
    if (!state.open) return
    val form by controller.form.collectAsState()
    val controls by controller.controls.collectAsState()
    Box(Modifier.fillMaxSize().background(Color(0xAA000000)).clickable(enabled = false) {}, contentAlignment = Alignment.Center) {
        Column(
            Modifier.width(640.dp).heightIn(max = 760.dp).background(KeylapseColors.Panel).border(1.dp, KeylapseColors.Border)
                .verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Label("Suggest keyframes", dim = false)
            val plan = state.plan
            if (state.measuring) {
                Note(
                    if (state.byLength != null) "Working out the keyframes…"
                    else "Measuring the photos… ${state.measured} of ${state.frameCount} frames measured so far.",
                )
            } else if (plan != null) {
                val measured = if (state.byLength == null) "${state.measured} of ${state.frameCount} frames measured. " else ""
                Note("$measured${plan.size} ${if (plan.size == 1) "keyframe" else "keyframes"} suggested.", bright = true)
            }
            state.byLength?.let { Note(it, bright = true) }
            state.substitution?.let { Note(it, bright = true) }
            state.message?.let { Note(it, bright = true) }

            if (plan != null) {
                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    plan.forEach { k ->
                        Column(Modifier.width(96.dp)) {
                            thumbnail(k.frame, Modifier.fillMaxWidth().height(64.dp))
                            Label("Frame ${k.frame}", dim = false)
                        }
                    }
                }
            }

            Label("Maximum number of keyframes")
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                BasicTextField(
                    form.maximumText, controller::setMaximum, singleLine = true,
                    textStyle = TextStyle(color = KeylapseColors.Text, fontSize = 13.sp),
                    cursorBrush = SolidColor(KeylapseColors.Text),
                    modifier = Modifier.width(80.dp).background(KeylapseColors.Canvas).padding(6.dp),
                )
                Note(if (form.maximumValid) "Leave empty for no limit, or give 2 or more." else "Give 2 or more, or leave it empty.", bright = !form.maximumValid)
            }

            Label("Sensitivity")
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Note("Fewer keyframes")
                for (level in 0 until SuggestForm.SENSITIVITY_LEVELS) {
                    Choice("${level + 1}", form.sensitivity == level) { controller.setSensitivity(level) }
                }
                Note("More keyframes")
            }

            Label("Sliders that get keyframes")
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                controls.forEach { c ->
                    val ticked = c.cliName in form.controls
                    Choice((if (ticked) "☑  " else "☐  ") + c.label, ticked) { controller.toggle(c.cliName) }
                }
            }

            if (state.hasKeyframes) {
                Label("This project already has keyframes")
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Choice("Add to them", form.mode == EditCommand.SuggestMode.ADD) { controller.setMode(EditCommand.SuggestMode.ADD) }
                    Choice("Replace them", form.mode == EditCommand.SuggestMode.REPLACE) { controller.setMode(EditCommand.SuggestMode.REPLACE) }
                }
                if (form.mode == EditCommand.SuggestMode.REPLACE) Note(REPLACE_NOTE)
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ActionButton("Skip", controller::skip)
                if (controller.canApply()) ActionButton("Add keyframes") { controller.apply() }
            }
        }
    }
}

@Composable
private fun Choice(text: String, selected: Boolean, onClick: () -> Unit) {
    Box(Modifier.background(if (selected) KeylapseColors.Selected else KeylapseColors.Background, RoundedCornerShape(4.dp))
        .selectable(selected, role = Role.RadioButton, onClick = onClick).padding(horizontal = 9.dp, vertical = 4.dp)) {
        Label(text, dim = !selected)
    }
}
