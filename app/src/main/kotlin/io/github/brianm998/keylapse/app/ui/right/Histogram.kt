package io.github.brianm998.keylapse.app.ui.right

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.brianm998.keylapse.app.theme.KeylapseColors
import io.github.brianm998.keylapse.app.ui.shell.Label
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** Counts of 8-bit values 0..255 for red, green, blue and luminance (Rec. 709 weights). */
class HistogramData(val red: IntArray, val green: IntArray, val blue: IntArray, val luminance: IntArray) {
    val peak: Int get() = maxOf(red.max(), green.max(), blue.max(), luminance.max())

    companion object {
        const val LABEL = "From the 8-bit preview"

        /** Counts [argb] pixels row by row; stops with a cancellation between rows, so an outdated one ends early. */
        suspend fun of(width: Int, height: Int, argb: IntArray): HistogramData {
            val r = IntArray(256)
            val g = IntArray(256)
            val b = IntArray(256)
            val y = IntArray(256)
            val context = currentCoroutineContext()
            for (row in 0 until height) {
                context.ensureActive()
                for (i in row * width until (row + 1) * width) {
                    val p = argb[i]
                    val rr = (p shr 16) and 0xFF
                    val gg = (p shr 8) and 0xFF
                    val bb = p and 0xFF
                    r[rr]++; g[gg]++; b[bb]++
                    y[((0.2126 * rr + 0.7152 * gg + 0.0722 * bb) + 0.5).toInt().coerceIn(0, 255)]++
                }
            }
            return HistogramData(r, g, b, y)
        }
    }
}

private suspend fun ImageBitmap.histogram(): HistogramData {
    val pixels = IntArray(width * height)
    readPixels(pixels)
    return HistogramData.of(width, height, pixels)
}

/** The histogram of [preview], worked out off the UI thread. A new preview cancels the calculation of the old one. */
@Composable
internal fun Histogram(preview: ImageBitmap?) {
    val data by produceState<HistogramData?>(null, preview) {
        value = null
        if (preview != null) value = withContext(Dispatchers.Default) { preview.histogram() }
    }
    Column(Modifier.fillMaxWidth()) {
        Canvas(
            Modifier.fillMaxWidth().height(90.dp).semantics {
                contentDescription = "Histogram of red, green, blue and luminance, from the 8-bit preview"
            },
        ) {
            drawRect(KeylapseColors.Graph)
            val d = data ?: return@Canvas
            val peak = d.peak.coerceAtLeast(1).toFloat()
            fun line(bins: IntArray, color: Color) {
                for (i in 0 until 255) {
                    drawLine(
                        color,
                        Offset(size.width * i / 255f, size.height * (1 - bins[i] / peak)),
                        Offset(size.width * (i + 1) / 255f, size.height * (1 - bins[i + 1] / peak)),
                        strokeWidth = 1.5f,
                    )
                }
            }
            line(d.red, Color(0xAAFF5555))
            line(d.green, Color(0xAA55DD55))
            line(d.blue, Color(0xAA6699FF))
            line(d.luminance, Color(0xCCEEEEEE))
        }
        Label(if (preview == null) "No preview yet" else HistogramData.LABEL)
    }
}
