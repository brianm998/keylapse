package io.github.brianm998.keylapse.app.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

/** The neutral dark greys of the interface. This is the only place colours are defined. */
object KeylapseColors {
    val Background = Color(0xFF2B2B2B)
    val Panel = Color(0xFF333333)
    val Border = Color(0xFF1E1E1E)
    val Text = Color(0xFFD8D8D8)
    val TextDim = Color(0xFF9A9A9A)
    val Canvas = Color(0xFF1A1A1A)
    val Selected = Color(0xFF4A4A4A)
    val Keyframe = Color(0xFFFFCA60)
    val ExposureStep = Color(0xFF85D6FF)
    val Pending = Color(0xFFCDACFF)
    val Failed = Color(0xFFFF7777)
    val Graph = Color(0xFF242424)
    val SliderTrack = Color(0xFF181818)
    val SliderTrackEdge = Color(0xFF0E0E0E)
    val SliderTick = Color(0xFF5A5A5A)
    val SliderThumb = Color(0xFFC4C4C4)
    val SliderThumbHover = Color(0xFFE0E0E0)
    val SliderThumbDragged = Color(0xFFFFFFFF)
    val SliderThumbDisabled = Color(0xFF6A6A6A)
    val SliderThumbOutline = Color(0xFF111111)

    // Coloured slider tracks: muted, so the light grip stays easy to see on them.
    val TrackBlue = Color(0xFF3F6FA8)
    val TrackYellow = Color(0xFFB5A04A)
    val TrackGreen = Color(0xFF5E9460)
    val TrackMagenta = Color(0xFFA8509A)
    val TrackGrey = Color(0xFF6E6E6E)

    /**
     * The shared Vibrance and Saturation track: position along the track (0 to 1) and colour, read from a
     * reference screenshot. The grip hides 0.45 to 0.55, so the blend runs from 0.44 to 0.56.
     */
    val MulticolourStops: List<Pair<Float, Color>> = listOf(
        0.00f to Color(0xFF585858), 0.10f to Color(0xFF545C5D), 0.20f to Color(0xFF526264),
        0.30f to Color(0xFF5A6D64), 0.40f to Color(0xFF7A815C), 0.44f to Color(0xFF808659),
        0.56f to Color(0xFF58945D), 0.60f to Color(0xFF489466), 0.65f to Color(0xFF489485),
        0.70f to Color(0xFF4A8CA8), 0.75f to Color(0xFF4E6BAE), 0.80f to Color(0xFF593AAE),
        0.85f to Color(0xFF802E98), 0.90f to Color(0xFFB22E71), 0.95f to Color(0xFFB92E4F),
        1.00f to Color(0xFFB42F31),
    )
}

val KeylapseColorScheme = darkColorScheme(
    primary = KeylapseColors.Text,
    onPrimary = KeylapseColors.Background,
    background = KeylapseColors.Background,
    onBackground = KeylapseColors.Text,
    surface = KeylapseColors.Panel,
    onSurface = KeylapseColors.Text,
    outline = KeylapseColors.Border,
)

@Composable
fun KeylapseTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = KeylapseColorScheme, content = content)
}
