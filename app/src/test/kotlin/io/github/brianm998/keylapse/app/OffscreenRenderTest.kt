package io.github.brianm998.keylapse.app

import androidx.compose.ui.graphics.toArgb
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
