package io.github.brianm998.keylapse.app

import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.key.*
import androidx.compose.ui.unit.Density
import io.github.brianm998.keylapse.app.state.AppState
import io.github.brianm998.keylapse.project.*
import kotlinx.coroutines.test.runTest
import java.nio.file.Path
import io.github.brianm998.keylapse.app.state.ViewMode
import io.github.brianm998.keylapse.app.ui.shell.*
import io.github.brianm998.keylapse.app.theme.KeylapseColors
import java.awt.GraphicsEnvironment
import java.awt.HeadlessException
import java.awt.Frame
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class OffscreenRenderTest {
    @OptIn(ExperimentalComposeUiApi::class, androidx.compose.ui.InternalComposeUiApi::class)
    @Test
    fun workspaceScrubsNavigatesAndOpensGridFrame() = runTest {
        val app = AppState(backgroundScope)
        app.open(Path.of("test.keylapse"), Project("generated",
            (1..100).map { FrameRecord("$it.raw", 0, 0) }, EngineRef("fake", "1")))
        app.setViewMode(ViewMode.GRID)
        val scene = ImageComposeScene(1200, 800, Density(1f)) {
            Workspace(mode = ViewMode.GRID, app = app)
        }
        fun draw() = repeat(4) { scene.render().close() }
        fun press(key: Key) {
            scene.sendKeyEvent(KeyEvent(key, KeyEventType.KeyDown))
            scene.sendKeyEvent(KeyEvent(key, KeyEventType.KeyUp))
            draw()
        }
        try {
            draw()
            scene.sendPointerEvent(PointerEventType.Press, Offset(40f, 760f))
            scene.sendPointerEvent(PointerEventType.Move, Offset(280f, 760f))
            scene.sendPointerEvent(PointerEventType.Release, Offset(280f, 760f))
            draw()
            assertEquals(3, app.currentFrame.value)
            assertTrue(app.selection.value.frames.isEmpty())
            press(Key.DirectionDown)
            assertEquals(7, app.currentFrame.value)
            press(Key.MoveEnd)
            assertEquals(100, app.currentFrame.value)
            press(Key.MoveHome)
            assertEquals(1, app.currentFrame.value)
            repeat(2) {
                scene.sendPointerEvent(PointerEventType.Press, Offset(490f, 90f))
                scene.sendPointerEvent(PointerEventType.Release, Offset(490f, 90f))
                draw()
            }
            assertEquals(setOf(2), app.selection.value.frames)
            assertEquals(ViewMode.FRAME, app.viewMode.value)
        } finally {
            scene.close()
        }
    }

    @Test
    fun testsRunHeadless() {
        assertTrue(GraphicsEnvironment.isHeadless(), "interface tests must run with java.awt.headless=true")
    }

    @Test
    fun creatingARealWindowFails() {
        assertFailsWith<HeadlessException> { Frame("must not open") }
    }

    @Test
    fun workspaceRendersEachViewBetweenPanelsAndAboveBothStrips() {
        for ((mode, color) in mapOf(
            ViewMode.FRAME to KeylapseColors.Canvas,
            ViewMode.GRID to KeylapseColors.Graph,
            ViewMode.COMPARE to KeylapseColors.Background,
            ViewMode.KEYFRAMES to KeylapseColors.Graph,
        )) {
            val result = OffscreenRenderer.render("workspace-$mode", 1200, 800) { Workspace(mode) }
            assertTrue(Files.size(result.file) > 0)
            assertEquals(color.toArgb(), result.pixel(300, 90))
            assertEquals(KeylapseColors.Panel.toArgb(), result.pixel(4, 80))
            assertEquals(KeylapseColors.Panel.toArgb(), result.pixel(1196, 80))
            assertEquals(KeylapseColors.Panel.toArgb(), result.pixel(600, 620))
            assertEquals(KeylapseColors.Graph.toArgb(), result.pixel(600, 680))
            assertEquals(KeylapseColors.Panel.toArgb(), result.pixel(600, 780))
        }
    }

    @Test
    fun hiddenPanelsReleaseSpaceAndSmallWindowsKeepThePhoto() {
        val hidden = PanelLayout(hidden = Area.entries.toSet())
        val full = OffscreenRenderer.render("hidden", 1000, 700) { Workspace(layout = hidden) }
        assertEquals(KeylapseColors.Canvas.toArgb(), full.pixel(4, 650))
        assertEquals(KeylapseColors.Canvas.toArgb(), full.pixel(996, 650))
        val small = OffscreenRenderer.render("small", 400, 300) { Workspace() }
        assertEquals(KeylapseColors.Canvas.toArgb(), small.pixel(40, 50))
        assertEquals(KeylapseColors.Canvas.toArgb(), small.pixel(360, 250))
        assertEquals(KeylapseColors.Panel.toArgb(), small.pixel(360, 290))
    }
}
