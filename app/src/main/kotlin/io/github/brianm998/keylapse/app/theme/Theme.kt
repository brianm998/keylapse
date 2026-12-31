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
    val TrackRed = Color(0xFFA85050)
    val TrackCyan = Color(0xFF4C9AA0)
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
