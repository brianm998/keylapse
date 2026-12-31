package io.github.brianm998.keylapse.app.ui.right

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Slider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp
import io.github.brianm998.keylapse.app.theme.KeylapseColors

private val TrackHeight = 4.dp
private val ThumbWidth = 9.dp
private val ThumbHeight = 16.dp
private const val TICKS = 10

/**
 * The slider used everywhere in the interface: a thin recessed track with a dark edge and faint ticks,
 * and a small upright grip. The pointer target is much taller than the drawn track.
 * [trackBrush] fills the track; the default is neutral.
 */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
fun KeylapseSlider(
    value: Float,
    onValueChange: (Float) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    valueRange: ClosedFloatingPointRange<Float> = 0f..1f,
    onValueChangeFinished: (() -> Unit)? = null,
    trackBrush: Brush = SolidColor(KeylapseColors.SliderTrack),
) {
    val source = remember { MutableInteractionSource() }
    val hovered by source.collectIsHoveredAsState()
    val dragged by source.collectIsDraggedAsState()
    Slider(
        value = value,
        onValueChange = onValueChange,
        modifier = modifier,
        enabled = enabled,
        valueRange = valueRange,
        onValueChangeFinished = onValueChangeFinished,
        interactionSource = source,
        thumb = {
            val fill = when {
                !enabled -> KeylapseColors.SliderThumbDisabled
                dragged -> KeylapseColors.SliderThumbDragged
                hovered -> KeylapseColors.SliderThumbHover
                else -> KeylapseColors.SliderThumb
            }
            Canvas(Modifier.size(ThumbWidth, ThumbHeight)) {
                val radius = CornerRadius(2.5.dp.toPx())
                drawRoundRect(fill, size = size, cornerRadius = radius)
                drawRoundRect(
                    KeylapseColors.SliderThumbOutline, size = size, cornerRadius = radius,
                    style = Stroke(1.dp.toPx()),
                )
                // A short groove down the middle, so it reads as a grip.
                drawLine(
                    KeylapseColors.SliderThumbOutline.copy(alpha = if (enabled) 0.6f else 0.3f),
                    Offset(size.width / 2, size.height * 0.3f), Offset(size.width / 2, size.height * 0.7f),
                    strokeWidth = 1.dp.toPx(),
                )
            }
        },
        track = {
            Box(Modifier.fillMaxWidth().height(ThumbHeight), contentAlignment = Alignment.Center) {
                Canvas(Modifier.fillMaxWidth().height(ThumbHeight)) {
                    val trackHeight = TrackHeight.toPx()
                    val top = (size.height - trackHeight) / 2
                    val radius = CornerRadius(trackHeight / 2)
                    val tickColor = if (enabled) KeylapseColors.SliderTick else KeylapseColors.SliderTick.copy(alpha = 0.5f)
                    // Ticks sit inside the thumb's travel, so they line up with the values.
                    val inset = ThumbWidth.toPx() / 2
                    for (i in 0..TICKS) {
                        val x = inset + (size.width - 2 * inset) * i / TICKS
                        drawLine(tickColor, Offset(x, top + trackHeight + 2.dp.toPx()), Offset(x, top + trackHeight + 4.dp.toPx()), 1f)
                    }
                    drawRoundRect(trackBrush, Offset(0f, top), Size(size.width, trackHeight), radius, alpha = if (enabled) 1f else 0.5f)
                    drawRoundRect(
                        KeylapseColors.SliderTrackEdge, Offset(0f, top), Size(size.width, trackHeight), radius,
                        style = Stroke(1.dp.toPx()),
                    )
                }
            }
        },
    )
}
