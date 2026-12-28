package io.github.brianm998.keylapse.app.ui.shell

import androidx.compose.foundation.focusable
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.onKeyEvent
import io.github.brianm998.keylapse.app.state.AppState
import io.github.brianm998.keylapse.app.thumbs.rememberBrowser
import io.github.brianm998.keylapse.app.ui.strip.ThumbnailStrip
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import io.github.brianm998.keylapse.app.state.ViewMode
import io.github.brianm998.keylapse.app.theme.KeylapseColors
import io.github.brianm998.keylapse.app.theme.KeylapseTheme
import java.awt.Cursor
import kotlin.math.roundToInt

// Shrink both neighbours towards their minima before temporarily folding either one.
internal fun PanelLayout.fit(first: Area, second: Area, space: Int): Pair<Int, Int> {
    fun preferred(area: Area) = if (area in hidden) 0 else sizes.getValue(area)
    val a = preferred(first)
    val b = preferred(second)
    val minA = minOf(a, first.range.first)
    val minB = minOf(b, second.range.first)
    if (space < minA + minB) {
        return if (minA > 0 && space >= minA) minOf(a, space) to 0
        else 0 to if (space >= minB) minOf(b, space) else 0
    }
    if (space >= a + b) return a to b
    val left = minA + (space - minA - minB) * (a - minA) / (a + b - minA - minB)
    return left to space - left
}

@Composable
fun Workspace(
    mode: ViewMode = ViewMode.FRAME,
    layout: PanelLayout = PanelLayout(),
    select: (ViewMode) -> Unit = {},
    app: AppState? = null,
    update: (PanelLayout) -> Unit = {},
) {
    KeylapseTheme {
        val browser = app?.let { rememberBrowser(it) }
        val navigation = if (browser == null) Modifier else Modifier.focusRequester(browser.focus)
            .onKeyEvent(browser::navigate).focusable()
        BoxWithConstraints(navigation.fillMaxSize().background(KeylapseColors.Background)) {
            val horizontal = maxWidth.value.toInt() - 320
            val vertical = maxHeight.value.toInt() - 40 - 34 - 180
            val (left, right) = layout.fit(Area.LEFT, Area.RIGHT, horizontal)
            val (curves, strip) = layout.fit(Area.CURVES, Area.STRIP, vertical)
            Column(Modifier.fillMaxSize()) {
                TopBar(mode, select, app?.sequence?.collectAsState()?.value?.file?.fileName?.toString())
                Row(Modifier.weight(1f).fillMaxWidth()) {
                    if (left > 0) {
                        LeftPanel((left - 6).dp, layout, update)
                        Handle(Area.LEFT, left, horizontal - right, layout, update)
                    }
                    Box(Modifier.weight(1f).fillMaxHeight().background(KeylapseColors.Canvas).padding(10.dp)) {
                        views.getValue(mode).Content(browser)
                    }
                    if (right > 0) {
                        Handle(Area.RIGHT, right, horizontal - left, layout, update)
                        RightPanel((right - 6).dp, layout, update)
                    }
                }
                Playback(browser)
                if (curves > 0) {
                    Handle(Area.CURVES, curves, vertical - strip, layout, update)
                    Curves((curves - 6).dp)
                }
                if (strip > 0) {
                    Handle(Area.STRIP, strip, vertical - curves, layout, update)
                    if (browser != null) ThumbnailStrip(browser, (strip - 6).dp)
                    else Spacer(Modifier.fillMaxWidth().height((strip - 6).dp).background(KeylapseColors.Panel))
                }
            }
        }
    }
}

@Composable
private fun Handle(area: Area, size: Int, limit: Int, layout: PanelLayout, update: (PanelLayout) -> Unit) {
    val side = area == Area.LEFT || area == Area.RIGHT
    val density = LocalDensity.current.density
    val cursor = if (side) Cursor.E_RESIZE_CURSOR else Cursor.N_RESIZE_CURSOR
    val bounds = if (side) Modifier.width(6.dp).fillMaxHeight() else Modifier.height(6.dp).fillMaxWidth()
    // Several pointer events can arrive before the next composition.
    var target by remember(area) { mutableFloatStateOf(size.toFloat()) }
    val drag = rememberDraggableState { delta ->
        val signed = if (area == Area.LEFT) delta else -delta
        target = (target + signed / density).coerceIn(
            area.range.first.toFloat(), minOf(limit, area.range.last).toFloat(),
        )
        update(layout.resize(area, target.roundToInt()))
    }
    Spacer(
        bounds.background(KeylapseColors.Border)
            .pointerHoverIcon(PointerIcon(Cursor.getPredefinedCursor(cursor)))
            .draggable(
                drag,
                if (side) Orientation.Horizontal else Orientation.Vertical,
                onDragStarted = { target = size.toFloat() },
            ),
    )
}
