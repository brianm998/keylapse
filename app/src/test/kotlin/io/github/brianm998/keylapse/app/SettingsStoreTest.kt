package io.github.brianm998.keylapse.app

import io.github.brianm998.keylapse.app.state.Settings
import io.github.brianm998.keylapse.app.state.SettingsStore
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*

class SettingsStoreTest {
    @Test
    fun offByDefaultAndSurvivesARestart(@TempDir dir: Path) {
        val first = SettingsStore(dir)
        assertFalse(first.load().debugBehaviours)
        assertEquals(200, first.load().sizeCapGb)
        first.save(first.load().copy(debugBehaviours = true, repository = "o/r"))
        val reloaded = SettingsStore(dir).load()
        assertTrue(reloaded.debugBehaviours)
        assertEquals("o/r", reloaded.repository)
        Files.writeString(dir.resolve("settings.json"), "not json")
        assertFalse(SettingsStore(dir).load().debugBehaviours)
    }

    @Test
    fun noticeOnlyOnce(@TempDir dir: Path) {
        val store = SettingsStore(dir)
        val on = store.load().copy(debugBehaviours = true)
        assertTrue(on.needsNotice)
        store.save(on.copy(noticeShown = true))
        val later = SettingsStore(dir).load()
        assertFalse(later.needsNotice)
        // Off and on again does not bring it back.
        assertFalse(later.copy(debugBehaviours = false).copy(debugBehaviours = true).needsNotice)
    }

    @Test
    fun failedWriteKeepsOldFile(@TempDir dir: Path) {
        SettingsStore(dir).save(Settings(repository = "old"))
        val before = Files.readString(dir.resolve("settings.json"))
        val failing = SettingsStore(dir) { _, _ -> throw IOException("disk full") }
        assertFailsWith<IOException> { failing.save(Settings(repository = "new")) }
        assertEquals(before, Files.readString(dir.resolve("settings.json")))
        Files.list(dir).use { assertEquals(listOf("settings.json"), it.map { p -> p.fileName.toString() }.toList()) }
    }
}
