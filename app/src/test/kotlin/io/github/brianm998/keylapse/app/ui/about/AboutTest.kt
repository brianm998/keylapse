package io.github.brianm998.keylapse.app.ui.about

import io.github.brianm998.keylapse.app.OffscreenRenderer
import io.github.brianm998.keylapse.platform.*
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.io.TempDir
import kotlin.test.*

class AboutTest {
    @Test fun reportsSelectedToolsAndReadsShippedDocuments(@TempDir root: Path) {
        val path = root.resolve("ffmpeg")
        val found = ToolResult.Found(Tool.FFMPEG, path, "9.1", emptySet(), ToolSource.BUNDLED, false)
        val missing = ToolResult.Missing(Tool.EXIFTOOL, emptyList())
        assertEquals("FFmpeg  9.1  (BUNDLED)\n$path", toolDescription(found))
        assertTrue("Not found" in toolDescription(missing))
        OffscreenRenderer.render("about", 680, 540) { AboutDialog(listOf(found, missing)) }
        for (doc in Document.entries) {
            Files.writeString(root.resolve(doc.file), doc.label)
            assertEquals(listOf(doc.label), doc.read(root))
            assertTrue(doc.read(null).single().contains("packaged"))
        }
    }
}
