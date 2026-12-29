package io.github.brianm998.keylapse.app.thumbs

import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.isCtrlPressed
import androidx.compose.ui.input.pointer.isMetaPressed
import androidx.compose.ui.input.pointer.isShiftPressed
import androidx.compose.ui.input.pointer.pointerInput
import io.github.brianm998.keylapse.app.state.ViewMode
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Color
import androidx.compose.material3.Text
import io.github.brianm998.keylapse.app.state.Selection
import androidx.compose.ui.input.key.*
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.brianm998.keylapse.app.state.AppState
import io.github.brianm998.keylapse.app.state.FrameFilter
import io.github.brianm998.keylapse.app.state.keyframeFrames
import io.github.brianm998.keylapse.app.state.boostShown
import io.github.brianm998.keylapse.app.ui.strip.ShownFrames
import androidx.compose.material3.Button
import io.github.brianm998.keylapse.core.FrameInfo
import io.github.brianm998.keylapse.render.preview.PreviewQueue
import io.github.brianm998.keylapse.app.state.OpenSequence
import io.github.brianm998.keylapse.app.theme.KeylapseColors
import io.github.brianm998.keylapse.app.ui.shell.Label
import io.github.brianm998.keylapse.app.ui.strip.exposureStep
import io.github.brianm998.keylapse.render.preview.PreviewStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.withContext

internal class FrameBrowser(
    val app: AppState,
    sequence: OpenSequence,
    val queue: PreviewQueue?,
    /** Renders what Boost shows beside [queue], into the same cache; null when there is none. */
    val boosted: PreviewQueue?,
    boostState: State<Boolean>,
    val onViewport: (Int?, Set<Int>) -> Unit,
    metadata: Map<String, FrameInfo>,
    currentState: State<Int>,
    selectionState: State<Selection>,
    keyframeState: State<Set<Int>>,
    shownState: State<ShownFrames>,
) {
    val current by currentState
    /** Boost is on and nothing plays: tiles show boosted pictures where they are ready. */
    val boostActive by boostState
    val selection by selectionState
    val keyframes by keyframeState

    /** The frames the filmstrip and the grid list. Backed by state, so views follow the filter and the keyframes. */
    val shown by shownState
    val count = sequence.frameCount
    val cache = ThumbnailCache()
    val focus = FocusRequester()
    var strip by mutableStateOf(emptySet<Int>())
    var grid by mutableStateOf(emptySet<Int>())

    /** Frames some dialog shows, so their previews are made too. */
    var extra by mutableStateOf(emptySet<Int>())
    var columns = 1
    /** The frames the Keyframes view shows now, for the preview queues and for the arrow keys; null when it is closed. */
    var overview by mutableStateOf(emptySet<Int>())
    var overviewShown: ShownFrames? = null
    var overviewColumns = 1
    /** The Keyframes view lists every keyframe instead of only temperature and tint. Not saved. */
    var overviewAll by mutableStateOf(false)
    var size by mutableFloatStateOf(152f)
    private val fitOverrides = mutableStateMapOf<FrameFilter, Boolean>()

    /** The grid fits every shown frame in its area. Per filter, on for Keyframes and off for All frames. Not saved. */
    fun fit(filter: FrameFilter): Boolean = fitOverrides[filter] ?: (filter == FrameFilter.KEYFRAMES)

    fun setFit(filter: FrameFilter, on: Boolean) { fitOverrides[filter] = on }
    val steps = buildSet {
        if (metadata.isNotEmpty()) {
            val frames = sequence.project.frames
            for (i in 1 until count) {
                if (exposureStep(metadata[frames[i - 1].name], metadata[frames[i].name])) add(i + 1)
            }
        }
    }

    fun navigate(event: KeyEvent): Boolean {
        if (event.type != KeyEventType.KeyDown || event.isAltPressed) return false
        return move(event.key, event.isShiftPressed, event.isCtrlPressed || event.isMetaPressed)
    }

    /** Moves the current frame to a neighbouring shown frame. Returns false for a key that is not a movement key. */
    fun move(key: Key, shift: Boolean, toggle: Boolean): Boolean {
        val overviewShown = overviewShown
        val shown = overviewShown ?: shown
        val columns = if (overviewShown != null) overviewColumns else columns
        val current = app.currentFrame.value
        val last = shown.size - 1
        val at = shown.positionOf(current)
        // A hidden current frame steps to the nearest shown frame on the side asked for.
        val before = shown.lowerBound(current) - 1
        val nearest = shown.nearestPosition(current)
        val position = when (key) {
            Key.DirectionLeft -> if (at >= 0) at - 1 else before
            Key.DirectionRight -> if (at >= 0) at + 1 else before + 1
            Key.DirectionUp -> (if (at >= 0) at else nearest) - columns
            Key.DirectionDown -> (if (at >= 0) at else nearest) + columns
            Key.MoveHome -> 0
            Key.MoveEnd -> last
            else -> return false
        }
        if (last < 0) return true
        app.selectFrame(shown.frameAt(position.coerceIn(0, last)), shift, toggle)
        return true
    }
}

/** The frames shown by the current filter. The same list drives the filmstrip, the grid and the curves. */
@Composable
internal fun rememberShown(app: AppState): State<ShownFrames> {
    val sequence = app.sequence.collectAsState().value
    val filter = app.frameFilter.collectAsState().value
    val keys = sequence?.project?.keyframes
    val count = sequence?.frameCount ?: 0
    val sorted = remember(keys) { keys?.let { keyframeFrames(it) }.orEmpty() }
    return rememberUpdatedState(remember(sorted, filter, count) {
        if (filter == FrameFilter.ALL) ShownFrames.all(count) else ShownFrames.of(sorted, count)
    })
}

@Composable
internal fun rememberBrowser(
    app: AppState,
    queue: PreviewQueue? = null,
    metadata: Map<String, FrameInfo> = emptyMap(),
    boosted: PreviewQueue? = null,
    onViewport: ((Int?, Set<Int>) -> Unit)? = null,
): FrameBrowser? {
    val sequence = app.sequence.collectAsState().value ?: return null
    if (sequence.frameCount == 0) return null
    val current = app.currentFrame.collectAsState()
    val selection = app.selection.collectAsState()
    val keys = sequence.project.keyframes
    val keyframes = rememberUpdatedState(remember(keys) { keyframeFrames(keys).toSet() })
    val shown = rememberShown(app)
    val boost = app.boost.collectAsState()
    val playback = app.playback.collectAsState()
    val boostActive = rememberUpdatedState(boostShown(boost.value, playback.value))
    val browser = remember(app, sequence.file, sequence.project.frames, metadata, queue, boosted) {
        FrameBrowser(app, sequence, queue, boosted, boostActive, onViewport ?: { c, v -> if (queue != null) queue.setViewport(c, v) },
            metadata, current, selection, keyframes, shown)
    }
    LaunchedEffect(browser) {
        browser.focus.requestFocus()
        val queue = browser.queue ?: return@LaunchedEffect
        // Viewport changes acquire and release disk leases. Keep them off the UI thread.
        withContext(Dispatchers.IO) {
            try {
                snapshotFlow { current.value to (browser.strip + browser.grid + browser.overview + browser.extra) }
                    .conflate().collect { (frame, visible) -> browser.onViewport(frame, visible) }
            } finally {
                browser.onViewport(null, emptySet())
            }
        }
    }
    return browser
}

@Composable
internal fun FrameBrowser.Tile(
    frame: Int,
    modifier: Modifier,
    /** Long side in pixels the picture should have; the default is the strip's and the grid's thumbnail. */
    edge: Int = 0,
    /** More captions after the frame number and marks, for views that say more about a frame. */
    caption: @Composable RowScope.() -> Unit = {},
    /**
     * Captions that each get a line of their own above the frame number when the tile is narrower than
     * [stackBelow]; wider tiles show them beside the frame number, after [caption].
     */
    lines: List<@Composable RowScope.() -> Unit> = emptyList(),
    stackBelow: Dp = 0.dp,
) {
    val status = key(queue, frame) {
        queue?.let { remember { it.status(frame) }.collectAsState(it.statuses.value[frame]).value }
    }
    // A boosted picture replaces the normal one only once it is ready; until then the normal one stays.
    val boostStatus = key(boosted, frame, boostActive) {
        if (boostActive) boosted?.let { remember { it.status(frame) }.collectAsState(it.statuses.value[frame]).value } else null
    }
    val boostReady = boostStatus as? PreviewStatus.Ready
    val ready = boostReady ?: status as? PreviewStatus.Ready
    val picture = key(ready, edge) {
        produceState<ImageBitmap?>(null) {
            if (ready != null) value = if (edge > 0) cache.load(ready.file, edge) else cache.load(ready.file)
        }.value
    }
    val selected = frame in selection.frames
    val border = when {
        current == frame -> KeylapseColors.Text
        selected -> KeylapseColors.TextDim
        else -> KeylapseColors.Panel
    }
    Box(modifier.padding(2.dp).background(if (selected) KeylapseColors.Selected else KeylapseColors.Graph)
        .border(2.dp, border).padding(4.dp)) {
        if (picture != null) Image(picture, "Frame $frame", Modifier.fillMaxSize())
        @Composable fun Captions(stacked: Boolean) {
            Column(Modifier.align(Alignment.BottomStart).background(KeylapseColors.Canvas).padding(horizontal = 3.dp)) {
                if (stacked) for (line in lines) Row(verticalAlignment = Alignment.CenterVertically) { line() }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Label(frame.toString(), dim = !selected && frame != current)
                    if (frame in keyframes) Mark("◆", KeylapseColors.Keyframe)
                    if (frame in steps) Mark("▲", KeylapseColors.ExposureStep)
                    if (boostReady != null && picture != null) Mark("Boost", KeylapseColors.Text)
                    caption()
                    if (!stacked) for (line in lines) line()
                    when (status) {
                        PreviewStatus.Waiting, PreviewStatus.Rendering -> Mark("○", KeylapseColors.Pending)
                        is PreviewStatus.Failed -> Mark("×", KeylapseColors.Failed)
                        else -> Unit
                    }
                }
            }
        }
        if (lines.isEmpty()) Captions(false)
        else BoxWithConstraints(Modifier.fillMaxSize()) { Captions(maxWidth < stackBelow) }
    }
}

/** Click selects (with Shift and Ctrl or Command as elsewhere); a second click soon after opens the frame in Frame view. */
internal fun Modifier.tileClicks(browser: FrameBrowser, frame: Int): Modifier = pointerInput(browser, frame) {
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
            browser.app.selectFrame(frame, modifiers.isShiftPressed, modifiers.isCtrlPressed || modifiers.isMetaPressed)
        }
        previous = up
    }
}

@Composable
internal fun Mark(symbol: String, color: Color) {
    Text(symbol, color = color, maxLines = 1, modifier = Modifier.padding(start = 3.dp))
}

/** What the filmstrip and the grid say when the keyframe filter is on and nothing has a keyframe. */
@Composable
internal fun NoKeyframes(browser: FrameBrowser, modifier: Modifier = Modifier) {
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
        Label("No keyframes yet", dim = false)
        Spacer(Modifier.height(6.dp))
        Button({ browser.app.setFrameFilter(FrameFilter.ALL); browser.focus.requestFocus() }) { Text("Show all frames") }
    }
}
