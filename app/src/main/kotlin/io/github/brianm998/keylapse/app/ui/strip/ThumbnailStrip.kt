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
import io.github.brianm998.keylapse.app.state.FrameFilter
import io.github.brianm998.keylapse.app.theme.KeylapseColors
import io.github.brianm998.keylapse.app.thumbs.*

/** The width of one frame in the strip. The curves use the same value, so both share one axis. */
internal fun stripPitch(height: Dp): Dp = (height * 1.5f).coerceAtLeast(112.dp)

@Composable
internal fun ThumbnailStrip(browser: FrameBrowser, height: Dp, state: LazyListState = rememberLazyListState()) {
    val width = stripPitch(height)
    val pitch = with(LocalDensity.current) { width.roundToPx() }
    val current = browser.current
    val shown = browser.shown
    val keyframesOnly = browser.app.frameFilter.collectAsState().value == FrameFilter.KEYFRAMES
    LaunchedEffect(state, browser) {
        snapshotFlow {
            val shown = browser.shown
            state.layoutInfo.visibleItemsInfo.filter { it.index < shown.size }.map { shown.frameAt(it.index) }.toSet()
        }.collect { browser.strip = it }
    }
    DisposableEffect(browser) { onDispose { browser.strip = emptySet() } }
    // Scrolls to the shown frame nearest to the current one, and again whenever the shown list changes.
    LaunchedEffect(current, pitch, browser, shown) {
        val target = shown.nearestPosition(current)
        if (target < 0) return@LaunchedEffect
        val info = state.layoutInfo
        val item = info.visibleItemsInfo.find { it.index == target }
        val viewport = info.viewportEndOffset
        if (item == null || item.offset < 0 || item.offset + pitch > viewport) {
            val offset = if (target > state.firstVisibleItemIndex) minOf(0, pitch - viewport) else 0
            state.requestScrollToItem(target, offset)
        }
    }
    Box(Modifier.fillMaxWidth().height(height).background(KeylapseColors.Panel)) {
        LazyRow(state = state, modifier = Modifier.fillMaxSize()
            .pointerInput(browser, pitch) {
                fun frame(x: Float): Int? {
                    val shown = browser.shown
                    if (shown.size == 0) return null
                    return FrameAxis(state.firstVisibleItemIndex + 1, state.firstVisibleItemScrollOffset, pitch, shown)
                        .frameAt(x)
                }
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
                        val frame = frame(change.position.x)
                        if (frame != null) {
                            if (dragging) browser.app.setCurrentFrame(frame)
                            else if (!change.pressed) browser.app.selectFrame(frame,
                                modifiers.isShiftPressed, modifiers.isCtrlPressed || modifiers.isMetaPressed)
                        }
                    } while (change.pressed)
                }
            }) {
            items(shown.size, key = { shown.frameAt(it) }) { index ->
                browser.Tile(shown.frameAt(index), Modifier.width(width).fillMaxHeight(), keyframeLabel = keyframesOnly)
            }
        }
        if (shown.size == 0) NoKeyframes(browser, Modifier.fillMaxSize())
    }
}
