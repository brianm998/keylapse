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
