package io.github.brianm998.keylapse.app.ui.right

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.brianm998.keylapse.app.theme.KeylapseColors
import io.github.brianm998.keylapse.app.ui.shell.Label

/** What a slider can ask for. Dragging is one gesture: [begin] before the first [set], [end] after the last. */
internal class SliderActions(
    val set: (Double) -> Unit,
    val begin: () -> Unit,
    val end: () -> Unit,
    val reset: () -> Unit,
    val toggleKeyframe: () -> Unit,
    val goTo: (Int) -> Unit,
)

@Composable
private fun SmallButton(name: String, text: String, enabled: Boolean = true, click: () -> Unit) {
    Box(
        Modifier.semantics { contentDescription = name; role = Role.Button }
            .background(KeylapseColors.Selected)
            .clickable(enabled = enabled, role = Role.Button, onClick = click)
            .padding(horizontal = 6.dp, vertical = 2.dp),
    ) { Label(text, dim = !enabled) }
}

@Composable
internal fun ControlSlider(state: SliderState, model: ControlsModel, actions: SliderActions, hover: HoveredValue? = null) {
    val spec = state.spec
    var dragging by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) { Label(spec.label, dim = false) }
            NumberField(state, actions.set, hover)
            Spacer(Modifier.width(4.dp))
            SmallButton("Reset ${spec.label}", "↺", enabled = !state.isDefault, click = actions.reset)
        }
        KeylapseSlider(
            value = state.value.toFloat().coerceIn(spec.min.toFloat(), spec.max.toFloat()),
            onValueChange = {
                if (!dragging) { dragging = true; actions.begin() }
                actions.set(model.snap(spec, it.toDouble()))
            },
            onValueChangeFinished = { dragging = false; actions.end() },
            valueRange = spec.min.toFloat()..spec.max.toFloat(),
            modifier = Modifier.fillMaxWidth().semantics { contentDescription = "${spec.label} slider" },
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            SmallButton("Previous ${spec.label} keyframe", "◂", state.previousKeyframe != null) {
                state.previousKeyframe?.let(actions.goTo)
            }
            Spacer(Modifier.width(4.dp))
            // Filled diamond: this frame is a keyframe. Click adds or deletes it.
            SmallButton(
                if (state.isKeyframe) "Delete ${spec.label} keyframe at this frame" else "Add ${spec.label} keyframe at this frame",
                if (state.isKeyframe) "◆" else "◇",
                click = actions.toggleKeyframe,
            )
            Spacer(Modifier.width(4.dp))
            SmallButton("Next ${spec.label} keyframe", "▸", state.nextKeyframe != null) {
                state.nextKeyframe?.let(actions.goTo)
            }
            Spacer(Modifier.width(6.dp))
            Label(state.keyframeText)
        }
        state.clampText?.let {
            Label("⚠ $it", dim = false)
        }
    }
}

@Composable
private fun NumberField(state: SliderState, set: (Double) -> Unit, hover: HoveredValue?) {
    var text by remember(state.value) { mutableStateOf(format(state.value)) }
    val source = remember { MutableInteractionSource() }
    val over by source.collectIsHoveredAsState()
    var focused by remember { mutableStateOf(false) }
    val spec = state.spec
    if (hover != null) {
        LaunchedEffect(over, spec) { if (over) hover.enter(spec) else hover.leave(spec) }
        // A row that leaves the panel (folded group, other engine) sends no exit event.
        DisposableEffect(spec) { onDispose { hover.leave(spec) } }
        LaunchedEffect(focused) { hover.typing = focused }
        DisposableEffect(Unit) { onDispose { if (focused) hover.typing = false } }
    }
    BasicTextField(
        value = text,
        onValueChange = {
            text = it
            it.trim().toDoubleOrNull()?.takeIf(Double::isFinite)?.let(set)
        },
        singleLine = true,
        textStyle = TextStyle(color = KeylapseColors.Text, fontSize = 13.sp),
        cursorBrush = SolidColor(Color.White),
        modifier = Modifier.width(64.dp)
            // The hand overrides the field's own text cursor, except while typing.
            .pointerHoverIcon(PointerIcon(valueCursor), overrideDescendants = !focused)
            .hoverable(source)
            .onFocusChanged { focused = it.isFocused }
            .border(1.dp, KeylapseColors.Border).background(KeylapseColors.Canvas)
            .padding(horizontal = 4.dp, vertical = 2.dp)
            .semantics { contentDescription = "${state.spec.label} value" },
    )
}
