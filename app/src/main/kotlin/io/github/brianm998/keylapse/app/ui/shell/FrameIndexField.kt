package io.github.brianm998.keylapse.app.ui.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.brianm998.keylapse.app.state.AppState
import io.github.brianm998.keylapse.app.state.PlaybackState
import io.github.brianm998.keylapse.app.theme.KeylapseColors
import io.github.brianm998.keylapse.app.thumbs.FrameBrowser

/**
 * `frame index: 804 / 832`. Only the number is interactive: a click turns it into a text field holding the current
 * number, all selected. Return goes to that frame (clamped to the sequence) and shows the label again; Escape, losing
 * the focus, or Return on an empty field restores the label and changes nothing. Numbers are 1-based.
 */
@Composable
internal fun FrameIndexField(app: AppState, count: Int, browser: FrameBrowser?) {
    val current by app.currentFrame.collectAsState()
    var editing by remember { mutableStateOf(false) }
    // The same width in both states, so the bar does not jump.
    val width = (count.toString().length * 9 + 12).dp
    Label("   frame index: ", false)
    if (!editing) {
        Box(Modifier.width(width).pointerHoverIcon(PointerIcon.Text)
            .semantics { contentDescription = "Frame index, click to edit" }
            .clickable {
                app.setPlayback(PlaybackState.STOPPED)
                editing = true
            }) { Label(current.toString(), false) }
    } else {
        val focus = remember { FocusRequester() }
        var value by remember { mutableStateOf(current.toString().let { TextFieldValue(it, TextRange(0, it.length)) }) }
        var focused by remember { mutableStateOf(false) }
        fun finish(commit: Boolean) {
            if (!editing) return
            editing = false
            if (commit) value.text.toIntOrNull()?.let {
                app.setPlayback(PlaybackState.STOPPED)
                app.setCurrentFrame(it)
            }
            browser?.focus?.requestFocus()
        }
        LaunchedEffect(Unit) { focus.requestFocus() }
        BasicTextField(
            value = value,
            onValueChange = { v -> if (v.text.all { it in '0'..'9' }) value = v },
            singleLine = true,
            textStyle = TextStyle(color = KeylapseColors.Text, fontSize = 13.sp),
            cursorBrush = SolidColor(Color.White),
            modifier = Modifier.width(width).border(1.dp, KeylapseColors.Border).background(KeylapseColors.Canvas)
                .semantics { contentDescription = "Frame index" }
                .focusRequester(focus)
                .onFocusChanged {
                    if (it.isFocused) focused = true else if (focused) finish(false)
                }
                .onPreviewKeyEvent { e ->
                    when (e.key) {
                        Key.Enter, Key.NumPadEnter -> { if (e.type == KeyEventType.KeyDown) finish(true); true }
                        Key.Escape -> { if (e.type == KeyEventType.KeyDown) finish(false); true }
                        else -> false
                    }
                }
                // The field handles its own caret keys first; whatever it leaves (at the ends of the text) stops
                // here, so the frame browser above never moves the frame while editing.
                .onKeyEvent { e -> e.key in navigationKeys },
        )
    }
    Label(" / $count   ", false)
}

private val navigationKeys = setOf(
    Key.DirectionLeft, Key.DirectionRight, Key.DirectionUp, Key.DirectionDown,
    Key.MoveHome, Key.MoveEnd, Key.PageUp, Key.PageDown,
)
