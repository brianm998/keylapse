package io.github.brianm998.keylapse.app.ui

import io.github.brianm998.keylapse.app.ui.start.FOLDER_PANEL_PROPERTY
import io.github.brianm998.keylapse.app.ui.start.MacFolderChooser
import java.io.File
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class MacFolderChooserTest {
    private var saved: String? = null

    @BeforeTest fun save() { saved = System.getProperty(FOLDER_PANEL_PROPERTY) }
    @AfterTest fun restore() {
        if (saved == null) System.clearProperty(FOLDER_PANEL_PROPERTY) else System.setProperty(FOLDER_PANEL_PROPERTY, saved!!)
    }

    @Test
    fun `cancel gives null`() {
        assertNull(MacFolderChooser { emptyList() }.choose("t"))
    }

    @Test
    fun `a path with spaces and accents comes back as a Path`() {
        val file = File("/tmp/Été au bord de la mer/photos 1")
        assertEquals(Path.of("/tmp/Été au bord de la mer/photos 1"), MacFolderChooser { listOf(file) }.choose("t"))
    }

    @Test
    fun `the property is set while showing`() {
        var seen: String? = null
        MacFolderChooser { seen = System.getProperty(FOLDER_PANEL_PROPERTY); emptyList() }.choose("t")
        assertEquals("true", seen)
    }

    private fun check(initial: String?, show: () -> List<File>, throws: Boolean) {
        if (initial == null) System.clearProperty(FOLDER_PANEL_PROPERTY) else System.setProperty(FOLDER_PANEL_PROPERTY, initial)
        val chooser = MacFolderChooser { show() }
        if (throws) assertFailsWith<IllegalStateException> { chooser.choose("t") } else chooser.choose("t")
        assertEquals(initial, System.getProperty(FOLDER_PANEL_PROPERTY))
    }

    @Test
    fun `the property is restored after success, cancel and an exception`() {
        for (initial in listOf(null, "false", "true")) {
            check(initial, { listOf(File("/a b")) }, false)
            check(initial, { emptyList() }, false)
            check(initial, { error("boom") }, true)
        }
    }
}
