package io.github.brianm998.keylapse.app

import androidx.compose.runtime.remember
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.unit.Density
import io.github.brianm998.keylapse.app.state.AppState
import io.github.brianm998.keylapse.app.thumbs.rememberBrowser
import io.github.brianm998.keylapse.app.ui.frame.Viewer
import io.github.brianm998.keylapse.app.ui.shell.*
import io.github.brianm998.keylapse.project.EngineRef
import io.github.brianm998.keylapse.project.FrameRecord
import io.github.brianm998.keylapse.project.Project
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Offscreen only; real window focus and the Mac menu bar are [UNTESTED]. */
class FrameWindowKeysTest {
    @OptIn(ExperimentalComposeUiApi::class, androidx.compose.ui.InternalComposeUiApi::class)
    @Test
    fun frameWindowKeysMoveByFrameAndIgnoreTheMainGridRows() = runTest {
        val app = AppState(backgroundScope)
        app.open(java.nio.file.Files.createTempDirectory("fw").resolve("t.keylapse"),
            Project("/photos/seq", (1..20).map { FrameRecord("f$it.ARW", 0, 0) }, EngineRef("fake", "1")))
        val viewer = Viewer(app, 20, backgroundScope)
        var columns = 0
        val focus = androidx.compose.ui.focus.FocusRequester()
        var got = 0
        var handled = "none"
        var direct = "none"
        val scene = ImageComposeScene(400, 300, Density(1f)) {
            rememberBrowser(app)?.let { browser ->
                if (direct == "none") { app.setCurrentFrame(5); direct = "move=" + browser.move(Key.DirectionRight, false, false, 0) + " now " + app.currentFrame.value }
                // The main window shows a grid of 4 columns; the frame window must not move by row.
                remember { browser.columns = 4 }
                FrameWindowContent(viewer, browser, focus)
                columns = browser.columns
            }
        }
        try {
            fun press(key: Key) {
                scene.sendKeyEvent(KeyEvent(key, KeyEventType.KeyDown))
                scene.sendKeyEvent(KeyEvent(key, KeyEventType.KeyUp))
                repeat(4) { scene.render().close() }
            }
            repeat(4) { scene.render().close() }
            assertEquals(4, columns)
            val asked = runCatching { focus.requestFocus() }
            repeat(4) { scene.render().close() }
            // A click in the window gives it the focus, as it does for a user.
            val at = androidx.compose.ui.geometry.Offset(200f, 120f)
            scene.sendPointerEvent(androidx.compose.ui.input.pointer.PointerEventType.Press, at)
            scene.sendPointerEvent(androidx.compose.ui.input.pointer.PointerEventType.Release, at)
            repeat(4) { scene.render().close() }
            app.setCurrentFrame(5); repeat(4) { scene.render().close() }
            press(Key.DirectionRight); assertEquals(6, app.currentFrame.value, "direct=$direct asked=$asked")
            press(Key.DirectionLeft); assertEquals(5, app.currentFrame.value)
            press(Key.DirectionDown); assertEquals(5, app.currentFrame.value)
            press(Key.DirectionUp); assertEquals(5, app.currentFrame.value)
            press(Key.MoveEnd); assertEquals(20, app.currentFrame.value)
            press(Key.MoveHome); assertEquals(1, app.currentFrame.value)
        } finally { scene.close() }
    }

    @Test
    fun bothWindowsGetTheSameMenusAndRunTheSameCommands() {
        val app = AppState(kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined))
        var opened = 0
        var undone = 0
        val commands = shortcuts(false, app) {}.map { c -> if (c.label == "Undo") Shortcut(c.menu, c.label, c.keys) { undone++ } else c }
        fun inputs() = AppMenuInputs(
            meta = false, commands = commands, recent = listOf("a" to {}), hasSequence = true, importRunning = false,
            testDataReady = null, testDataReason = null, helpTitle = "Help", guideTitle = "Guide",
            openFolder = {}, export = { opened++ }, exportTestData = {}, importFromCard = {}, cancelImport = {},
            settings = {}, suggest = {}, about = {}, guide = {}, quit = {},
        )
        val groups = appMenuModel(inputs())
        assertEquals(listOf("File", "Edit", "View", "Help"), groups.map { it.name })
        assertEquals(groups.map { g -> g.entries.map { it.label } }, appMenuModel(inputs()).map { g -> g.entries.map { it.label } })
        val edit = groups.first { it.name == "Edit" }.entries
        edit.first { it.label == "Undo" }.run()
        assertEquals(1, undone)
        // Items that open something in the main window are marked, so the frame window brings that window forward.
        val all = groups.flatMap { it.entries }.associateBy { it.label }
        for (label in listOf("Export…", "Import from Card…", "Settings…", "Suggest Keyframes…", "About Keylapse", "Guide", "Open Folder…")) {
            assertTrue(all.getValue(label).opensInMain, label)
        }
        assertTrue(!all.getValue("Quit").opensInMain)
        all.getValue("Export…").run()
        assertEquals(1, opened)
    }
}
