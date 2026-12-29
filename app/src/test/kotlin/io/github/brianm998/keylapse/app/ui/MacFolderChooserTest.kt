package io.github.brianm998.keylapse.app.ui

import io.github.brianm998.keylapse.app.ui.start.FOLDER_PANEL_PROPERTY
import io.github.brianm998.keylapse.app.ui.start.MacFolderChooser
import io.github.brianm998.keylapse.app.ui.start.SwingFolderChooser
import io.github.brianm998.keylapse.app.ui.start.startFolderOf
import java.io.File
import java.nio.file.Path
import javax.swing.SwingUtilities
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
        assertNull(MacFolderChooser { _, _ -> emptyList() }.choose("t", null))
    }

    @Test
    fun `a path with spaces and accents comes back as a Path`() {
        val file = File("/tmp/Été au bord de la mer/photos 1")
        assertEquals(Path.of("/tmp/Été au bord de la mer/photos 1"), MacFolderChooser { _, _ -> listOf(file) }.choose("t", null))
    }

    @Test
    fun `the property is set while showing`() {
        var seen: String? = null
        MacFolderChooser { _, _ -> seen = System.getProperty(FOLDER_PANEL_PROPERTY); emptyList() }.choose("t", null)
        assertEquals("true", seen)
    }

    private fun check(initial: String?, show: () -> List<File>, throws: Boolean) {
        if (initial == null) System.clearProperty(FOLDER_PANEL_PROPERTY) else System.setProperty(FOLDER_PANEL_PROPERTY, initial)
        val chooser = MacFolderChooser { _, _ -> show() }
        if (throws) assertFailsWith<IllegalStateException> { chooser.choose("t", null) } else chooser.choose("t", null)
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

    @Test
    fun `the start folder reaches the panel`() {
        var seen: Path? = null
        MacFolderChooser { _, start -> seen = start; emptyList() }.choose("t", Path.of("/tmp/out"))
        assertEquals(Path.of("/tmp/out"), seen)
    }

    @Test
    fun `the start folder reaches the Swing dialog`() {
        // Swing falls back to another folder when this one is missing, and Windows has no /tmp.
        val dir = java.nio.file.Files.createTempDirectory("start").toFile()
        try {
            var seen: File? = null
            // As in the app: a chooser made on any other thread races with Swing's own and can throw.
            SwingUtilities.invokeAndWait { seen = SwingFolderChooser.build("t", dir.toPath()).currentDirectory }
            assertEquals(dir.canonicalFile, seen?.canonicalFile)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `blank, invalid and missing start folders give null`() {
        val dir = java.nio.file.Files.createTempDirectory("start")
        try {
            assertEquals(dir, startFolderOf(dir.toString()))
            assertEquals(dir, startFolderOf("  $dir  "))
            assertNull(startFolderOf(null))
            assertNull(startFolderOf(""))
            assertNull(startFolderOf("   "))
            assertNull(startFolderOf("bad\u0000path"))
            assertNull(startFolderOf(dir.resolve("missing").toString()))
            val file = java.nio.file.Files.createFile(dir.resolve("a.txt"))
            assertNull(startFolderOf(file.toString()))
            assertNull(startFolderOf("/x") { error("boom") })
        } finally {
            dir.toFile().deleteRecursively()
        }
    }
}
