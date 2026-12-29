package io.github.brianm998.keylapse.app.ui

import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.geometry.Offset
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
            KeylapseTheme { rememberBrowser(app)?.let { Playback(null, it) } }
        }
        try {
            fun draw() = repeat(4) { scene.render().close() }
            fun click(x: Float) {
                scene.sendPointerEvent(PointerEventType.Press, Offset(x, 17f))
                scene.sendPointerEvent(PointerEventType.Release, Offset(x, 17f))
                draw()
            }
            draw()
            assertEquals(FrameFilter.ALL, app.frameFilter.value)
            // Keyframes is the rightmost choice, just inside the 14 dp padding.
            click(640f - 14f - 20f)
            assertEquals(FrameFilter.KEYFRAMES, app.frameFilter.value)
            // The choices do not move when the count appears: All frames is left of it.
            click(640f - 14f - 90f - 25f)
            assertEquals(FrameFilter.ALL, app.frameFilter.value)
        } finally {
            scene.close()
        }
    }
}
