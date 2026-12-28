package io.github.brianm998.keylapse.app.thumbs

import androidx.compose.foundation.Image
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
import androidx.compose.ui.unit.dp
import io.github.brianm998.keylapse.app.state.AppState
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
    metadata: Map<String, FrameInfo>,
    currentState: State<Int>,
    selectionState: State<Selection>,
    keyframeState: State<Set<Int>>,
) {
    val current by currentState
    val selection by selectionState
    val keyframes by keyframeState
    val count = sequence.frameCount
    val cache = ThumbnailCache()
    val focus = FocusRequester()
    var strip by mutableStateOf(emptySet<Int>())
    var grid by mutableStateOf(emptySet<Int>())
    var columns = 1
    var size by mutableFloatStateOf(152f)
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
        val current = app.currentFrame.value
        val target = when (event.key) {
            Key.DirectionLeft -> current - 1
            Key.DirectionRight -> current + 1
            Key.DirectionUp -> current - columns
            Key.DirectionDown -> current + columns
            Key.MoveHome -> 1
            Key.MoveEnd -> count
            else -> return false
        }
        app.selectFrame(target, event.isShiftPressed, event.isCtrlPressed || event.isMetaPressed)
        return true
    }
}

@Composable
internal fun rememberBrowser(
    app: AppState,
    queue: PreviewQueue? = null,
    metadata: Map<String, FrameInfo> = emptyMap(),
): FrameBrowser? {
    val sequence = app.sequence.collectAsState().value ?: return null
    if (sequence.frameCount == 0) return null
    val current = app.currentFrame.collectAsState()
    val selection = app.selection.collectAsState()
    val keys = sequence.project.keyframes
    val keyframes = rememberUpdatedState(remember(keys) {
        keys.byControl.values.flatMap { track -> track.frames.map { it.frame } }.toSet()
    })
    val browser = remember(app, sequence.file, sequence.project.frames, metadata, queue) {
        FrameBrowser(app, sequence, queue, metadata, current, selection, keyframes)
    }
    LaunchedEffect(browser) {
        browser.focus.requestFocus()
        val queue = browser.queue ?: return@LaunchedEffect
        // Viewport changes acquire and release disk leases. Keep them off the UI thread.
        withContext(Dispatchers.IO) {
            try {
                snapshotFlow { current.value to (browser.strip + browser.grid) }
                    .conflate().collect { (frame, visible) -> queue.setViewport(frame, visible) }
            } finally {
                queue.setViewport(null, emptySet())
            }
        }
    }
    return browser
}

@Composable
internal fun FrameBrowser.Tile(frame: Int, modifier: Modifier) {
    val status = key(queue, frame) {
        queue?.let { remember { it.status(frame) }.collectAsState(it.statuses.value[frame]).value }
    }
    val ready = status as? PreviewStatus.Ready
    val picture = key(ready) {
        produceState<ImageBitmap?>(null) {
            if (ready != null) value = cache.load(ready.file)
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
        Row(Modifier.align(Alignment.BottomStart).background(KeylapseColors.Canvas).padding(horizontal = 3.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Label(frame.toString(), dim = !selected && frame != current)
            if (frame in keyframes) Mark("◆", KeylapseColors.Keyframe)
            if (frame in steps) Mark("▲", KeylapseColors.ExposureStep)
            when (status) {
                PreviewStatus.Waiting, PreviewStatus.Rendering -> Mark("○", KeylapseColors.Pending)
                is PreviewStatus.Failed -> Mark("×", KeylapseColors.Failed)
                else -> Unit
            }
        }
    }
}

@Composable
private fun Mark(symbol: String, color: Color) {
    Text(symbol, color = color, maxLines = 1, modifier = Modifier.padding(start = 3.dp))
}
