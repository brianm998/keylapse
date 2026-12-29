package io.github.brianm998.keylapse.app.ui.grid

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.semantics.Role
import io.github.brianm998.keylapse.app.theme.KeylapseColors
import androidx.compose.material3.Slider
import androidx.compose.ui.platform.LocalDensity
import io.github.brianm998.keylapse.app.ui.keyframes.MIN_PHOTO_WIDTH
import io.github.brianm998.keylapse.app.ui.keyframes.keyframesLayout
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.unit.dp
import io.github.brianm998.keylapse.app.state.FrameFilter
import io.github.brianm998.keylapse.app.state.ViewMode
import io.github.brianm998.keylapse.app.ui.keyframes.TemperatureCaption
import io.github.brianm998.keylapse.app.ui.keyframes.TintCaption
import io.github.brianm998.keylapse.app.ui.keyframes.whiteBalanceAt
import io.github.brianm998.keylapse.engine.ControlSpec
import io.github.brianm998.keylapse.app.thumbs.*
import io.github.brianm998.keylapse.app.ui.shell.Label

/** Tiles narrower than this put temperature and tint on lines above the frame number. */
private val STACK_BELOW = 240.dp

@Composable
internal fun FrameGrid(
    browser: FrameBrowser,
    controls: List<ControlSpec> = emptyList(),
    state: LazyGridState = rememberLazyGridState(),
) {
    val current = browser.current
    val shown = browser.shown
    val filter = browser.app.frameFilter.collectAsState().value
    val captions = filter == FrameFilter.KEYFRAMES
    val fit = browser.fit(filter)
    val project = browser.app.sequence.collectAsState().value?.project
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
    LaunchedEffect(current, browser.size, browser, shown, fit) {
        val target = shown.nearestPosition(current)
        if (target < 0) return@LaunchedEffect
        val info = state.layoutInfo
        val item = info.visibleItemsInfo.find { it.index == target }
        if (item == null || item.offset.y < 0 || item.offset.y + item.size.height > info.viewportEndOffset) {
            state.requestScrollToItem(target)
        }
    }
    Column(Modifier.fillMaxSize()) {
        BoxWithConstraints(Modifier.weight(1f)) {
            val aspect = project?.preview?.let { it.width.toFloat() / it.height } ?: 1.5f
            val layout = keyframesLayout(shown.size, aspect, maxWidth.value, maxHeight.value, MIN_PHOTO_WIDTH)
            val density = LocalDensity.current.density
            val edge = if (fit) (maxOf(layout.width, layout.height) * density).toInt() else 0
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
                LazyVerticalGrid(
                    if (fit) GridCells.Fixed(layout.columns) else GridCells.Adaptive(browser.size.dp),
                    if (fit) Modifier.width((layout.width * layout.columns).dp).fillMaxHeight() else Modifier.fillMaxSize(),
                    state = state, userScrollEnabled = !fit || layout.scrolls,
                ) {
                    items(shown.size, key = { shown.frameAt(it) }) { index ->
                        val frame = shown.frameAt(index)
                        val size = if (fit) Modifier.size(layout.width.dp, layout.height.dp) else Modifier.aspectRatio(1.5f)
                        val tile = if (fit) Modifier.fillMaxSize() else Modifier
                        Box(size) {
                            if (captions && project != null) {
                                val wb = remember(project, controls, frame) { whiteBalanceAt(project, controls, frame) }
                                browser.Tile(frame, tile.tileClicks(browser, frame), edge,
                                    lines = listOf({ TemperatureCaption(wb) }, { TintCaption(wb, " ") }), stackBelow = STACK_BELOW)
                            } else {
                                browser.Tile(frame, tile.fillMaxSize().tileClicks(browser, frame), edge)
                            }
                        }
                    }
                }
            }
            if (shown.size == 0) NoKeyframes(browser, Modifier.fillMaxSize())
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Label("Thumbnail size")
            Slider(browser.size, { browser.size = it; browser.setFit(filter, false) }, Modifier.padding(start = 12.dp).width(160.dp),
                valueRange = 112f..280f, onValueChangeFinished = { browser.focus.requestFocus() })
            Box(Modifier.padding(start = 12.dp)
                .background(if (fit) KeylapseColors.Selected else KeylapseColors.Panel, RoundedCornerShape(4.dp))
                .clickable(role = Role.Button) { browser.setFit(filter, true); browser.focus.requestFocus() }
                .padding(horizontal = 12.dp, vertical = 4.dp)) { Label("Fit", dim = !fit) }
        }
    }
}
