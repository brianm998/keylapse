package io.github.brianm998.keylapse.app.ui.grid

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.material3.Slider
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.unit.dp
import io.github.brianm998.keylapse.app.state.ViewMode
import io.github.brianm998.keylapse.app.thumbs.*
import io.github.brianm998.keylapse.app.ui.shell.Label

@Composable
internal fun FrameGrid(browser: FrameBrowser, state: LazyGridState = rememberLazyGridState()) {
    val current = browser.current
    val shown = browser.shown
    LaunchedEffect(state, browser) {
        snapshotFlow {
            val shown = browser.shown
            val items = state.layoutInfo.visibleItemsInfo.filter { it.index < shown.size }
            items.map { shown.frameAt(it.index) }.toSet() to (items.maxOfOrNull { it.column + 1 } ?: 1)
        }.collect { (visible, columns) ->
            browser.grid = visible
            browser.columns = columns
        }
    }
    DisposableEffect(browser) { onDispose { browser.grid = emptySet(); browser.columns = 1 } }
    // Scrolls to the shown frame nearest to the current one, and again whenever the shown list changes.
    LaunchedEffect(current, browser.size, browser, shown) {
        val target = shown.nearestPosition(current)
        if (target < 0) return@LaunchedEffect
        val info = state.layoutInfo
        val item = info.visibleItemsInfo.find { it.index == target }
        if (item == null || item.offset.y < 0 || item.offset.y + item.size.height > info.viewportEndOffset) {
            state.requestScrollToItem(target)
        }
    }
    Column(Modifier.fillMaxSize()) {
        Box(Modifier.weight(1f)) {
            LazyVerticalGrid(GridCells.Adaptive(browser.size.dp), Modifier.fillMaxSize(), state = state) {
                items(shown.size, key = { shown.frameAt(it) }) { index ->
                    val frame = shown.frameAt(index)
                    browser.Tile(frame, Modifier.aspectRatio(1.5f).pointerInput(browser, frame) {
                        var previous: PointerInputChange? = null
                        awaitEachGesture {
                            val down = awaitFirstDown()
                            val modifiers = currentEvent.keyboardModifiers
                            val up = waitForUpOrCancellation() ?: return@awaitEachGesture
                            up.consume()
                            browser.focus.requestFocus()
                            val last = previous
                            if (!modifiers.isShiftPressed && !modifiers.isCtrlPressed && !modifiers.isMetaPressed &&
                                last != null && down.uptimeMillis - last.uptimeMillis <= viewConfiguration.doubleTapTimeoutMillis &&
                                (down.position - last.position).getDistance() <= viewConfiguration.touchSlop) {
                                browser.app.chooseFrame(frame)
                                browser.app.setViewMode(ViewMode.FRAME)
                            } else {
                                browser.app.selectFrame(frame, modifiers.isShiftPressed,
                                    modifiers.isCtrlPressed || modifiers.isMetaPressed)
                            }
                            previous = up
                        }
                    })
                }
            }
            if (shown.size == 0) NoKeyframes(browser, Modifier.fillMaxSize())
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Label("Thumbnail size")
            Slider(browser.size, { browser.size = it }, Modifier.padding(start = 12.dp).width(160.dp),
                valueRange = 112f..280f, onValueChangeFinished = { browser.focus.requestFocus() })
        }
    }
}
