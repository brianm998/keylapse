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
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.unit.Constraints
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
    unreviewedState: State<Set<Int>> = mutableStateOf(emptySet()),
    keyframeListState: State<ShownFrames> = mutableStateOf(ShownFrames.of(emptyList(), sequence.frameCount)),
) {
    val current by currentState
    /** Boost is on and nothing plays: tiles show boosted pictures where they are ready. */
    val boostActive by boostState
    val selection by selectionState
    val keyframes by keyframeState

    /** Keyframe frames of the active engine that are not reviewed yet; the tile shows ◇ instead of ◆ for them. */
    val unreviewed by unreviewedState

    /** The frames the filmstrip and the grid list. Backed by state, so views follow the filter and the keyframes. */
    val shown by shownState

    /** The keyframe frames of the active engine whatever the filter is; the playback bar's `K/N` reads it. */
    val keyframeList by keyframeListState
    val count = sequence.frameCount
    val cache = ThumbnailCache()
    val focus = FocusRequester()
    var strip by mutableStateOf(emptySet<Int>())
    var grid by mutableStateOf(emptySet<Int>())

    /** Frames some dialog shows, so their previews are made too. */
    var extra by mutableStateOf(emptySet<Int>())

    /** Columns of the grid on screen; 0 when no grid is shown, and then Up and Down do nothing. A one-column grid has 1. */
    var columns = 0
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

    fun navigate(event: KeyEvent): Boolean = navigate(event, columns)

    /** [columns] is the row length Up and Down move by; 0 for the single-photo view, whatever grid the main window shows. */
    fun navigate(event: KeyEvent, columns: Int): Boolean {
        if (event.type != KeyEventType.KeyDown || event.isAltPressed) return false
        return move(event.key, event.isShiftPressed, event.isCtrlPressed || event.isMetaPressed, columns)
    }

    /** Moves the current frame to a neighbouring shown frame. Returns false for a key that is not a movement key. */
    fun move(key: Key, shift: Boolean, toggle: Boolean, columns: Int = this.columns): Boolean {
        // Without a grid Up and Down are handled but move nothing; false could let Compose move the keyboard focus.
        if (columns == 0 && (key == Key.DirectionUp || key == Key.DirectionDown)) return true
        val shown = shown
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

/** An open sequence compared by what the views are built from, not by its settings: a slider step is equal to the step before. */
internal class SequenceShape(val sequence: OpenSequence) {
    private val key = sequence.project.let { listOf(sequence.file, sequence.frameCount, it.sourceFolder, it.frames, it.preview) }
    override fun equals(other: Any?) = other is SequenceShape && other.key == key
    override fun hashCode() = key.hashCode()
}

/** The open sequence, replaced only when its file, frames or preview size change. Read the settings from [AppState.sequence]. */
@Composable
internal fun rememberShape(app: AppState): State<SequenceShape?> =
    app.sequence.collectAsState().let { open -> remember(app) { derivedStateOf(structuralEqualityPolicy()) { open.value?.let(::SequenceShape) } } }

/** The keyframe frames of the active engine, whatever the filter; a slider step leaves them equal and so does not invalidate readers. */
@Composable
internal fun rememberKeyframeList(app: AppState): State<ShownFrames> {
    val open = app.sequence.collectAsState()
    val sorted = remember(app) { derivedStateOf { open.value?.project?.keyframes?.let { keyframeFrames(it) }.orEmpty() } }
    val count = remember(app) { derivedStateOf { open.value?.frameCount ?: 0 } }
    return remember(app) { derivedStateOf(structuralEqualityPolicy()) { ShownFrames.of(sorted.value, count.value) } }
}

/** The frames shown by the current filter. The same list drives the filmstrip, the grid and the curves. */
@Composable
internal fun rememberShown(app: AppState): State<ShownFrames> {
    val filter = app.frameFilter.collectAsState()
    val open = app.sequence.collectAsState()
    // Keyframe frames and the count change rarely; a slider step leaves them equal and so does not invalidate readers.
    val sorted = remember(app) { derivedStateOf { open.value?.project?.keyframes?.let { keyframeFrames(it) }.orEmpty() } }
    val count = remember(app) { derivedStateOf { open.value?.frameCount ?: 0 } }
    return remember(app) {
        derivedStateOf(structuralEqualityPolicy()) {
            if (filter.value == FrameFilter.ALL) ShownFrames.all(count.value) else ShownFrames.of(sorted.value, count.value)
        }
    }
}

@Composable
internal fun rememberBrowser(
    app: AppState,
    queue: PreviewQueue? = null,
    metadata: Map<String, FrameInfo> = emptyMap(),
    boosted: PreviewQueue? = null,
    onViewport: ((Int?, Set<Int>) -> Unit)? = null,
): FrameBrowser? {
    val sequence = rememberShape(app).value?.sequence ?: return null
    if (sequence.frameCount == 0) return null
    val current = app.currentFrame.collectAsState()
    val selection = app.selection.collectAsState()
    val open = app.sequence.collectAsState()
    val keyframes = remember(app) { derivedStateOf { open.value?.project?.keyframes?.let { keyframeFrames(it).toSet() }.orEmpty() } }
    val unreviewed = remember(app) { derivedStateOf { open.value?.project?.unreviewed.orEmpty() } }
    val shown = rememberShown(app)
    val keyframeList = rememberKeyframeList(app)
    val boost = app.boost.collectAsState()
    val playback = app.playback.collectAsState()
    val boostActive = rememberUpdatedState(boostShown(boost.value, playback.value))
    val browser = remember(app, sequence.file, sequence.project.frames, metadata, queue, boosted) {
        FrameBrowser(app, sequence, queue, boosted, boostActive, onViewport ?: { c, v -> if (queue != null) queue.setViewport(c, v) },
            metadata, current, selection, keyframes, shown, unreviewed, keyframeList)
    }
    LaunchedEffect(browser) {
        // Not attached when only the frame window shows the frame.
        runCatching { browser.focus.requestFocus() }
        val queue = browser.queue ?: return@LaunchedEffect
        // Viewport changes acquire and release disk leases. Keep them off the UI thread.
        withContext(Dispatchers.IO) {
            try {
                snapshotFlow { current.value to (browser.strip + browser.grid + browser.extra) }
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
    /**
     * The Keyframes filter is on in the filmstrip or the grid: the caption reads `FRAME (K/N)`, the solid ◆ is
     * left out, and the marks move to a line above the number when they do not fit beside it.
     */
    keyframeLabel: Boolean = false,
) {
    val status = key(queue, frame) {
        queue?.let { remember { it.status(frame) }.collectAsState(it.statuses.value[frame]).value }
    }
    // A boosted picture replaces the normal one only once it is ready; until then the normal one stays.
    val boostStatus = key(boosted, frame, boostActive) {
        if (boostActive) boosted?.let { remember { it.status(frame) }.collectAsState(it.statuses.value[frame]).value } else null
    }
    val held = heldTilePicture(cache, queue, frame, edge, boostActive, status, boostStatus)
    val picture = held.picture
    val markStatus = held.markStatus
    val selected = frame in selection.frames
    val border = when {
        current == frame -> KeylapseColors.Text
        selected -> KeylapseColors.TextDim
        else -> KeylapseColors.Panel
    }
    Box(modifier.padding(2.dp).background(if (selected) KeylapseColors.Selected else KeylapseColors.Graph)
        .border(2.dp, border).padding(4.dp)) {
        if (picture != null) Image(picture, "Frame $frame", Modifier.fillMaxSize())
        val labelText = if (keyframeLabel && keyframeList.positionOf(frame) >= 0)
            keyframeCaption(frame, keyframeList.positionOf(frame) + 1, keyframeList.size) else frame.toString()
        @Composable fun Number() { Label(labelText, dim = !selected && frame != current) }
        @Composable fun RowScope.Marks(stackedLines: Boolean) {
            if (frame in unreviewed) Mark("◇", KeylapseColors.Keyframe)
            else if (!keyframeLabel && frame in keyframes) Mark("◆", KeylapseColors.Keyframe)
            if (frame in steps) Mark("▲", KeylapseColors.ExposureStep)
            if (held.boosted) Mark("Boost", KeylapseColors.Text)
            caption()
            if (!stackedLines) for (line in lines) line()
            when (markStatus) {
                PreviewStatus.Waiting, PreviewStatus.Rendering -> Mark("○", KeylapseColors.Pending)
                is PreviewStatus.Failed -> Mark("×", KeylapseColors.Failed)
                else -> Unit
            }
        }
        @Composable fun Content(stackedLines: Boolean, stackMarks: Boolean) {
            Column(Modifier.background(KeylapseColors.Canvas).padding(horizontal = 3.dp)) {
                if (stackedLines) for (line in lines) Row(verticalAlignment = Alignment.CenterVertically) { line() }
                if (stackMarks) {
                    Row(verticalAlignment = Alignment.CenterVertically) { Marks(stackedLines) }
                    Row(verticalAlignment = Alignment.CenterVertically) { Number() }
                } else {
                    Row(verticalAlignment = Alignment.CenterVertically) { Number(); Marks(stackedLines) }
                }
            }
        }
        @Composable fun Captions(stackedLines: Boolean) {
            if (!keyframeLabel) {
                Box(Modifier.align(Alignment.BottomStart)) { Content(stackedLines, false) }
                return
            }
            // Beside the number when it all fits the tile's width, otherwise the marks go on a line above it.
            SubcomposeLayout(Modifier.align(Alignment.BottomStart)) { constraints ->
                val side = subcompose("side") { Content(stackedLines, false) }.map { it.measure(Constraints()) }
                val sideWidth = side.maxOfOrNull { it.width } ?: 0
                val placeables = if (sideWidth <= constraints.maxWidth) side
                    else subcompose("stack") { Content(stackedLines, true) }.map { it.measure(Constraints()) }
                val width = placeables.maxOfOrNull { it.width } ?: 0
                val height = placeables.maxOfOrNull { it.height } ?: 0
                layout(width, height) { placeables.forEach { it.place(0, 0) } }
            }
        }
        if (lines.isEmpty()) Captions(false)
        else BoxWithConstraints(Modifier.fillMaxSize()) { Captions(maxWidth < stackBelow) }
    }
}

/** The filmstrip and grid caption with the Keyframes filter on: the frame, then its place among the keyframes. */
internal fun keyframeCaption(frame: Int, position: Int, count: Int): String = "$frame ($position/$count)"

/** What a tile shows: the picture, whether it is boosted, and the status its mark follows. */
internal class HeldTilePicture(val picture: ImageBitmap?, val boosted: Boolean, val markStatus: PreviewStatus?)

private class Loaded(val file: java.nio.file.Path, val edge: Int, val bitmap: ImageBitmap)

/**
 * The last loaded normal and boosted pictures of one tile, replaced only after the new file has loaded. They are
 * held per [queue] and [frame], so a reused tile never shows another frame's picture, and the boosted one is
 * forgotten when [boostActive] turns off. While Boost is active and the boosted picture is not the current one,
 * the mark follows the boosted picture's status, so a held picture is not taken for the current one.
 */
@Composable
internal fun heldTilePicture(
    cache: ThumbnailCache,
    queue: Any?,
    frame: Int,
    edge: Int,
    boostActive: Boolean,
    status: PreviewStatus?,
    boostStatus: PreviewStatus?,
): HeldTilePicture {
    val normalReady = status as? PreviewStatus.Ready
    val boostReady = if (boostActive) boostStatus as? PreviewStatus.Ready else null
    return key(queue, frame) {
        val normal = remember { mutableStateOf<Loaded?>(null) }
        val boost = key(boostActive) { remember { mutableStateOf<Loaded?>(null) } }
        LaunchedEffect(normalReady, edge) {
            if (normalReady != null) {
                val bitmap = if (edge > 0) cache.load(normalReady.file, edge) else cache.load(normalReady.file)
                if (bitmap != null) normal.value = Loaded(normalReady.file, edge, bitmap)
            }
        }
        LaunchedEffect(boostReady, edge, boostActive) {
            if (boostReady != null) {
                val bitmap = if (edge > 0) cache.load(boostReady.file, edge) else cache.load(boostReady.file)
                if (bitmap != null) boost.value = Loaded(boostReady.file, edge, bitmap)
            }
        }
        val shownBoost = if (boostActive) boost.value else null
        val shown = shownBoost ?: normal.value
        val markStatus = when {
            boostActive && boostStatus is PreviewStatus.Failed -> boostStatus
            boostActive && (boostStatus == PreviewStatus.Waiting || boostStatus == PreviewStatus.Rendering) -> boostStatus
            boostReady != null && (shownBoost?.file != boostReady.file || shownBoost.edge != edge) -> PreviewStatus.Waiting
            else -> status
        }
        HeldTilePicture(shown?.bitmap, shownBoost != null, markStatus)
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
