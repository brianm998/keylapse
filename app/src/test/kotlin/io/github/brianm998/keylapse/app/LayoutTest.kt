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
        // A layout saved while the removed Keyframes tab was open opens in Grid and keeps everything else.
        val file = dir.resolve("layout.json")
        val compare = saved.copy(view = ViewMode.COMPARE)
        store.save(compare)
        assertEquals(compare, store.load(screens))
        store.save(saved)
        assertTrue(Files.readString(file).contains("\"GRID\""))
        Files.writeString(file, Files.readString(file).replace("\"GRID\"", "\"KEYFRAMES\""))
        assertEquals(saved, store.load(screens))
        store.save(saved)
        assertNull(store.load(listOf(Rectangle(0, 0, 1920, 1080))))
        Files.writeString(file, Files.readString(file).replace("172", "-1"))
        assertNull(store.load(screens))
        Files.writeString(file, "{")
        assertNull(store.load(screens))
    }

    @Test
    fun theFrameWindowBoundsAreKeptAndJudgedApart(@TempDir dir: Path) {
        val dirs = object : AppDirs {
            override val dataDir = dir
            override val cacheDir = dir.resolve("cache")
        }
        val store = LayoutStore(dirs)
        val both = listOf(Rectangle(0, 0, 1920, 1080), Rectangle(1920, 0, 1920, 1080))
        val panels = PanelLayout().toggle(Group.History)
        val saved = WindowLayout(10, 10, 1100, 800, panels, ViewMode.GRID, false, FrameBounds(2000, 50, 900, 700, true))
        store.save(saved)
        assertEquals(saved, LayoutStore(dirs).load(both))
        // The second display is gone: the frame window takes the default, the main window keeps everything.
        assertEquals(saved.copy(frame = null), store.load(listOf(both[0])))
        // A layout from before the frame window bounds existed loads with everything it held.
        val file = dir.resolve("layout.json")
        val old = saved.copy(frame = null)
        store.save(old)
        val text = Files.readString(file).replace(Regex(",\"frame\"\\s*:\\s*null"), "")
        assertFalse("frame" in text)
        Files.writeString(file, text)
        assertEquals(old, store.load(both))
        // A saved view of Frame is only a view: the frame window is never restored open.
        assertNull(store.load(both)!!.frame)
    }

    @Test
    fun aLayoutSavedBeforeTheStepsGroupStillLoads(@TempDir dir: Path) {
        val dirs = object : AppDirs {
            override val dataDir = dir
            override val cacheDir = dir.resolve("cache")
        }
        val screens = listOf(Rectangle(0, 0, 1920, 1080))
        val saved = WindowLayout(10, 10, 1100, 800, PanelLayout().toggle(Group.History).toggle(Group.Deflicker), ViewMode.FRAME, false)
        val store = LayoutStore(dirs)
        store.save(saved)
        // The file as an older build wrote it: the group names it knew and no Steps.
        val file = dir.resolve("layout.json")
        assertFalse("Steps" in Files.readString(file))
        assertEquals(saved, store.load(screens))
        assertFalse(Group.Steps in store.load(screens)!!.arrangement.collapsed)
        // Folding the new group is saved and restored like the others.
        val folded = saved.copy(arrangement = saved.arrangement.toggle(Group.Steps))
        store.save(folded)
        assertEquals(folded, store.load(screens))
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
            assertEquals(commands.count { it.keys != null }, commands.mapNotNull { it.keys }.distinct().size)
            assertEquals(KeyShortcut(Key.Z, meta = meta, ctrl = !meta), commands.single { it.label == "Undo" }.keys)
            assertEquals(KeyShortcut(Key.O, meta = meta, ctrl = !meta), openFolderShortcut(meta))
            assertTrue(commands.none { it.keys == openFolderShortcut(meta) })
            val copy = commands.single { it.label == "Copy settings to next keyframe" }
            assertEquals("Edit", copy.menu)
            assertEquals(KeyShortcut(Key.C, meta = meta, ctrl = !meta, alt = true), copy.keys)
            commands.single { it.label == "Compare" }.invoke()
            assertEquals(ViewMode.COMPARE, app.viewMode.value)
            assertTrue(commands.none { it.keys == KeyShortcut(Key.Four, meta = meta, ctrl = !meta) })
            assertTrue(commands.none { it.label == "Keyframes" })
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
