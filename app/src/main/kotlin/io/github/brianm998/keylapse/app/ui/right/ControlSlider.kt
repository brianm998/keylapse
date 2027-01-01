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
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.material3.Text
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.material3.LocalTextStyle
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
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
    /** The pointer came over this slider: the viewer may prepare pictures for it in advance. */
    val point: () -> Unit = {},
    /** A valid number typed in the value field; the same as [set] unless the panel gives it a gesture of its own. */
    val type: (Double) -> Unit = set,
    /** The value field lost focus: a typing gesture ends now. */
    val typingDone: () -> Unit = {},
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
        TrackColour.GREY_MULTICOLOUR ->
            Brush.horizontalGradient(*KeylapseColors.MulticolourStops.toTypedArray())
    }
}

/** The narrowest the label column gets; [labelColumnWidth] widens it where the font needs more. */
internal val MIN_LABEL_WIDTH = 76.dp
/** The longest common one-word label; the label column is sized to show it on one line. */
internal const val LONGEST_LABEL = "Temperature"
internal val LABEL_FONT_SIZE = 12.sp

/**
 * Below this width the slider cannot share a line with the label and the value and still be usable:
 * label column, three gaps, the value field and at least 62 dp of slider.
 */
internal fun inlineMinWidth(labelWidth: Dp): Dp = labelWidth + 6.dp + 6.dp + 6.dp + 52.dp + 62.dp

/** The label column: [MIN_LABEL_WIDTH], or the measured width of [LONGEST_LABEL] plus 4 dp where that is more. */
@Composable
internal fun labelColumnWidth(): Dp {
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val style = LocalTextStyle.current.merge(TextStyle(fontSize = LABEL_FONT_SIZE))
    return remember(measurer, density, style) {
        val px = measurer.measure(LONGEST_LABEL, style, maxLines = 1, softWrap = false).size.width
        maxOf(MIN_LABEL_WIDTH, with(density) { px.toDp() } + 4.dp)
    }
}

/** Said on the rows whose sliders Boost holds at the maximum. */
internal const val BOOST_TEXT = "Set to maximum by Boost"

/** The state as shown while Boost holds the control at [lockedAt]: that value, no clamp marker. */
private fun SliderState.shown(lockedAt: Double?): SliderState =
    if (lockedAt == null) this else copy(value = lockedAt, clamp = null)

@Composable
internal fun ControlSlider(
    actual: SliderState, model: ControlsModel, actions: SliderActions, hover: HoveredValue? = null,
    /** The value this control is forced to show (and cannot be edited at) while Boost is shown; null when it is free. */
    lockedAt: Double? = null,
) {
    val state = actual.shown(lockedAt)
    val spec = state.spec
    val locked = lockedAt != null
    var dragging by remember { mutableStateOf(false) }
    // Boost switched on mid-drag: end the gesture once and ignore the rest of the drag.
    LaunchedEffect(locked) { if (locked && dragging) { dragging = false; actions.end() } }
    @Composable
    fun slider(modifier: Modifier) = KeylapseSlider(
        value = ControlsModel.positionOf(spec, state.value).toFloat(),
        enabled = !locked,
        onValueChange = {
            if (locked) return@KeylapseSlider
            if (!dragging) { dragging = true; actions.begin() }
            actions.set(model.snap(spec, ControlsModel.valueAt(spec, it.toDouble())))
        },
        onValueChangeFinished = { if (dragging) { dragging = false; actions.end() } },
        valueRange = 0f..1f,
        modifier = modifier.semantics { contentDescription = "${spec.label} slider"; stateDescription = format(state.value) },
        trackBrush = trackBrush(spec.trackColour, ControlsModel.positionOf(spec, spec.default).toFloat()),
    )
    @Composable
    fun labelText(modifier: Modifier, align: TextAlign) = Text(
        spec.label, color = KeylapseColors.Text, fontSize = LABEL_FONT_SIZE, maxLines = 2, overflow = TextOverflow.Ellipsis,
        textAlign = align, modifier = modifier.semantics { contentDescription = spec.label },
    )
    val labelWidth = labelColumnWidth()
    val rowSource = remember { MutableInteractionSource() }
    val rowOver by rowSource.collectIsHoveredAsState()
    LaunchedEffect(rowOver, spec) { if (rowOver) actions.point() }
    BoxWithConstraints(Modifier.fillMaxWidth().padding(vertical = 2.dp).hoverable(rowSource)) {
        val inline = maxWidth >= inlineMinWidth(labelWidth)
        Column(Modifier.fillMaxWidth()) {
            if (inline) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    labelText(Modifier.width(labelWidth),TextAlign.End)
                    Spacer(Modifier.width(6.dp))
                    slider(Modifier.weight(1f))
                    Spacer(Modifier.width(6.dp))
                    NumberField(state, actions, hover, !locked)
                }
            } else {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    labelText(Modifier.weight(1f), TextAlign.Start)
                    Spacer(Modifier.width(4.dp))
                    NumberField(state, actions, hover, !locked)
                }
                slider(Modifier.fillMaxWidth())
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (inline) Spacer(Modifier.width(labelWidth + 6.dp))
                SmallButton("Previous ${spec.label} keyframe", "◂", state.previousKeyframe != null) {
                    state.previousKeyframe?.let(actions.goTo)
                }
                Spacer(Modifier.width(4.dp))
                // Filled diamond: this frame is a keyframe. Click adds or deletes it.
                SmallButton(
                    if (state.isKeyframe) "Delete ${spec.label} keyframe at this frame" else "Add ${spec.label} keyframe at this frame",
                    if (state.isKeyframe) "◆" else "◇",
                    enabled = !locked,
                    click = actions.toggleKeyframe,
                )
                Spacer(Modifier.width(4.dp))
                SmallButton("Next ${spec.label} keyframe", "▸", state.nextKeyframe != null) {
                    state.nextKeyframe?.let(actions.goTo)
                }
                if (inline) {
                    Spacer(Modifier.width(6.dp))
                    Box(Modifier.weight(1f)) { Label(if (locked) BOOST_TEXT else state.keyframeText) }
                } else Spacer(Modifier.weight(1f))
                Spacer(Modifier.width(4.dp))
                SmallButton("Reset ${spec.label}", "↺", enabled = !state.isDefault && !locked, click = actions.reset)
            }
            if (!inline) Label(if (locked) BOOST_TEXT else state.keyframeText)
            state.clampText?.let {
                Text("⚠ $it", color = KeylapseColors.Text, fontSize = 13.sp)
            }
        }
    }
}

@Composable
private fun NumberField(state: SliderState, actions: SliderActions, hover: HoveredValue?, editable: Boolean = true) {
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
            it.trim().toDoubleOrNull()?.takeIf(Double::isFinite)?.let(actions.type)
        },
        singleLine = true,
        readOnly = !editable,
        enabled = editable,
        textStyle = TextStyle(color = KeylapseColors.Text, fontSize = 13.sp),
        cursorBrush = SolidColor(Color.White),
        modifier = Modifier.width(52.dp)
            // The hand overrides the field's own text cursor, except while typing.
            .pointerHoverIcon(PointerIcon(valueCursor), overrideDescendants = !focused)
            .hoverable(source)
            .onFocusChanged {
                if (focused && !it.isFocused) actions.typingDone()
                focused = it.isFocused
            }
            .border(1.dp, KeylapseColors.Border).background(KeylapseColors.Canvas)
            .padding(horizontal = 4.dp, vertical = 2.dp)
            .semantics { contentDescription = "${state.spec.label} value" },
    )
}
