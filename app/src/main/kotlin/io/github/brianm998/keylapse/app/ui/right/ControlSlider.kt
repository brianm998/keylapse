package io.github.brianm998.keylapse.app.ui.right

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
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
import io.github.brianm998.keylapse.engine.TrackColour
import androidx.compose.ui.graphics.Brush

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

/** The track fill for [colour]; a two-colour track turns neutral grey at [neutralAt] (0 to 1 along the track). */
internal fun trackBrush(colour: TrackColour, neutralAt: Float): Brush {
    val grey = KeylapseColors.TrackGrey
    val at = neutralAt.coerceIn(0f, 1f)
    fun twoColour(low: Color, high: Color) =
        Brush.horizontalGradient(0f to low, at to grey, 1f to high)
    return when (colour) {
        TrackColour.NEUTRAL -> SolidColor(KeylapseColors.SliderTrack)
        TrackColour.BLUE_YELLOW -> twoColour(KeylapseColors.TrackBlue, KeylapseColors.TrackYellow)
        TrackColour.GREEN_MAGENTA -> twoColour(KeylapseColors.TrackGreen, KeylapseColors.TrackMagenta)
        TrackColour.MAGENTA_GREEN -> twoColour(KeylapseColors.TrackMagenta, KeylapseColors.TrackGreen)
        TrackColour.GREY_MULTICOLOUR -> Brush.horizontalGradient(
            0f to grey, 0.2f to KeylapseColors.TrackRed, 0.4f to KeylapseColors.TrackYellow,
            0.6f to KeylapseColors.TrackGreen, 0.8f to KeylapseColors.TrackCyan, 1f to KeylapseColors.TrackMagenta,
        )
    }
}

@Composable
internal fun ControlSlider(state: SliderState, model: ControlsModel, actions: SliderActions) {
    val spec = state.spec
    var dragging by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) { Label(spec.label, dim = false) }
            NumberField(state, actions.set)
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
            trackBrush = trackBrush(spec.trackColour, ((spec.default - spec.min) / (spec.max - spec.min)).toFloat()),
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
private fun NumberField(state: SliderState, set: (Double) -> Unit) {
    var text by remember(state.value) { mutableStateOf(format(state.value)) }
    BasicTextField(
        value = text,
        onValueChange = {
            text = it
            it.trim().toDoubleOrNull()?.takeIf(Double::isFinite)?.let(set)
        },
        singleLine = true,
        textStyle = TextStyle(color = KeylapseColors.Text, fontSize = 13.sp),
        cursorBrush = SolidColor(Color.White),
        modifier = Modifier.width(64.dp).border(1.dp, KeylapseColors.Border).background(KeylapseColors.Canvas)
            .padding(horizontal = 4.dp, vertical = 2.dp)
            .semantics { contentDescription = "${state.spec.label} value" },
    )
}
