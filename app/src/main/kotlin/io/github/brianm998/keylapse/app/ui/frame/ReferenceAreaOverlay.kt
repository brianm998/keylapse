package io.github.brianm998.keylapse.app.ui.frame

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import io.github.brianm998.keylapse.core.deflicker.RelativeArea
import kotlin.math.abs

private fun RelativeArea.rect(w: Float, h: Float) =
    Rect(left.toFloat() * w, top.toFloat() * h, right.toFloat() * w, bottom.toFloat() * h)

/** Resolve the drag against the rectangle at pointer down, even across recompositions. */
private fun dragArea(area: RelativeArea?, start: Offset, end: Offset, w: Float, h: Float, hit: Float): RelativeArea? {
    val r = area?.rect(w, h)
    fun edge(value: Float, low: Float, high: Float): Float? = when {
        abs(value - low) <= hit && abs(value - low) <= abs(value - high) -> high
        abs(value - high) <= hit -> low
        else -> null
    }
    val next = if (r == null || !r.inflate(hit).contains(start)) {
        Rect(start.x, start.y, end.x, end.y)
    } else {
        // Anchor each grabbed edge at its opposite edge. A drag inside moves both axes together.
        val x = edge(start.x, r.left, r.right)
        val y = edge(start.y, r.top, r.bottom)
        if (x == null && y == null) {
            r.translate(
                (end.x - start.x).coerceIn(-r.left, w - r.right),
                (end.y - start.y).coerceIn(-r.top, h - r.bottom),
            )
        } else {
            Rect(x ?: r.left, y ?: r.top, if (x == null) r.right else end.x, if (y == null) r.bottom else end.y)
        }
    }
    val left = minOf(next.left, next.right).coerceIn(0f, w)
    val top = minOf(next.top, next.bottom).coerceIn(0f, h)
    val right = maxOf(next.left, next.right).coerceIn(0f, w)
    val bottom = maxOf(next.top, next.bottom).coerceIn(0f, h)
    if (right - left < 1 || bottom - top < 1) return area
    return RelativeArea(left / w.toDouble(), top / h.toDouble(), right / w.toDouble(), bottom / h.toDouble())
}

@Composable
internal fun ReferenceAreaOverlay(area: RelativeArea?, scale: Float, update: (RelativeArea) -> Unit) {
    val current by rememberUpdatedState(area)
    Canvas(Modifier.fillMaxSize().pointerInput(scale) {
        awaitEachGesture {
            val down = awaitFirstDown()
            down.consume()
            val initial = current
            do {
                val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                change.consume()
                dragArea(initial, down.position, change.position, size.width.toFloat(), size.height.toFloat(),
                    9.dp.toPx() / scale)?.let(update)
            } while (change.pressed)
        }
    }) {
        val r = area?.rect(size.width, size.height) ?: return@Canvas
        val line = 1.dp.toPx() / scale
        drawRect(Color.Black, r.topLeft, r.size, style = Stroke(3 * line))
        drawRect(Color.White, r.topLeft, r.size, style = Stroke(line))
        for (point in listOf(r.topLeft, r.topRight, r.bottomLeft, r.bottomRight)) {
            drawCircle(Color.Black, 5 * line, point)
            drawCircle(Color.White, 4 * line, point)
        }
    }
}
