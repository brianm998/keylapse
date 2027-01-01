package io.github.brianm998.keylapse.app

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.unit.Density
import io.github.brianm998.keylapse.app.playback.Picture
import io.github.brianm998.keylapse.app.theme.KeylapseTheme
import io.github.brianm998.keylapse.app.ui.frame.Preview
import io.github.brianm998.keylapse.app.ui.frame.WindowButton
import io.github.brianm998.keylapse.app.ui.frame.Zoom
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

/** Offscreen only; the real second window (focus, second display) is [UNTESTED]. */
class FrameWindowButtonTest {
    @OptIn(ExperimentalComposeUiApi::class)
    @Test
    fun theButtonSitsInTheTopRightAndIsClickable() {
        var clicks = 0
        val scene = ImageComposeScene(400, 300, Density(1f)) {
            KeylapseTheme { Preview(Picture(null, null, boost = "Boost"), Zoom(), Modifier.fillMaxSize(), windowButton = { WindowButton(false, { clicks++ }) }) }
        }
        try {
            scene.render().close()
            scene.sendPointerEvent(PointerEventType.Press, Offset(386f, 20f))
            scene.sendPointerEvent(PointerEventType.Release, Offset(386f, 20f))
            scene.render().close()
            assertEquals(1, clicks)
            // The Boost label is below the button: a click at the label does not reach it.
            scene.sendPointerEvent(PointerEventType.Press, Offset(386f, 55f))
            scene.sendPointerEvent(PointerEventType.Release, Offset(386f, 55f))
            assertEquals(1, clicks)
        } finally { scene.close() }
    }

    @Test
    fun theIconDiffersBetweenOutAndIn() {
        fun draw(detached: Boolean): List<Int> {
            val scene = ImageComposeScene(120, 60, Density(1f)) { KeylapseTheme { WindowButton(detached, {}) } }
            try {
                val image = scene.render()
                val bmp = org.jetbrains.skia.Bitmap.makeFromImage(image)
                return (0 until 40).flatMap { y -> (0 until 40).map { x -> bmp.getColor(x, y) } }
            } finally { scene.close() }
        }
        assertNotEquals(draw(false), draw(true))
    }
}
