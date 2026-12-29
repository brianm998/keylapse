package io.github.brianm998.keylapse.app

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyShortcut
import io.github.brianm998.keylapse.app.state.AppState
import io.github.brianm998.keylapse.app.state.FrameFilter
import io.github.brianm998.keylapse.app.state.ViewMode
import io.github.brianm998.keylapse.app.ui.shell.*
import io.github.brianm998.keylapse.platform.AppDirs
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.io.TempDir
import java.awt.Rectangle
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*

class LayoutTest {
    @Test
    fun restoreOnlyOnAnAvailableScreen(@TempDir dir: Path) {
        val dirs = object : AppDirs {
            override val dataDir = dir
            override val cacheDir = dir.resolve("cache")
        }
        val store = LayoutStore(dirs)
        val screens = listOf(Rectangle(-1440, 0, 1440, 900))
        assertNull(store.load(screens))
        val panels = PanelLayout().toggle(Group.History).toggle(Area.RIGHT).resize(Area.STRIP, 172)
        val saved = WindowLayout(-1400, 20, 1100, 800, panels, ViewMode.GRID, true)
        store.save(saved)
        assertEquals(saved, LayoutStore(dirs).load(screens))
        // The new view is stored by name, and a layout stored by an older version still loads.
        val keyframes = saved.copy(view = ViewMode.KEYFRAMES)
        store.save(keyframes)
        assertEquals(keyframes, store.load(screens))
        val file = dir.resolve("layout.json")
        Files.writeString(file, Files.readString(file).replace("KEYFRAMES", "COMPARE"))
        assertEquals(ViewMode.COMPARE, store.load(screens)!!.view)
        store.save(saved)
        assertNull(store.load(listOf(Rectangle(0, 0, 1920, 1080))))
        Files.writeString(file, Files.readString(file).replace("172", "-1"))
        assertNull(store.load(screens))
        Files.writeString(file, "{")
        assertNull(store.load(screens))
    }

    @Test
    fun limitsApplyEvenWhenBothNeighboursAreLarge() {
        val panels = PanelLayout().resize(Area.LEFT, 999).resize(Area.RIGHT, 999).resize(Area.CURVES, -1)
        assertEquals(480 to 480, panels.fit(Area.LEFT, Area.RIGHT, 1000))
        assertEquals(160 to 160, panels.fit(Area.LEFT, Area.RIGHT, 320))
        assertEquals(48 to 86, panels.fit(Area.CURVES, Area.STRIP, 200))
        assertEquals(0 to 0, panels.fit(Area.CURVES, Area.STRIP, 46))
        assertEquals(0 to 320, panels.toggle(Area.LEFT).fit(Area.LEFT, Area.RIGHT, 320))
    }

    @Test
    fun shortcutsDispatchToSharedState() = runTest {
        val app = AppState(this)
        for (meta in listOf(true, false)) {
            var layout = PanelLayout()
            val commands = shortcuts(meta, app) { layout = layout.toggle(it) }
            assertEquals(commands.size, commands.map { it.keys }.distinct().size)
            assertEquals(KeyShortcut(Key.Z, meta = meta, ctrl = !meta), commands.single { it.label == "Undo" }.keys)
            assertEquals(KeyShortcut(Key.O, meta = meta, ctrl = !meta), openFolderShortcut(meta))
            assertTrue(commands.none { it.keys == openFolderShortcut(meta) })
            commands.single { it.label == "Compare" }.invoke()
            assertEquals(ViewMode.COMPARE, app.viewMode.value)
            val overview = commands.single { it.label == "Keyframes" }
            assertEquals(KeyShortcut(Key.Four, meta = meta, ctrl = !meta), overview.keys)
            overview.invoke()
            assertEquals(ViewMode.KEYFRAMES, app.viewMode.value)
            val keyframes = commands.single { it.label == "Show only keyframes" }
            assertEquals("View", keyframes.menu)
            assertEquals(KeyShortcut(Key.K, meta = meta, ctrl = !meta), keyframes.keys)
            assertEquals(FrameFilter.ALL, app.frameFilter.value)
            keyframes.invoke()
            assertEquals(FrameFilter.KEYFRAMES, app.frameFilter.value)
            keyframes.invoke()
            assertEquals(FrameFilter.ALL, app.frameFilter.value)
            commands.filter { it.label.startsWith("Toggle") }.forEach { it.invoke() }
            assertEquals(Area.entries.toSet(), layout.hidden)
        }
    }
}
