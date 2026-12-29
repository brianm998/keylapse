package io.github.brianm998.keylapse.app.ui.keyframes

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import io.github.brianm998.keylapse.app.state.keyframeFrames
import io.github.brianm998.keylapse.app.theme.KeylapseColors
import io.github.brianm998.keylapse.app.thumbs.FrameBrowser
import io.github.brianm998.keylapse.app.thumbs.Mark
import io.github.brianm998.keylapse.app.thumbs.Tile
import io.github.brianm998.keylapse.app.thumbs.tileClicks
import io.github.brianm998.keylapse.app.ui.right.ControlsModel
import io.github.brianm998.keylapse.app.ui.right.format
import io.github.brianm998.keylapse.app.ui.shell.Label
import io.github.brianm998.keylapse.app.ui.strip.ShownFrames
import io.github.brianm998.keylapse.core.KeyframeLayer
import io.github.brianm998.keylapse.core.SettingValue
import io.github.brianm998.keylapse.core.SettingsLayers
import io.github.brianm998.keylapse.core.resolveFrame
import io.github.brianm998.keylapse.engine.ControlSpec
import io.github.brianm998.keylapse.engine.SharedControl
import io.github.brianm998.keylapse.project.Project
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.min

/** Narrowest a photo gets, in dp. Below this the view scrolls instead. */
internal const val MIN_PHOTO_WIDTH = 220f

/** How the photos sit in the window: [columns] across, each [width] by [height] (same units as the input). */
internal data class KeyframesLayout(val columns: Int, val width: Float, val height: Float, val scrolls: Boolean) {
    fun rows(count: Int) = if (count == 0) 0 else (count + columns - 1) / columns
}

/**
 * Photos of aspect ratio [aspect] (width / height), [count] of them in an area of [width] by [height]: the
 * largest size at which all fit without scrolling. If that is narrower than [minWidth], photos are at least
 * [minWidth] wide and [scrolls] is set when the rows are taller than the area.
 */
internal fun keyframesLayout(count: Int, aspect: Float, width: Float, height: Float, minWidth: Float): KeyframesLayout {
    val ratio = if (aspect.isFinite() && aspect > 0f) aspect else 1.5f
    if (count <= 0 || width <= 0f || height <= 0f) {
        val w = maxOf(minWidth, 1f)
        return KeyframesLayout(1, w, w / ratio, false)
    }
    var best = 1
    var bestWidth = 0f
    for (columns in 1..count) {
        val rows = ceil(count / columns.toDouble()).toInt()
        val w = min(width / columns, height / rows * ratio)
        if (w > bestWidth + 1e-4f) { best = columns; bestWidth = w }
    }
    if (bestWidth >= minWidth) return KeyframesLayout(best, bestWidth, bestWidth / ratio, false)
    val columns = maxOf(1, floor(width / minWidth).toInt())
    val w = min(width / columns, width)
    val rows = ceil(count / columns.toDouble()).toInt()
    return KeyframesLayout(columns, w, w / ratio, rows * (w / ratio) > height + 0.5f)
}

private fun ids(controls: List<ControlSpec>, vararg shared: SharedControl) =
    controls.filter { it.shared in shared }.map { it.cliName }.toSet()

/** Sorted frames that have a temperature or tint keyframe. The two are found by their shared control, never by name. */
internal fun whiteBalanceFrames(layer: KeyframeLayer, controls: List<ControlSpec>): List<Int> {
    val wanted = ids(controls, SharedControl.TEMPERATURE, SharedControl.TINT)
    return layer.byControl.filterKeys { it in wanted }.values.flatMap { track -> track.frames.map { it.frame } }.distinct().sorted()
}

/** The frames the Keyframes view shows: temperature and tint keyframes only, or every keyframe. */
internal fun keyframesShown(project: Project, controls: List<ControlSpec>, all: Boolean): ShownFrames {
    val frames = if (all) keyframeFrames(project.keyframes) else whiteBalanceFrames(project.keyframes, controls)
    return ShownFrames.of(frames, project.frames.size)
}

/** Temperature and tint at one frame as the resolver gives them, and whether a keyframe sits on this frame. */
internal data class WhiteBalance(
    val temperature: Double?,
    val tint: Double?,
    val temperatureKeyframe: Boolean,
    val tintKeyframe: Boolean,
)

internal fun whiteBalanceAt(project: Project, controls: List<ControlSpec>, frame: Int): WhiteBalance {
    val temperature = controls.firstOrNull { it.shared == SharedControl.TEMPERATURE }
    val tint = controls.firstOrNull { it.shared == SharedControl.TINT }
    val specs = listOfNotNull(temperature, tint)
    val resolved = resolveFrame(
        SettingsLayers(project.base, project.keyframes, deflicker = project.deflicker),
        frame,
        specs.map { ControlsModel.key(it) },
        specs.associate { it.cliName to (it.min..it.max) },
    )
    fun value(spec: ControlSpec?) = spec?.let { (resolved.values[it.cliName] as? SettingValue.Numeric)?.value }
    fun keyed(spec: ControlSpec?) = spec != null &&
        project.keyframes.byControl[spec.cliName]?.frames.orEmpty().any { it.frame == frame }
    return WhiteBalance(value(temperature), value(tint), keyed(temperature), keyed(tint))
}

@Composable
internal fun KeyframesView(browser: FrameBrowser, controls: List<ControlSpec>) {
    val sequence = browser.app.sequence.collectAsState().value
    val project = sequence?.project
    val all = browser.overviewAll
    val shown = remember(project?.keyframes, project?.frames?.size, controls, all) {
        if (project == null) ShownFrames.of(emptyList(), 0) else keyframesShown(project, controls, all)
    }
    val anyKeyframes = project != null && keyframeFrames(project.keyframes).isNotEmpty()
    val state = rememberLazyGridState()
    var columnsNow by remember { mutableIntStateOf(1) }
    SideEffect { browser.overviewShown = shown; browser.overviewColumns = columnsNow }
    DisposableEffect(browser) { onDispose { browser.overviewShown = null; browser.overview = emptySet(); browser.overviewColumns = 1 } }
    LaunchedEffect(state, browser, shown) {
        snapshotFlow { state.layoutInfo.visibleItemsInfo.filter { it.index < shown.size }.map { shown.frameAt(it.index) }.toSet() }
            .collect { browser.overview = it }
    }
    val current = browser.current
    LaunchedEffect(current, shown, columnsNow) {
        val target = shown.nearestPosition(current)
        if (target < 0) return@LaunchedEffect
        val info = state.layoutInfo
        val item = info.visibleItemsInfo.find { it.index == target }
        if (item == null || item.offset.y < 0 || item.offset.y + item.size.height > info.viewportEndOffset) {
            state.requestScrollToItem(target)
        }
    }
    Column(Modifier.fillMaxSize().background(KeylapseColors.Graph)) {
        Row(Modifier.fillMaxWidth().padding(6.dp), verticalAlignment = Alignment.CenterVertically) {
            Switch("White balance", !all) { browser.overviewAll = false; browser.focus.requestFocus() }
            Spacer(Modifier.width(4.dp))
            Switch("All keyframes", all) { browser.overviewAll = true; browser.focus.requestFocus() }
        }
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
            if (shown.size == 0) {
                Empty(browser, anyKeyframes && !all)
                return@BoxWithConstraints
            }
            val aspect = project?.preview?.let { it.width.toFloat() / it.height } ?: 1.5f
            val layout = keyframesLayout(shown.size, aspect, maxWidth.value, maxHeight.value, MIN_PHOTO_WIDTH)
            SideEffect { columnsNow = layout.columns }
            val density = LocalDensity.current.density
            val edge = (maxOf(layout.width, layout.height) * density).toInt()
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
                LazyVerticalGrid(
                    GridCells.Fixed(layout.columns), Modifier.width((layout.width * layout.columns).dp).fillMaxHeight(),
                    state = state, userScrollEnabled = layout.scrolls,
                ) {
                    items(shown.size, key = { shown.frameAt(it) }) { index ->
                        val frame = shown.frameAt(index)
                        Box(Modifier.size(layout.width.dp, layout.height.dp)) {
                            browser.Tile(frame, Modifier.fillMaxSize().tileClicks(browser, frame), edge, caption = {
                                if (project != null) WhiteBalanceCaption(whiteBalanceAt(project, controls, frame))
                            })
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun RowScope.WhiteBalanceCaption(wb: WhiteBalance) {
    TemperatureCaption(wb)
    TintCaption(wb, "  ")
}

@Composable
internal fun RowScope.TemperatureCaption(wb: WhiteBalance) {
    wb.temperature?.let {
        Label("T ${format(it)}", dim = false)
        if (wb.temperatureKeyframe) Mark("◆", KeylapseColors.Keyframe)
    }
}

@Composable
internal fun RowScope.TintCaption(wb: WhiteBalance, gap: String = "") {
    wb.tint?.let {
        Label("${gap}Tint ${format(it)}", dim = false)
        if (wb.tintKeyframe) Mark("◆", KeylapseColors.Keyframe)
    }
}

@Composable
private fun Switch(text: String, selected: Boolean, onClick: () -> Unit) {
    Box(Modifier.background(if (selected) KeylapseColors.Selected else KeylapseColors.Panel, RoundedCornerShape(4.dp))
        .clickable(role = Role.Tab, onClick = onClick).padding(horizontal = 12.dp, vertical = 4.dp)) {
        Label(text, dim = !selected)
    }
}

@Composable
private fun Empty(browser: FrameBrowser, otherKeyframes: Boolean) {
    Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
        Label(if (otherKeyframes) "No temperature or tint keyframes" else "No keyframes yet", dim = false)
        Spacer(Modifier.height(4.dp))
        Label("Move the Temperature or Tint slider on a frame to add a keyframe there.")
        if (otherKeyframes) {
            Spacer(Modifier.height(8.dp))
            Button({ browser.overviewAll = true; browser.focus.requestFocus() }) { Text("Show all keyframes") }
        }
    }
}
