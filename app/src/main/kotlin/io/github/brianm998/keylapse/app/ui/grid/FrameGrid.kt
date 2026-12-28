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
    LaunchedEffect(state, browser) {
        snapshotFlow {
            val items = state.layoutInfo.visibleItemsInfo
            items.map { it.index + 1 }.toSet() to (items.maxOfOrNull { it.column + 1 } ?: 1)
        }.collect { (visible, columns) ->
            browser.grid = visible
            browser.columns = columns
        }
    }
    DisposableEffect(browser) { onDispose { browser.grid = emptySet(); browser.columns = 1 } }
    LaunchedEffect(current, browser.size, browser) {
        val info = state.layoutInfo
        val item = info.visibleItemsInfo.find { it.index == current - 1 }
        if (item == null || item.offset.y < 0 || item.offset.y + item.size.height > info.viewportEndOffset) {
            state.requestScrollToItem(current - 1)
        }
    }
    Column(Modifier.fillMaxSize()) {
        LazyVerticalGrid(GridCells.Adaptive(browser.size.dp), Modifier.weight(1f), state = state) {
            items(browser.count, key = { it + 1 }) { index ->
                val frame = index + 1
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
        Row(verticalAlignment = Alignment.CenterVertically) {
            Label("Thumbnail size")
            Slider(browser.size, { browser.size = it }, Modifier.padding(start = 12.dp).width(160.dp),
                valueRange = 112f..280f, onValueChangeFinished = { browser.focus.requestFocus() })
        }
    }
}
