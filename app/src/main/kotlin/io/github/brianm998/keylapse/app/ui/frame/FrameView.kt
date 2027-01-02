package io.github.brianm998.keylapse.app.ui.frame

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.brianm998.keylapse.app.playback.Picture
import io.github.brianm998.keylapse.app.theme.KeylapseColors
import io.github.brianm998.keylapse.app.ui.shell.Label

internal class Zoom {
    var scale by mutableFloatStateOf(1f)
        private set
    var offset by mutableStateOf(Offset.Zero)
        private set

    fun set(value: Float) {
        val next = value.coerceIn(1f, 16f)
        offset *= next / scale
        scale = next
        pan(Offset.Zero)
    }

    // Fractions of the fitted image keep the same point in view across resizes.
    fun pan(delta: Offset) {
        val bound = (scale - 1) / 2
        val target = offset + delta
        offset = Offset(target.x.coerceIn(-bound, bound), target.y.coerceIn(-bound, bound))
    }
}

@Composable
internal fun Action(label: String, selected: Boolean = false, role: Role = Role.Button, click: () -> Unit) {
    Box(Modifier.background(if (selected) KeylapseColors.Selected else KeylapseColors.Panel)
        .semantics { this.selected = selected }
        .clickable(role = role, onClick = click).padding(horizontal = 9.dp, vertical = 5.dp)) {
        Label(label, dim = false)
    }
}

@Composable
internal fun ZoomControls(zoom: Zoom) {
    Action("Fit", zoom.scale == 1f) { zoom.set(1f) }
    Action("−") { zoom.set(zoom.scale / 2) }
    Label(" ${zoom.scale.toInt()}× ")
    Action("+") { zoom.set(zoom.scale * 2) }
}

/** The button in the photo area's top right corner: pops the frame out, or (in the frame window) puts it back. */
internal const val POP_OUT_LABEL = "Open frame in its own window"
internal const val POP_IN_LABEL = "Close frame window"

/** Our own icon: a frame with an arrow leaving its top right corner (out), or pointing into it (in). */
@Composable
internal fun WindowIcon(detached: Boolean, modifier: Modifier = Modifier) {
    Canvas(modifier.size(16.dp)) {
        val w = size.width
        val stroke = Stroke(1.6.dp.toPx())
        val ink = KeylapseColors.Text
        drawRect(ink, Offset(w * 0.1f, w * 0.3f), Size(w * 0.6f, w * 0.6f), style = stroke)
        val tip = Offset(w * 0.9f, w * 0.1f)
        val tail = Offset(w * 0.5f, w * 0.5f)
        drawLine(ink, if (detached) tip else tail, if (detached) tail else tip, stroke.width)
        val a = if (detached) tail else tip
        val dx = if (detached) 1f else -1f
        drawLine(ink, a, Offset(a.x + dx * w * 0.25f, a.y), stroke.width)
        drawLine(ink, a, Offset(a.x, a.y - dx * w * 0.25f), stroke.width)
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun WindowButton(detached: Boolean, click: () -> Unit, modifier: Modifier = Modifier) {
    val label = if (detached) POP_IN_LABEL else POP_OUT_LABEL
    TooltipArea(
        tooltip = { Text(label, color = KeylapseColors.Text, fontSize = 12.sp, modifier = Modifier.background(KeylapseColors.Panel).padding(5.dp)) },
        modifier = modifier,
    ) {
        Box(Modifier.background(KeylapseColors.Panel)
            .semantics { contentDescription = label }
            .clickable(role = Role.Button, onClick = click).padding(6.dp)) {
            WindowIcon(detached)
        }
    }
}

/** The frame view; [detached] is true in the separate window, where the button closes the window. */
@Composable
internal fun FrameView(viewer: Viewer, detached: Boolean = false) {
    val current by viewer.app.currentFrame.collectAsState()
    val controller = viewer.app.deflicker
    val controls by controller.controls.collectAsState()
    Column {
        Preview(viewer.shown(current, viewer.deflickerOff), viewer.zoom, Modifier.weight(1f).fillMaxWidth(),
            windowButton = { if (detached) viewer.app.closeFrameWindow() else viewer.app.openFrameWindow() }.let { click ->
                { WindowButton(detached, click) }
            },
            overlay = if (controls.editing) {
                { ReferenceAreaOverlay(controls.options.reference, viewer.zoom.scale, controller::area) }
            } else null)
        if (controls.editing) Action("Done editing reference area") { controller.edit(false) }
        Row(Modifier.align(Alignment.CenterHorizontally), verticalAlignment = Alignment.CenterVertically) {
            ZoomControls(viewer.zoom)
        }
    }
}

/** The small mark on a draft picture whose full preview is coming. */
internal const val DRAFT_LABEL = "draft"

@Composable
internal fun Preview(picture: Picture, zoom: Zoom, modifier: Modifier, caption: String? = null, overlay: (@Composable () -> Unit)? = null,
                      windowButton: (@Composable () -> Unit)? = null) {
    Box(modifier.clipToBounds(), contentAlignment = Alignment.Center) {
        val live = picture.live
        val shown = picture.bitmap
        val aspect = picture.aspect ?: shown?.let { it.width.toFloat() / it.height }
        if (aspect != null && (shown != null || live != null)) {
            Box(Modifier.aspectRatio(aspect)
                .pointerInput(zoom, overlay != null) {
                    if (overlay != null) return@pointerInput
                    detectDragGestures { change, delta ->
                        change.consume()
                        zoom.pan(Offset(delta.x / size.width, delta.y / size.height))
                    }
                }.graphicsLayer {
                    scaleX = zoom.scale
                    scaleY = zoom.scale
                    translationX = zoom.offset.x * size.width
                    translationY = zoom.offset.y * size.height
                }) {
                if (live != null) {
                    androidx.compose.foundation.Canvas(Modifier.fillMaxSize()) {
                        drawIntoCanvas { live.paint(it.nativeCanvas, size.width, size.height) }
                    }
                } else if (shown != null) Image(shown, caption, Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
                overlay?.invoke()
            }
        }
        if (caption != null) Box(Modifier.align(Alignment.TopStart).padding(6.dp)
            .background(KeylapseColors.Canvas).padding(5.dp)) { Label(caption, false) }
        if (picture.draft && (picture.bitmap != null || picture.live != null)) Text(DRAFT_LABEL, color = KeylapseColors.Text, fontSize = 11.sp,
            modifier = Modifier.align(Alignment.TopCenter).padding(6.dp).background(KeylapseColors.Panel).padding(horizontal = 5.dp, vertical = 2.dp))
        if (windowButton != null) Box(Modifier.align(Alignment.TopEnd).padding(6.dp)) { windowButton() }
        // Below the button (16 dp icon + 12 dp padding + 6 dp margin) so the two never overlap.
        if (picture.boost != null) Text(picture.boost, color = KeylapseColors.Text, fontSize = 13.sp,
            modifier = Modifier.align(Alignment.TopEnd).padding(top = if (windowButton != null) 40.dp else 6.dp, start = 6.dp, end = 6.dp, bottom = 6.dp).background(KeylapseColors.Panel).padding(6.dp))
        if (picture.mark != null) Text(picture.mark, color = KeylapseColors.Text, fontSize = 13.sp,
            modifier = Modifier.align(Alignment.BottomCenter).padding(6.dp).background(KeylapseColors.Panel).padding(6.dp))
    }
}
