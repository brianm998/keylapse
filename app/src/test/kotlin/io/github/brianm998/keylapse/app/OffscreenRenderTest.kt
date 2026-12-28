package io.github.brianm998.keylapse.app

import androidx.compose.ui.graphics.toArgb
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
    fun workspaceRendersToPngWithDarkBackground() {
        val result = OffscreenRenderer.render("workspace", 400, 300) { Workspace() }
        assertTrue(Files.size(result.file) > 0)
        assertEquals(400, result.image.width)
        assertEquals(300, result.image.height)
        // Corner is background, away from the centred text.
        assertEquals(KeylapseColors.Background.toArgb(), result.pixel(5, 5))
    }
}
