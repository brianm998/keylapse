package io.github.brianm998.keylapse.app.ui

import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.graphics.toPixelMap
import io.github.brianm998.keylapse.app.theme.KeylapseColors
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.unit.Density
import io.github.brianm998.keylapse.app.state.AppState
import io.github.brianm998.keylapse.app.state.FrameFilter
import io.github.brianm998.keylapse.app.theme.KeylapseTheme
import io.github.brianm998.keylapse.app.thumbs.rememberBrowser
import io.github.brianm998.keylapse.app.ui.shell.Playback
import io.github.brianm998.keylapse.core.*
import io.github.brianm998.keylapse.project.*
import kotlinx.coroutines.test.runTest
import kotlin.test.*

@OptIn(ExperimentalComposeUiApi::class, androidx.compose.ui.InternalComposeUiApi::class)
class PlaybackBarTest {
    @Test
    fun selectorStaysVisibleAndClickableAtTheMinimumWindowWidth() = runTest {
        val app = AppState(backgroundScope)
        app.open(java.nio.file.Files.createTempDirectory("pb").resolve("t.keylapse"),
            Project("/photos/seq", (1..30).map { FrameRecord("f$it.ARW", 0, 0) }, EngineRef("fake", "1")))
        val scene = ImageComposeScene(640, 34, Density(1f)) {
            KeylapseTheme {
                rememberBrowser(app)?.let { browser ->
                    Box(Modifier.focusRequester(browser.focus).focusable()) { Playback(null, browser) }
                }
            }
        }
        try {
            // The x range of the selected (filled) choice, found from the pixels of a row above the text.
            fun selectedSpan(): IntRange {
                val image = scene.render()
                val map = image.toComposeImageBitmap().toPixelMap()
                image.close()
                val xs = (0 until 640).filter { map[it, 7] == KeylapseColors.Selected }
                assertTrue(xs.size > 20, "no selected choice drawn")
                // The control's 1 px border has the same colour; take the long run, which is the filled choice.
                val runs = xs.fold(mutableListOf<IntRange>()) { acc, x ->
                    if (acc.isNotEmpty() && acc.last().last == x - 1) acc[acc.lastIndex] = acc.last().first..x else acc.add(x..x)
                    acc
                }
                return runs.maxBy { it.last - it.first }
            }
            fun click(x: Int) {
                scene.sendPointerEvent(PointerEventType.Move, Offset(x.toFloat(), 17f))
                repeat(2) { scene.render().close() }
                scene.sendPointerEvent(PointerEventType.Press, Offset(x.toFloat(), 17f))
                scene.sendPointerEvent(PointerEventType.Release, Offset(x.toFloat(), 17f))
                repeat(4) { scene.render().close() }
            }
            repeat(4) { scene.render().close() }
            assertEquals(FrameFilter.ALL, app.frameFilter.value)
            val all = selectedSpan()
            // Both choices fit inside the bar, inside its 14 dp padding.
            assertTrue(all.last < 640 - 14 - 40, "Keyframes does not fit: $all")
            click(all.last + 30)
            assertEquals(FrameFilter.KEYFRAMES, app.frameFilter.value)
            // The filled choice is now the right-hand one; the count appears to its left.
            val keyframes = selectedSpan()
            assertTrue(keyframes.first > all.last, "Keyframes is right of All frames: $all then $keyframes")
            assertTrue(keyframes.last <= 640 - 14)
            click(all.first + 30)
            assertEquals(FrameFilter.ALL, app.frameFilter.value)
        } finally {
            scene.close()
        }
    }
}
