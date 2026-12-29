package io.github.brianm998.keylapse.app.ui

import io.github.brianm998.keylapse.app.ui.firstrun.rawNameFilter
import io.github.brianm998.keylapse.app.ui.start.FOLDER_PANEL_PROPERTY
import io.github.brianm998.keylapse.app.ui.start.MacFileChooser
import io.github.brianm998.keylapse.metadata.FolderImport
import java.io.File
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class MacFileChooserTest {
    private var saved: String? = null

    @BeforeTest fun save() { saved = System.getProperty(FOLDER_PANEL_PROPERTY) }
    @AfterTest fun restore() {
        if (saved == null) System.clearProperty(FOLDER_PANEL_PROPERTY) else System.setProperty(FOLDER_PANEL_PROPERTY, saved!!)
    }

    @Test
    fun `the filter accepts exactly the names isSupportedRaw accepts`() {
        val names = FolderImport.RAW_EXTENSIONS.flatMap { listOf("a.$it", "A.${it.uppercase()}", "._a.$it") } +
            listOf("a.txt", "a.jpg", "a", "nef", ".nef", "a.nef.txt", "", "a.")
        for (name in names) {
            assertEquals(FolderImport.isSupportedRaw(name), rawNameFilter.accept(File("/tmp"), name), name)
        }
    }

    @Test
    fun `cancel gives null`() {
        assertNull(MacFileChooser { _, _ -> emptyList() }.choose("t", rawNameFilter))
    }

    @Test
    fun `a chosen file comes back as a Path and the filter is passed on`() {
        var given: Any? = null
        val chosen = MacFileChooser { _, accept -> given = accept; listOf(File("/tmp/Été/a b.nef")) }.choose("t", rawNameFilter)
        assertEquals(Path.of("/tmp/Été/a b.nef"), chosen)
        assertEquals(rawNameFilter, given)
    }

    @Test
    fun `folder mode is off while showing and restored after`() {
        for (initial in listOf(null, "false", "true")) {
            if (initial == null) System.clearProperty(FOLDER_PANEL_PROPERTY) else System.setProperty(FOLDER_PANEL_PROPERTY, initial)
            var seen: String? = null
            MacFileChooser { _, _ -> seen = System.getProperty(FOLDER_PANEL_PROPERTY); emptyList() }.choose("t", rawNameFilter)
            assertEquals("false", seen)
            assertEquals(initial, System.getProperty(FOLDER_PANEL_PROPERTY))
            assertFailsWith<IllegalStateException> { MacFileChooser { _, _ -> error("boom") }.choose("t", rawNameFilter) }
            assertEquals(initial, System.getProperty(FOLDER_PANEL_PROPERTY))
        }
    }
}
