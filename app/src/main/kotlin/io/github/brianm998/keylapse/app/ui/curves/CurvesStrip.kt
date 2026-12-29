package io.github.brianm998.keylapse.app.ui.curves

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.brianm998.keylapse.app.state.AppState
import io.github.brianm998.keylapse.app.theme.KeylapseColors
import io.github.brianm998.keylapse.app.thumbs.resolvedSettings
import io.github.brianm998.keylapse.app.thumbs.rememberShown
import io.github.brianm998.keylapse.core.FrameInfo
import io.github.brianm998.keylapse.engine.ControlSpec
import io.github.brianm998.keylapse.render.preview.PreviewQueue
import io.github.brianm998.keylapse.render.preview.PreviewStatus
import io.github.brianm998.keylapse.app.ui.strip.FrameAxis
import io.github.brianm998.keylapse.app.ui.strip.stripPitch
import io.github.brianm998.keylapse.core.deflicker.Luminance
import io.github.brianm998.keylapse.core.deflicker.RelativeArea
import io.github.brianm998.keylapse.render.deflicker.measurePreview
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.withContext

private val palette = listOf(
    Color(0xFFFFCA60), Color(0xFF85D6FF), Color(0xFFCDACFF), Color(0xFF8EE08E), Color(0xFFFF9D7A), Color(0xFFE6E6E6),
)
private val dashes = Dash.entries

internal fun Dash.effect(): PathEffect? = when (this) {
    Dash.SOLID -> null
    Dash.DASHED -> PathEffect.dashPathEffect(floatArrayOf(14f, 7f))
    Dash.DOTTED -> PathEffect.dashPathEffect(floatArrayOf(2f, 5f))
    Dash.DASH_DOT -> PathEffect.dashPathEffect(floatArrayOf(14f, 5f, 2f, 5f))
}

/** Curves over the frame axis of the thumbnail strip. [strip] is that strip's list state and [stripHeight] its height. */
@Composable
internal fun CurvesStrip(
    app: AppState,
    strip: LazyListState,
    stripHeight: Dp,
    height: Dp,
    metadata: Map<String, FrameInfo>,
    queue: PreviewQueue?,
    controls: List<ControlSpec>,
) {
    val sequence = app.sequence.collectAsState().value ?: return
    val current = app.currentFrame.collectAsState().value
    val project = sequence.project
    val count = sequence.frameCount
    val shown by rememberShown(app)
    val options = app.deflicker.controls.collectAsState().value.options
    val luminance = rememberLuminance(if (project.analysis == null) queue else null, options.reference,
        maxOf(project.preview.width, project.preview.height))
    val series = remember(project, controls, metadata, luminance, count, options.window) {
        val keyed = controls.filter { project.keyframes.byControl[it.cliName]?.frames?.isNotEmpty() == true }
        curveSeries(
            count,
            project.frames.map { metadata[it.name] },
            luminance.filterValues { it.isFinite() },
            project.resolvedSettings(keyed),
            keyed.associate { it.cliName to it.label },
            keyed.associate { c -> c.cliName to project.keyframes.byControl.getValue(c.cliName).frames.map { it.frame }.toSet() },
            project.analysis, options.window,
        )
    }
    val skipped = remember(project.analysis, luminance) {
        project.analysis?.skipped ?: luminance.filterValues { it.isNaN() }.keys
    }
    var off by remember { mutableStateOf(setOf<String>()) }
    val pitch = with(LocalDensity.current) { stripPitch(stripHeight).roundToPx() }
    Column(Modifier.fillMaxWidth().height(height).background(KeylapseColors.Graph)) {
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 6.dp, vertical = 2.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            if (skipped.isNotEmpty()) Text("× Skipped", color = palette[4], fontSize = 11.sp)
            series.forEachIndexed { i, s ->
                val on = s.id !in off
                Row(
                    Modifier.clickable { off = if (on) off + s.id else off - s.id },
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Canvas(Modifier.size(22.dp, 10.dp)) {
                        if (on) drawLine(palette[i % palette.size], Offset(0f, size.height / 2), Offset(size.width, size.height / 2),
                            2f, pathEffect = dashes[i % dashes.size].effect())
                        else drawRect(KeylapseColors.TextDim, style = Stroke(1f))
                    }
                    Text("${s.label} ${s.scaleText()}", fontSize = 11.sp, maxLines = 1,
                        color = if (on && s.hasData) KeylapseColors.Text else KeylapseColors.TextDim)
                }
            }
        }
        // The curves use the thumbnails' frames, so a click chooses the frame drawn there.
        val latest = rememberUpdatedState(shown)
        Canvas(Modifier.fillMaxWidth().weight(1f).pointerInput(app, pitch, count) {
            fun axis() = latest.value.takeIf { it.size > 0 }?.let {
                FrameAxis(strip.firstVisibleItemIndex + 1, strip.firstVisibleItemScrollOffset, pitch, it)
            }
            awaitEachGesture {
                val down = awaitFirstDown(pass = PointerEventPass.Initial)
                down.consume()
                axis()?.let { app.setCurrentFrame(it.frameAt(down.position.x)) }
                do {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    val change = event.changes.firstOrNull { it.id == down.id } ?: break
                    change.consume()
                    if (change.pressed) axis()?.let { app.setCurrentFrame(it.frameAt(change.position.x)) }
                } while (change.pressed)
            }
        }) {
            val axis = shown.takeIf { it.size > 0 }
                ?.let { FrameAxis(strip.firstVisibleItemIndex + 1, strip.firstVisibleItemScrollOffset, pitch, it) }
            drawCurves(series.filter { it.id !in off }, series, axis, current)
            if (axis != null) for (frame in skipped) {
                if (frame !in axis.shown) continue
                val center = Offset(axis.center(frame), size.height / 2)
                for (delta in listOf(Offset(5f, 5f), Offset(-5f, 5f))) {
                    drawLine(palette[4], center - delta, center + delta, 2f)
                }
            }
        }
    }
}

private fun DrawScope.drawCurves(shown: List<Series>, all: List<Series>, axis: FrameAxis?, current: Int) {
    val pad = 6f
    val h = size.height - 2 * pad
    for (g in 0..2) {
        val y = pad + h * g / 2f
        drawLine(Color(0x22FFFFFF), Offset(0f, y), Offset(size.width, y), 1f)
    }
    if (axis == null) return
    // The current frame is hidden by the filter: no line, rather than a line between thumbnails.
    val x = axis.center(current)
    if (!x.isNaN()) drawLine(KeylapseColors.Text, Offset(x, 0f), Offset(x, size.height), 1f)
    for (s in shown) {
        val i = all.indexOf(s)
        val color = palette[i % palette.size]
        fun y(v: Float) = pad + h * (1f - v)
        for (run in s.runs(axis, size.width)) {
            if (run.size == 1) drawCircle(color, 1.5f, Offset(run[0].x, y(run[0].y)))
            else drawPath(Path().apply {
                moveTo(run[0].x, y(run[0].y))
                for (p in run.drop(1)) lineTo(p.x, y(p.y))
            }, color, style = Stroke(2f, pathEffect = dashes[i % dashes.size].effect()))
        }
        for (frame in s.keyframes) {
            val v = s.unit(frame)
            val cx = axis.center(frame)
            if (!v.isNaN() && !cx.isNaN()) {
                val c = Offset(cx, y(v.toFloat()))
                drawCircle(KeylapseColors.Graph, 4.5f, c)
                drawCircle(color, 4.5f, c, style = Stroke(2f))
            }
        }
    }
}

/** Frame to log2 luminance for every frame whose preview is ready; computed off the UI thread. */
@Composable
private fun rememberLuminance(queue: PreviewQueue?, area: RelativeArea?, edge: Int): Map<Int, Double> {
    val state = remember(queue, area, edge) { mutableStateOf(emptyMap<Int, Double>()) }
    LaunchedEffect(queue, area, edge) {
        val known = HashMap<java.nio.file.Path, Double>()
        queue?.statuses?.collectLatest { statuses ->
            val next = withContext(Dispatchers.IO) {
                val out = HashMap<Int, Double>()
                for ((frame, status) in statuses) {
                    ensureActive()
                    val file = (status as? PreviewStatus.Ready)?.file ?: continue
                    out[frame] = known.getOrPut(file) {
                        try {
                            (measurePreview(file, edge, area) as? Luminance.Value)?.ev ?: Double.NaN
                        } catch (_: java.io.IOException) {
                            Double.NaN
                        }
                    }
                }
                out
            }
            if (next != state.value) state.value = next
        }
    }
    return state.value
}
