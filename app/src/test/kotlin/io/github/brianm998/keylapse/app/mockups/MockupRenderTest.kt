package io.github.brianm998.keylapse.app.mockups

import io.github.brianm998.keylapse.app.OffscreenRenderer
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Renders the mock-ups offscreen. `./gradlew :app:renderMockups` writes them to docs/design. */
class MockupRenderTest {
    private val width = 1600
    private val height = 1000

    private fun copyOut(file: Path) {
        val dir = System.getProperty("keylapse.mockups.outputDir") ?: return
        Files.createDirectories(Paths.get(dir))
        Files.copy(file, Paths.get(dir).resolve(file.fileName), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
    }

    @Test
    fun rendersAllMockups() {
        val cases = listOf(
            Triple("mockup-frame", MockView.Frame, false),
            Triple("mockup-grid", MockView.Grid, false),
            Triple("mockup-compare", MockView.Compare, false),
            Triple("mockup-frame-hidden", MockView.Frame, true),
        )
        for ((name, view, hidden) in cases) {
            val r = OffscreenRenderer.render(name, width, height) { MockupWindow(view, hidden) }
            assertEquals(width, r.image.width)
            assertEquals(height, r.image.height)
            assertTrue(Files.size(r.file) > 10_000, "$name should not be blank")
            copyOut(r.file)
        }
    }
}
