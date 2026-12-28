package io.github.brianm998.keylapse.app.ui.strip

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.brianm998.keylapse.app.theme.KeylapseColors
import io.github.brianm998.keylapse.app.thumbs.*

/** The width of one frame in the strip. The curves use the same value, so both share one axis. */
internal fun stripPitch(height: Dp): Dp = (height * 1.5f).coerceAtLeast(112.dp)

@Composable
internal fun ThumbnailStrip(browser: FrameBrowser, height: Dp, state: LazyListState = rememberLazyListState()) {
    val width = stripPitch(height)
    val pitch = with(LocalDensity.current) { width.roundToPx() }
    val current = browser.current
    LaunchedEffect(state, browser) {
        snapshotFlow { state.layoutInfo.visibleItemsInfo.map { it.index + 1 }.toSet() }
            .collect { browser.strip = it }
    }
    DisposableEffect(browser) { onDispose { browser.strip = emptySet() } }
    LaunchedEffect(current, pitch, browser) {
        val info = state.layoutInfo
        val item = info.visibleItemsInfo.find { it.index == current - 1 }
        val viewport = info.viewportEndOffset
        if (item == null || item.offset < 0 || item.offset + pitch > viewport) {
            val offset = if (current > state.firstVisibleItemIndex + 1) minOf(0, pitch - viewport) else 0
            state.requestScrollToItem(current - 1, offset)
        }
    }
    LazyRow(state = state, modifier = Modifier.fillMaxWidth().height(height).background(KeylapseColors.Panel)
        .pointerInput(browser, pitch) {
            fun frame(x: Float) = FrameAxis(state.firstVisibleItemIndex + 1, state.firstVisibleItemScrollOffset,
                pitch, browser.count).frameAt(x)
            awaitEachGesture {
                val down = awaitFirstDown(pass = PointerEventPass.Initial)
                down.consume()
                browser.focus.requestFocus()
                val modifiers = currentEvent.keyboardModifiers
                var dragging = false
                do {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    val change = event.changes.firstOrNull { it.id == down.id } ?: break
                    if (change.isConsumed) break
                    change.consume()
                    if ((change.position - down.position).getDistance() > viewConfiguration.touchSlop) dragging = true
                    if (dragging) browser.app.setCurrentFrame(frame(change.position.x))
                    else if (!change.pressed) browser.app.selectFrame(frame(change.position.x),
                        modifiers.isShiftPressed, modifiers.isCtrlPressed || modifiers.isMetaPressed)
                } while (change.pressed)
            }
        }) {
        items(browser.count, key = { it + 1 }) { index ->
            browser.Tile(index + 1, Modifier.width(width).fillMaxHeight())
        }
    }
}
