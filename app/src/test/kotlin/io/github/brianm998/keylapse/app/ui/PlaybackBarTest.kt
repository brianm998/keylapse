package io.github.brianm998.keylapse.app.ui

import io.github.brianm998.keylapse.app.SceneWork
import io.github.brianm998.keylapse.app.runTestAndWait

import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.graphics.toPixelMap
import io.github.brianm998.keylapse.app.theme.KeylapseColors
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onKeyEvent
import io.github.brianm998.keylapse.app.state.PlaybackState
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.unit.Density
import io.github.brianm998.keylapse.app.state.AppState
import io.github.brianm998.keylapse.app.state.FrameFilter
import io.github.brianm998.keylapse.app.theme.KeylapseTheme
import androidx.compose.runtime.remember
import io.github.brianm998.keylapse.app.thumbs.EngineProgress
import io.github.brianm998.keylapse.app.ui.shell.EngineSwitchModel
import io.github.brianm998.keylapse.app.thumbs.rememberBrowser
import io.github.brianm998.keylapse.app.ui.shell.Playback
import io.github.brianm998.keylapse.core.*
import io.github.brianm998.keylapse.project.*
import kotlin.test.*

@OptIn(ExperimentalComposeUiApi::class, androidx.compose.ui.InternalComposeUiApi::class)
class PlaybackBarTest {
    @Test
    fun selectorStaysVisibleAndClickableAtTheMinimumWindowWidth() = runTestAndWait {
        val app = AppState(backgroundScope)
        app.open(java.nio.file.Files.createTempDirectory("pb").resolve("t.keylapse"),
            Project("/photos/seq", (1..30).map { FrameRecord("f$it.ARW", 0, 0) }, EngineRef("fake", "1")))
        val sceneWork = SceneWork()
        val scene = ImageComposeScene(640, 34, Density(1f), coroutineContext = kotlinx.coroutines.Dispatchers.Unconfined + sceneWork) {
            KeylapseTheme {
                rememberBrowser(app)?.let { browser ->
                    Box(Modifier.focusRequester(browser.focus).focusable()) { Playback(null, browser) }
                }
            }
        }
        try {
            // The x range of the selected (filled) choice, found from the pixels of a row above the text.
            fun selectedSpan(): IntRange {
                val image = scene.render()
                val map = image.toComposeImageBitmap().toPixelMap()
                image.close()
                val xs = (0 until 640).filter { map[it, 7] == KeylapseColors.Selected }
                assertTrue(xs.size > 20, "no selected choice drawn")
                // The control's 1 px border has the same colour; take the long run, which is the filled choice.
                val runs = xs.fold(mutableListOf<IntRange>()) { acc, x ->
                    if (acc.isNotEmpty() && acc.last().last == x - 1) acc[acc.lastIndex] = acc.last().first..x else acc.add(x..x)
                    acc
                }
                return runs.maxBy { it.last - it.first }
            }
            fun click(x: Int) {
                scene.sendPointerEvent(PointerEventType.Move, Offset(x.toFloat(), 17f))
                repeat(2) { scene.render().close() }
                scene.sendPointerEvent(PointerEventType.Press, Offset(x.toFloat(), 17f))
                scene.sendPointerEvent(PointerEventType.Release, Offset(x.toFloat(), 17f))
                repeat(4) { scene.render().close() }
            }
            repeat(4) { scene.render().close() }
            assertEquals(FrameFilter.ALL, app.frameFilter.value)
            val all = selectedSpan()
            // Both choices fit inside the bar, inside its 14 dp padding.
            assertTrue(all.last < 640 - 14 - 40, "Keyframes does not fit: $all")
            click(all.last + 30)
            assertEquals(FrameFilter.KEYFRAMES, app.frameFilter.value)
            // The filled choice is now the right-hand one; the count appears to its left.
            val keyframes = selectedSpan()
            assertTrue(keyframes.first > all.last, "Keyframes is right of All frames: $all then $keyframes")
            assertTrue(keyframes.last <= 640 - 14)
            click(all.first + 30)
            assertEquals(FrameFilter.ALL, app.frameFilter.value)
        } finally {
            scene.close()
            sceneWork.awaitNone()
        }
    }

    @Test
    fun waitingForASequencePreviewKeepsTheSelectorVisibleAtTheMinimumWidth() = runTestAndWait {
        val app = AppState(backgroundScope)
        app.open(java.nio.file.Files.createTempDirectory("pb").resolve("t.keylapse"), twoEngines())
        val viewer = io.github.brianm998.keylapse.app.ui.frame.Viewer(app, 30, backgroundScope)
        val progress = kotlinx.coroutines.flow.MutableStateFlow(mapOf("rawtherapee" to EngineProgress(12, 18, 0)))
        val sceneWork = SceneWork()
        val scene = ImageComposeScene(640, 34, Density(1f), coroutineContext = kotlinx.coroutines.Dispatchers.Unconfined + sceneWork) {
            KeylapseTheme {
                rememberBrowser(app)?.let { browser ->
                    val model = remember { EngineSwitchModel(app, progress) { id -> app.switchEngine(EngineRef(id, "1")) } }
                    Box(Modifier.focusRequester(browser.focus).focusable()) { Playback(viewer, browser, model) }
                }
            }
        }
        try {
            fun settle() = repeat(4) { scene.render().close() }
            settle()
            val idle = filled(scene, 640)
            app.sequencePreview.request()
            assertTrue(app.sequencePreview.state.value is io.github.brianm998.keylapse.app.state.SequencePreviewState.Waiting)
            settle()
            val waiting = filled(scene, 640)
            assertEquals(idle.size, waiting.size, "the choices are still drawn: $idle then $waiting")
            assertEquals(idle.map { it.first }, waiting.map { it.first }, "the waiting text does not push the selector")
            assertTrue(waiting.last().last <= 640 - 14)
        } finally {
            scene.close()
            sceneWork.awaitNone()
        }
    }

    @Test
    fun theDeflickerSwitchFitsAtTheMinimumWidthOnOrOffAndIsInertWithoutOffsets() = runTestAndWait {
        val app = AppState(backgroundScope, saveFile = { _, _ -> })
        app.open(java.nio.file.Files.createTempDirectory("pb").resolve("t.keylapse"),
            twoEngines().withDeflicker(DeflickerLayer(mapOf(1 to 0.1)), null))
        val viewer = io.github.brianm998.keylapse.app.ui.frame.Viewer(app, 30, backgroundScope)
        val progress = kotlinx.coroutines.flow.MutableStateFlow(mapOf("rawtherapee" to EngineProgress(12, 18, 0)))
        val sceneWork = SceneWork()
        val scene = ImageComposeScene(640, 34, Density(1f), coroutineContext = kotlinx.coroutines.Dispatchers.Unconfined + sceneWork) {
            KeylapseTheme {
                rememberBrowser(app)?.let { browser ->
                    val model = remember { EngineSwitchModel(app, progress) { id -> app.switchEngine(EngineRef(id, "1")) } }
                    Box(Modifier.focusRequester(browser.focus).focusable()) { Playback(viewer, browser, model) }
                }
            }
        }
        try {
            fun settle() = repeat(4) { scene.render().close() }
            settle()
            val on = filled(scene, 640)
            assertTrue(on.isNotEmpty() && on.last().last <= 640 - 14, "the selector fits with the switch on: $on")
            app.setDeflickerShown(false)
            settle()
            val off = filled(scene, 640)
            assertEquals(on.map { it.first }.size, off.map { it.first }.size)
            assertTrue(off.isNotEmpty() && off.last().last <= 640 - 14, "the selector fits with the switch off: $off")
            // The switch is a view setting: it made no history step and no project change.
            assertEquals(0, app.history.value?.entries?.size)
            // Clear: no offsets, so the switch is inert and on again; the bar still fits.
            app.execute(io.github.brianm998.keylapse.app.state.EditCommand.ClearDeflicker)
            app.setDeflickerShown(false)
            assertTrue(app.deflickerShown.value)
            settle()
            val cleared = filled(scene, 640)
            assertTrue(cleared.isNotEmpty() && cleared.last().last <= 640 - 14, "the selector fits without offsets: $cleared")
        } finally {
            scene.close()
            sceneWork.awaitNone()
        }
    }

    @Test
    fun theStaleNoticeAndUpdatingKeepTheSelectorVisibleAtTheMinimumWidth() = runTestAndWait {
        val app = AppState(backgroundScope)
        val base = twoEngines()
        val analysis = io.github.brianm998.keylapse.core.deflicker.DeflickerAnalysis(
            emptyMap(), io.github.brianm998.keylapse.core.deflicker.Smoothing.Auto, null,
            io.github.brianm998.keylapse.core.deflicker.DeflickerState.STALE)
        app.open(java.nio.file.Files.createTempDirectory("pb").resolve("t.keylapse"), base.withDeflicker(DeflickerLayer(mapOf(1 to 0.1)), analysis))
        val viewer = io.github.brianm998.keylapse.app.ui.frame.Viewer(app, 30, backgroundScope)
        val progress = kotlinx.coroutines.flow.MutableStateFlow(mapOf("rawtherapee" to EngineProgress(12, 18, 0)))
        val sceneWork = SceneWork()
        val scene = ImageComposeScene(640, 34, Density(1f), coroutineContext = kotlinx.coroutines.Dispatchers.Unconfined + sceneWork) {
            KeylapseTheme {
                rememberBrowser(app)?.let { browser ->
                    val model = remember { EngineSwitchModel(app, progress) { id -> app.switchEngine(EngineRef(id, "1")) } }
                    Box(Modifier.focusRequester(browser.focus).focusable()) { Playback(viewer, browser, model) }
                }
            }
        }
        try {
            fun settle() = repeat(4) { scene.render().close() }
            settle()
            assertEquals("Deflicker is out of date", io.github.brianm998.keylapse.app.state.deflickerNotice(app.sequence.value!!.project))
            val stale = filled(scene, 640)
            assertTrue(stale.isNotEmpty() && stale.last().last <= 640 - 14, "the selector fits: $stale")
            // Offscreen picture of the bar with the notice.
            val image = scene.render()
            try { assertTrue(image.width == 640 && image.height == 34) } finally { image.close() }
        } finally {
            scene.close()
            sceneWork.awaitNone()
        }
    }

    private fun twoEngines(count: Int = 30, second: Boolean = true): Project {
        val key = ControlKey("exposure", InterpolationKind.LINEAR, SettingValue.Numeric(0.0))
        val record = EngineRecord(version = "1", keyframes = KeyframeLayer(listOf(Keyframes(key, listOf(Keyframe(1, SettingValue.Numeric(1.0)))))))
        return Project(
            "/photos/seq", (1..count).map { FrameRecord("f$it.ARW", 0, 0) }, EngineRef("rawtherapee", "1"),
            engines = if (second) mapOf("adobe" to record, "rawtherapee" to record) else mapOf("rawtherapee" to record),
        )
    }

    /** The x ranges of the filled (selected) choices, found from the pixels of a row above the text, left to right. */
    private fun filled(scene: ImageComposeScene, width: Int): List<IntRange> {
        val image = scene.render()
        val map = image.toComposeImageBitmap().toPixelMap()
        image.close()
        // A hovered or pressed choice is tinted a little, so match with a tolerance.
        fun near(a: androidx.compose.ui.graphics.Color, b: androidx.compose.ui.graphics.Color) =
            kotlin.math.abs(a.red - b.red) < 0.04f && kotlin.math.abs(a.green - b.green) < 0.04f && kotlin.math.abs(a.blue - b.blue) < 0.04f
        val xs = (0 until width).filter { near(map[it, 7], KeylapseColors.Selected) }
        val runs = xs.fold(mutableListOf<IntRange>()) { acc, x ->
            if (acc.isNotEmpty() && acc.last().last == x - 1) acc[acc.lastIndex] = acc.last().first..x else acc.add(x..x)
            acc
        }
        return runs.filter { it.last - it.first > 20 }
    }

    @Test
    fun engineControlFollowsWhichEnginesAreSetUpAndTheirCountsAndSwitches() = runTestAndWait {
        val app = AppState(backgroundScope)
        val file = java.nio.file.Files.createTempDirectory("pb").resolve("t.keylapse")
        app.open(file, twoEngines(second = false))
        val progress = kotlinx.coroutines.flow.MutableStateFlow(
            mapOf("rawtherapee" to EngineProgress(30, 0, 0), "adobe" to EngineProgress(30, 0, 0)),
        )
        val history = app.history.value?.entries?.size
        val sceneWork = SceneWork()
        val scene = ImageComposeScene(900, 34, Density(1f), coroutineContext = kotlinx.coroutines.Dispatchers.Unconfined + sceneWork) {
            KeylapseTheme {
                rememberBrowser(app)?.let { browser ->
                    val model = remember { EngineSwitchModel(app, progress) { id -> app.switchEngine(EngineRef(id, "1")) } }
                    Box(Modifier.focusRequester(browser.focus).focusable()) { Playback(null, browser, model) }
                }
            }
        }
        try {
            fun settle() = repeat(4) { scene.render().close() }
            fun click(x: Int) {
                scene.sendPointerEvent(PointerEventType.Move, Offset(x.toFloat(), 17f))
                repeat(2) { scene.render().close() }
                scene.sendPointerEvent(PointerEventType.Press, Offset(x.toFloat(), 17f))
                scene.sendPointerEvent(PointerEventType.Release, Offset(x.toFloat(), 17f))
                scene.sendPointerEvent(PointerEventType.Move, Offset(2f, 30f))
                settle()
            }
            settle()
            // One engine set up: only the frame filter is drawn.
            assertEquals(1, filled(scene, 900).size)

            // A second one becomes set up: the control appears, with the active engine filled.
            app.open(file, twoEngines())
            settle()
            val both = filled(scene, 900)
            assertEquals(2, both.size, "engine control and frame filter: $both")
            val finished = both[0]
            // Choices sort by name, so the other engine, Adobe, is the unfilled choice to its left.
            assertTrue(finished.last < both[1].first, "engine control is left of the filter: $both")

            // Counts follow the queue: unfinished shows a count inside its choice, finished takes it away.
            progress.value = progress.value + ("rawtherapee" to EngineProgress(12, 18, 0))
            settle()
            assertTrue(filled(scene, 900)[0].let { it.last - it.first > finished.last - finished.first + 40 }, "count shown")
            progress.value = progress.value + ("rawtherapee" to EngineProgress(30, 0, 0))
            settle()
            assertEquals(finished, filled(scene, 900)[0])

            // Clicking the other choice switches the engine, with no history step.
            click(finished.first - 30)
            assertEquals("adobe", app.sequence.value?.project?.engine?.id)
            assertEquals(history, app.history.value?.entries?.size)
            repeat(30) { if (filled(scene, 900).let { it.size < 2 || it[0].first >= finished.first }) settle() }
            assertTrue(filled(scene, 900).let { it.size == 2 && it[0].first < finished.first }, "${filled(scene, 900)} vs $finished: the filled choice moved to Adobe")

            // And the control goes away when only one engine is set up again.
            app.open(file, twoEngines(second = false))
            settle()
            assertEquals(1, filled(scene, 900).size)
        } finally {
            scene.close()
            sceneWork.awaitNone()
        }
    }

    @Test
    fun narrowBarWithBothCountsAndTheKeyframeCountShowsNothingClippedOrOverlapping() = runTestAndWait {
        val app = AppState(backgroundScope)
        app.open(java.nio.file.Files.createTempDirectory("pb").resolve("t.keylapse"), twoEngines(832))
        app.setFrameFilter(FrameFilter.KEYFRAMES)
        val progress = kotlinx.coroutines.flow.MutableStateFlow(
            mapOf("rawtherapee" to EngineProgress(412, 420, 0), "adobe" to EngineProgress(18, 800, 0)),
        )
        fun controls(width: Int): List<IntRange> {
            val sceneWork = SceneWork()
            val scene = ImageComposeScene(width, 34, Density(1f), coroutineContext = kotlinx.coroutines.Dispatchers.Unconfined + sceneWork) {
                KeylapseTheme {
                    rememberBrowser(app)?.let { browser ->
                        val model = remember { EngineSwitchModel(app, progress) {} }
                        Box(Modifier.focusRequester(browser.focus).focusable()) { Playback(null, browser, model) }
                    }
                }
            }
            try {
                repeat(4) { scene.render().close() }
                return filled(scene, width)
            } finally {
                scene.close()
                sceneWork.awaitNone()
            }
        }
        val narrow = controls(640)
        val wide = controls(1600)
        assertEquals(2, narrow.size)
        // Squeezed text would make a choice narrower than it is with room to spare.
        assertEquals(wide.map { it.last - it.first }, narrow.map { it.last - it.first }, "narrow $narrow, wide $wide")
        assertTrue(narrow[0].first >= 14)
        assertTrue(narrow[0].last < narrow[1].first, "the controls overlap: $narrow")
        assertTrue(narrow[1].last <= 640 - 14)
    }

    @Test
    fun keyframeNumberText() {
        assertEquals("21/30", io.github.brianm998.keylapse.app.ui.shell.keyframeNumberText(20, 30))
        assertEquals("1/1", io.github.brianm998.keylapse.app.ui.shell.keyframeNumberText(0, 1))
        assertEquals("–/30", io.github.brianm998.keylapse.app.ui.shell.keyframeNumberText(-1, 30))
        assertEquals("", io.github.brianm998.keylapse.app.ui.shell.keyframeNumberText(-1, 0))
        assertEquals("88/30", io.github.brianm998.keylapse.app.ui.shell.keyframeNumberWidest(30))
    }

    @Test
    fun controlsKeepTheirPositionsWhileTheCurrentFrameMovesInBothModes() = runTestAndWait {
        val app = AppState(backgroundScope)
        val key = ControlKey("exposure", InterpolationKind.LINEAR, SettingValue.Numeric(0.0))
        val record = EngineRecord(version = "1", keyframes = KeyframeLayer(listOf(Keyframes(key,
            listOf(Keyframe(1, SettingValue.Numeric(1.0)), Keyframe(5, SettingValue.Numeric(2.0)))))))
        app.open(java.nio.file.Files.createTempDirectory("pb").resolve("t.keylapse"),
            Project("/photos/seq", (1..30).map { FrameRecord("f$it.ARW", 0, 0) }, EngineRef("rawtherapee", "1"),
                engines = mapOf("adobe" to record, "rawtherapee" to record)))
        val progress = kotlinx.coroutines.flow.MutableStateFlow(emptyMap<String, EngineProgress>())
        val sceneWork = SceneWork()
        val scene = ImageComposeScene(900, 34, Density(1f), coroutineContext = kotlinx.coroutines.Dispatchers.Unconfined + sceneWork) {
            KeylapseTheme {
                rememberBrowser(app)?.let { browser ->
                    val model = remember { EngineSwitchModel(app, progress) {} }
                    Box(Modifier.focusRequester(browser.focus).focusable()) { Playback(null, browser, model) }
                }
            }
        }
        try {
            fun settle() = repeat(4) { scene.render().close() }
            settle()
            for (filter in FrameFilter.entries) {
                app.setFrameFilter(filter)
                app.chooseFrame(1)
                settle()
                val first = filled(scene, 900)
                assertEquals(2, first.size, "$filter $first")
                for (frame in listOf(5, 3, 30, 1)) {
                    app.chooseFrame(frame)
                    settle()
                    assertEquals(first, filled(scene, 900), "$filter frame $frame")
                }
            }
        } finally {
            scene.close()
            sceneWork.awaitNone()
        }
    }

    private fun typed(scene: ImageComposeScene, text: String) {
        val source = java.awt.Canvas()
        for (c in text) {
            // A typed character: a text field reads it from the AWT KEY_TYPED event the key event carries.
            val awt = java.awt.event.KeyEvent(source, java.awt.event.KeyEvent.KEY_TYPED, 0L, 0, java.awt.event.KeyEvent.VK_UNDEFINED, c)
            scene.sendKeyEvent(androidx.compose.ui.input.key.KeyEvent(Key.Unknown, KeyEventType.Unknown, codePoint = c.code, nativeEvent = awt))
            repeat(2) { scene.render().close() }
        }
    }

    @Test
    fun goingToAFrameByNumberFromTheFrameIndex() = runTestAndWait {
        val app = AppState(backgroundScope)
        app.open(java.nio.file.Files.createTempDirectory("pb").resolve("t.keylapse"),
            Project("/photos/seq", (1..300).map { FrameRecord("f$it.ARW", 0, 0) }, EngineRef("fake", "1")))
        val viewer = io.github.brianm998.keylapse.app.ui.frame.Viewer(app, 300, backgroundScope)
        val sceneWork = SceneWork()
        val scene = ImageComposeScene(900, 34, Density(1f), coroutineContext = kotlinx.coroutines.Dispatchers.Unconfined + sceneWork) {
            KeylapseTheme {
                rememberBrowser(app)?.let { browser ->
                    Box(Modifier.onKeyEvent(browser::navigate).focusRequester(browser.focus).focusable()) { Playback(viewer, browser) }
                }
            }
        }
        try {
            fun settle() = repeat(4) { scene.render().close() }
            fun press(key: Key) {
                scene.sendKeyEvent(KeyEvent(key, KeyEventType.KeyDown))
                scene.sendKeyEvent(KeyEvent(key, KeyEventType.KeyUp))
                settle()
            }
            fun click(x: Int) {
                scene.sendPointerEvent(PointerEventType.Move, Offset(x.toFloat(), 17f))
                repeat(2) { scene.render().close() }
                scene.sendPointerEvent(PointerEventType.Press, Offset(x.toFloat(), 17f))
                scene.sendPointerEvent(PointerEventType.Release, Offset(x.toFloat(), 17f))
                settle()
            }
            // The number is found by what a click does: only on it does typing 200 and Return go to frame 200 (Return on a focused button would only click it).
            fun findNumber(): Int {
                for (x in 0 until 600 step 3) {
                    app.setCurrentFrame(5)
                    // The first button reads Pause while playing, which moves the number, so look for it in that state.
                    app.setPlayback(PlaybackState.PLAYING)
                    settle()
                    click(x)
                    typed(scene, "200")
                    press(Key.Enter)
                    if (app.currentFrame.value == 200) return x
                    press(Key.Escape)
                }
                fail("no number to click")
            }
            var numberX = 0
            fun openField() {
                app.setPlayback(PlaybackState.PLAYING)
                settle()
                click(numberX)
                assertEquals(PlaybackState.STOPPED, app.playback.value, "opening the field pauses")
            }
            fun cancelAnyEdit() { press(Key.Escape) }
            settle()
            app.setCurrentFrame(5)
            settle()
            numberX = findNumber()
            assertTrue(numberX > 100, "only the number opens the field: $numberX")
            app.setCurrentFrame(5)
            settle()
            openField()
            assertEquals(5, app.currentFrame.value, "opening the field must not move the frame")

            // Arrow keys, Home and End move the caret, not the frame, also at the ends of the text.
            val trace = mutableListOf<String>()
            for (key in listOf(Key.DirectionLeft, Key.DirectionLeft, Key.DirectionRight, Key.DirectionRight, Key.DirectionRight,
                Key.MoveHome, Key.MoveHome, Key.MoveEnd, Key.MoveEnd, Key.DirectionDown, Key.DirectionUp)) {
                press(key)
                trace += "$key=${app.currentFrame.value}"
            }
            assertEquals(5, app.currentFrame.value, "the frame moved: $trace")

            // The arrow keys moved the caret, so clear the field by hand; later fields show that typing replaces the number.
            press(Key.MoveEnd); press(Key.Backspace)
            typed(scene, "200")
            press(Key.Enter)
            assertEquals(200, app.currentFrame.value)
            // Focus is back with the browser: arrows move the frame again.
            press(Key.DirectionRight)
            assertEquals(201, app.currentFrame.value)

            // Above the last frame goes to the last; 0 goes to the first.
            openField(); typed(scene, "999"); press(Key.NumPadEnter)
            assertEquals(300, app.currentFrame.value)
            openField(); typed(scene, "0"); press(Key.Enter)
            assertEquals(1, app.currentFrame.value)

            // Escape, an empty field and a click elsewhere leave the frame alone and restore the label.
            app.setCurrentFrame(7)
            openField(); typed(scene, "50"); press(Key.Escape)
            assertEquals(7, app.currentFrame.value)
            openField(); press(Key.Backspace); press(Key.Enter)
            assertEquals(7, app.currentFrame.value)
            openField(); typed(scene, "50")
            click(20) // the Play button, far from the number
            assertEquals(7, app.currentFrame.value)
            // Letters are not accepted.
            openField(); typed(scene, "x"); press(Key.Enter)
            assertEquals(7, app.currentFrame.value)
            press(Key.DirectionRight)
            assertEquals(8, app.currentFrame.value)
            cancelAnyEdit()
        } finally {
            scene.close()
        }
    }
}
