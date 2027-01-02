package io.github.brianm998.keylapse.engine.adobe.lightroom

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class LightroomPrefsTest {
    private val root = createTempDirectory("keylapse-lightroom-prefs")
    private val prefs = Files.createDirectories(root.resolve("Preferences"))
    private val own = Files.createDirectories(root.resolve("cache").resolve("lightroom"))

    /** Absolute on every system, and written as Lightroom writes it: a Lua string. */
    private val pictures = root.resolve("Pictures")
    private fun lua(path: Path) = path.toString().replace("\\", "\\\\").replace("\"", "\\\"")

    @AfterTest fun cleanup() { root.toFile().deleteRecursively() }

    private fun write(name: String, text: String, time: Long = 1_000) {
        val f = Files.writeString(prefs.resolve(name), text)
        Files.setLastModifiedTime(f, FileTime.fromMillis(time))
    }

    @Test fun readsTheNextCatalog() {
        val catalog = pictures.resolve("Été (2026)").resolve("O'Neil.lrcat")
        write(
            "Lightroom Classic CC 7 Startup Preferences.agprefs",
            "prefs = {\n\tAdobe_x = true,\n\tlibraryToLoad20 = \"${lua(catalog)}\",\n\trecentLibraries20 = \"recentLibraries = {\\\n\t\\\"/other.lrcat\\\",\\\n}\",\n}\n",
        )
        assertEquals(catalog, LightroomPrefs(prefs).startCatalog())
    }

    @Test fun theHighestNumberedSettingOfTheFileWrittenLastCounts() {
        val a = pictures.resolve("a.lrcat"); val b = pictures.resolve("b.lrcat"); val c = pictures.resolve("c.lrcat")
        write("Lightroom Classic CC 7 Startup Preferences.agprefs", "prefs = {\n libraryToLoad20 = \"${lua(a)}\",\n libraryToLoad9 = \"${lua(b)}\",\n}", 5_000)
        write("Lightroom Classic CC 6 Startup Preferences.agprefs", "prefs = {\n libraryToLoad20 = \"${lua(c)}\",\n}", 1_000)
        // The old, separate Lightroom 6 is another program, however new its file is.
        write("Lightroom 6 Startup Preferences.agprefs", "prefs = {\n libraryToLoad20 = \"${lua(c)}\",\n}", 9_000)
        assertEquals(a, LightroomPrefs(prefs).startCatalog())
    }

    @Test fun nothingUsableGivesNull() {
        assertNull(LightroomPrefs(root.resolve("absent")).startCatalog())
        assertNull(LightroomPrefs(prefs).startCatalog())
        for (text in listOf("", "prefs = {\n}", "libraryToLoad20 = \"\"", "libraryToLoad20 = \"relative.lrcat\"", "libraryToLoad20 = \"/cut")) {
            write("Lightroom Classic CC 7 Startup Preferences.agprefs", text)
            assertNull(LightroomPrefs(prefs).startCatalog(), text)
        }
    }

    private val file = root.resolve("data").resolve("lightroom-restore.properties")
    private val record = RestoreRecord(file, own)
    private val mine = own.resolve("Keylapse.lrcat")
    private val theirs = pictures.resolve("Été.lrcat")

    @Test fun theUsersCatalogSurvivesACrash() {
        assertEquals(theirs, record.userCatalog(theirs))
        record.remember(theirs)
        // Lightroom's settings now name Keylapse's own catalog, which may be gone already.
        assertEquals(theirs, RestoreRecord(file, own).userCatalog(mine))
        // The user has opened another one since: that is the one to come back to.
        val newer = pictures.resolve("newer.lrcat")
        assertEquals(newer, record.userCatalog(newer))
        record.clear()
        assertNull(record.recorded())
        assertNull(record.userCatalog(mine))
        assertNull(record.userCatalog(null))
    }

    @Test fun keylapsesOwnCatalogIsNeverRemembered() {
        record.remember(theirs)
        val around = own.resolve("..").resolve("lightroom").resolve("Keylapse.lrcat")
        for (path in listOf(mine, around)) assertFailsWith<IllegalArgumentException> { record.remember(path) }
        val link = runCatching { Files.createSymbolicLink(root.resolve("link"), own) }.getOrNull()
        if (link != null) assertFailsWith<IllegalArgumentException> { record.remember(link.resolve("Keylapse.lrcat")) }
        assertEquals(theirs, record.recorded())
        // A folder whose name only begins the same is not Keylapse's.
        assertEquals(root.resolve("cache").resolve("lightroom2").resolve("a.lrcat"), record.userCatalog(root.resolve("cache").resolve("lightroom2").resolve("a.lrcat")))
    }

    @Test fun aDamagedRecordCountsAsNone() {
        Files.createDirectories(file.parent)
        Files.writeString(file, "catalog=\\uZZZZ")
        assertNull(record.recorded())
    }
}
