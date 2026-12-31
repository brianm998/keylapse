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
import androidx.compose.material3.Text
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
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

/** Below this width the slider cannot share a line with the label and the value and still be usable. */
private val INLINE_MIN_WIDTH = 196.dp
private val LABEL_WIDTH = 64.dp

@Composable
internal fun ControlSlider(state: SliderState, model: ControlsModel, actions: SliderActions, hover: HoveredValue? = null) {
    val spec = state.spec
    var dragging by remember { mutableStateOf(false) }
    @Composable
    fun slider(modifier: Modifier) = KeylapseSlider(
        value = state.value.toFloat().coerceIn(spec.min.toFloat(), spec.max.toFloat()),
        onValueChange = {
            if (!dragging) { dragging = true; actions.begin() }
            actions.set(model.snap(spec, it.toDouble()))
        },
        onValueChangeFinished = { dragging = false; actions.end() },
        valueRange = spec.min.toFloat()..spec.max.toFloat(),
        modifier = modifier.semantics { contentDescription = "${spec.label} slider" },
    )
    @Composable
    fun labelText(modifier: Modifier, align: TextAlign) = Text(
        spec.label, color = KeylapseColors.Text, fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis,
        textAlign = align, modifier = modifier.semantics { contentDescription = spec.label },
    )
    BoxWithConstraints(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
        val inline = maxWidth >= INLINE_MIN_WIDTH
        Column(Modifier.fillMaxWidth()) {
            if (inline) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    labelText(Modifier.width(LABEL_WIDTH), TextAlign.End)
                    Spacer(Modifier.width(6.dp))
                    slider(Modifier.weight(1f))
                    Spacer(Modifier.width(6.dp))
                    NumberField(state, actions.set, hover)
                }
            } else {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    labelText(Modifier.weight(1f), TextAlign.Start)
                    Spacer(Modifier.width(4.dp))
                    NumberField(state, actions.set, hover)
                }
                slider(Modifier.fillMaxWidth())
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (inline) Spacer(Modifier.width(LABEL_WIDTH + 6.dp))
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
                if (inline) {
                    Spacer(Modifier.width(6.dp))
                    Box(Modifier.weight(1f)) { Label(state.keyframeText) }
                } else Spacer(Modifier.weight(1f))
                Spacer(Modifier.width(4.dp))
                SmallButton("Reset ${spec.label}", "↺", enabled = !state.isDefault, click = actions.reset)
            }
            if (!inline) Label(state.keyframeText)
            state.clampText?.let {
                Text("⚠ $it", color = KeylapseColors.Text, fontSize = 13.sp)
            }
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
        modifier = Modifier.width(52.dp)
            // The hand overrides the field's own text cursor, except while typing.
            .pointerHoverIcon(PointerIcon(valueCursor), overrideDescendants = !focused)
            .hoverable(source)
            .onFocusChanged { focused = it.isFocused }
            .border(1.dp, KeylapseColors.Border).background(KeylapseColors.Canvas)
            .padding(horizontal = 4.dp, vertical = 2.dp)
            .semantics { contentDescription = "${state.spec.label} value" },
    )
}
