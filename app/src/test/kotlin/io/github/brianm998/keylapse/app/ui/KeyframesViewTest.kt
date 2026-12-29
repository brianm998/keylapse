package io.github.brianm998.keylapse.app.ui

import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.unit.Density
import io.github.brianm998.keylapse.app.state.AppState
import io.github.brianm998.keylapse.app.state.EditCommand
import io.github.brianm998.keylapse.app.state.ViewMode
import io.github.brianm998.keylapse.app.theme.KeylapseTheme
import io.github.brianm998.keylapse.app.thumbs.FrameBrowser
import io.github.brianm998.keylapse.app.thumbs.rememberBrowser
import io.github.brianm998.keylapse.app.ui.keyframes.*
import io.github.brianm998.keylapse.core.*
import io.github.brianm998.keylapse.engine.ControlSpec
import io.github.brianm998.keylapse.engine.SharedControl
import io.github.brianm998.keylapse.project.*
import kotlinx.coroutines.test.runTest
import kotlin.test.*

@OptIn(ExperimentalComposeUiApi::class, androidx.compose.ui.InternalComposeUiApi::class)
class KeyframesViewTest {
    private val aspect = 1.5f
    private val min = MIN_PHOTO_WIDTH

    private fun assertFitsWithoutOverlap(count: Int, width: Float, height: Float) {
        val l = keyframesLayout(count, aspect, width, height, min)
        assertFalse(l.scrolls, "$count photos scroll")
        assertTrue(l.columns * l.width <= width + 0.01f, "$count photos wider than the window")
        assertTrue(l.rows(count) * l.height <= height + 0.01f, "$count photos taller than the window")
        assertEquals(aspect, l.width / l.height, 1e-3f)
        assertTrue(l.width >= min)
    }

    @Test
    fun fewPhotosFillTheWindowWithoutScrolling() {
        for (count in listOf(1, 2, 5, 12)) assertFitsWithoutOverlap(count, 1000f, 700f)
        // Two photos stacked (525 wide) beat two side by side (500 wide) in this window.
        val two = keyframesLayout(2, aspect, 1000f, 700f, min)
        assertEquals(1, two.columns)
        assertEquals(525f, two.width, 0.01f)
        // In a wide, short window they sit side by side.
        assertEquals(2, keyframesLayout(2, aspect, 1000f, 300f, min).columns)
    }

    @Test
    fun manyPhotosScrollAtTheMinimumSize() {
        val l = keyframesLayout(200, aspect, 1000f, 700f, min)
        assertTrue(l.scrolls)
        assertEquals(1000 / min.toInt(), l.columns)
        assertTrue(l.width >= min && l.width < min * 1.3f)
        assertEquals(aspect, l.width / l.height, 1e-3f)
        assertTrue(l.rows(200) * l.height > 700f)
    }

    @Test
    fun degenerateInputsGiveALayout() {
        assertFalse(keyframesLayout(0, aspect, 1000f, 700f, min).scrolls)
        assertEquals(1, keyframesLayout(3, aspect, 100f, 100f, min).columns)
        assertTrue(keyframesLayout(3, 0f, 1000f, 700f, min).height > 0f)
    }

    private val temperature = ControlSpec("Temperature", SharedControl.TEMPERATURE, "Temperature", 2000.0, 12000.0, 5500.0, 50.0, InterpolationKind.MIRED)
    private val tint = ControlSpec("Tint", SharedControl.TINT, "Tint", -50.0, 50.0, 0.0, 1.0, InterpolationKind.LINEAR)
    private val green = ControlSpec("Green", SharedControl.TINT, "Tint", 0.02, 10.0, 1.0, 0.01, InterpolationKind.LINEAR)
    private val exposure = ControlSpec("Exposure", SharedControl.EXPOSURE, "Exposure", -5.0, 5.0, 0.0, 0.01, InterpolationKind.LINEAR)

    private fun track(spec: ControlSpec, vararg keys: Pair<Int, Double>) =
        Keyframes(io.github.brianm998.keylapse.app.ui.right.ControlsModel.key(spec), keys.map { Keyframe(it.first, SettingValue.Numeric(it.second)) })

    private fun project(tintSpec: ControlSpec, count: Int = 30) = Project(
        "/photos/seq", (1..count).map { FrameRecord("f$it.ARW", 0, 0) }, EngineRef("fake", "1"),
        keyframesByEngine = mapOf("fake" to KeyframeLayer(listOf(
            track(temperature, 2 to 4000.0, 9 to 7000.0),
            track(tintSpec, 5 to if (tintSpec === green) 1.2 else 10.0, 14 to if (tintSpec === green) 0.8 else -5.0),
            track(exposure, 20 to 1.0),
        ))),
    )

    @Test
    fun whiteBalanceFramesFollowTheSharedControlsOnly() {
        for (t in listOf(tint, green)) {
            val p = project(t)
            val controls = listOf(exposure, temperature, t)
            assertEquals(listOf(2, 5, 9, 14), whiteBalanceFrames(p.keyframes, controls))
            assertEquals(listOf(2, 5, 9, 14, 20), (0 until keyframesShown(p, controls, true).size).map { keyframesShown(p, controls, true).frameAt(it) })
            assertEquals(4, keyframesShown(p, controls, false).size)
        }
        assertEquals(emptyList(), whiteBalanceFrames(project(tint).keyframes, emptyList()))
    }

    @Test
    fun captionsAreTheResolvedValuesInBothEnginesAndFollowEditsUndoAndRedo() = runTest {
        for (t in listOf(tint, green)) {
            val app = AppState(backgroundScope)
            app.open(java.nio.file.Files.createTempDirectory("kf").resolve("t.keylapse"), project(t))
            val controls = listOf(exposure, temperature, t)
            fun at(frame: Int) = whiteBalanceAt(app.sequence.value!!.project, controls, frame)
            val first = at(2)
            assertEquals(4000.0, first.temperature!!, 1e-6)
            assertTrue(first.temperatureKeyframe)
            assertFalse(first.tintKeyframe)
            // Before the first tint keyframe the tint holds its first value, and it is not keyframed here.
            assertEquals(if (t === green) 1.2 else 10.0, first.tint!!, 1e-6)
            val between = at(6)
            assertFalse(between.temperatureKeyframe)
            assertTrue(between.temperature!! in 4000.0..7000.0)
            // The same value the sliders show for that frame.
            val model = io.github.brianm998.keylapse.app.ui.right.ControlsModel(app.sequence.value!!.project, controls, 6)
            assertEquals(model.state(temperature).value, between.temperature!!, 1e-6)
            assertEquals(model.state(t).value, between.tint!!, 1e-6)
            // An edit on a frame that is not a keyframe adds one there; undo and redo move the caption.
            val key = io.github.brianm998.keylapse.app.ui.right.ControlsModel.key(temperature)
            app.execute(EditCommand.AddKeyframe(key, 6, SettingValue.Numeric(5000.0)))
            assertTrue(at(6).temperatureKeyframe)
            assertEquals(5000.0, at(6).temperature!!, 1e-6)
            assertTrue(6 in keyframesShown(app.sequence.value!!.project, controls, false))
            app.undo()
            assertFalse(at(6).temperatureKeyframe)
            assertFalse(6 in keyframesShown(app.sequence.value!!.project, controls, false))
            app.redo()
            assertEquals(5000.0, at(6).temperature!!, 1e-6)
        }
    }

    private class Rig(val scene: ImageComposeScene, val app: AppState, private val holder: Array<FrameBrowser?>) {
        val browser: FrameBrowser get() = holder[0]!!
        fun draw() = repeat(4) { scene.render().close() }
        fun press(key: Key) {
            scene.sendKeyEvent(KeyEvent(key, KeyEventType.KeyDown))
            scene.sendKeyEvent(KeyEvent(key, KeyEventType.KeyUp))
            draw()
        }
        fun click(x: Float, y: Float, times: Int = 1) {
            repeat(times) {
                scene.sendPointerEvent(PointerEventType.Press, Offset(x, y))
                scene.sendPointerEvent(PointerEventType.Release, Offset(x, y))
            }
            draw()
        }
    }

    private fun withView(app: AppState, controls: List<ControlSpec>, width: Int = 900, height: Int = 400, body: (Rig) -> Unit) {
        val holder = arrayOfNulls<FrameBrowser>(1)
        val scene = ImageComposeScene(width, height, Density(1f)) {
            KeylapseTheme {
                val browser = rememberBrowser(app)!!
                holder[0] = browser
                Box(Modifier.focusRequester(browser.focus).onKeyEvent(browser::navigate).focusable()) {
                    KeyframesView(browser, controls)
                }
            }
        }
        val rig = Rig(scene, app, holder)
        try {
            rig.draw()
            body(rig)
        } finally {
            scene.close()
        }
    }

    @Test
    fun arrowKeysHomeEndAndClicksWorkOnTheShownPhotos() = runTest {
        val app = AppState(backgroundScope)
        app.open(java.nio.file.Files.createTempDirectory("kf").resolve("t.keylapse"), project(tint))
        app.setViewMode(ViewMode.KEYFRAMES)
        withView(app, listOf(exposure, temperature, tint)) { rig ->
            assertEquals(listOf(2, 5, 9, 14), rig.browser.overview.sorted())
            // Frame 1 is not shown: Right goes to the nearest shown frame after it.
            rig.press(Key.DirectionRight)
            assertEquals(2, app.currentFrame.value)
            rig.press(Key.DirectionRight)
            assertEquals(5, app.currentFrame.value)
            rig.press(Key.DirectionLeft)
            assertEquals(2, app.currentFrame.value)
            rig.press(Key.MoveEnd)
            assertEquals(14, app.currentFrame.value)
            rig.press(Key.MoveHome)
            assertEquals(2, app.currentFrame.value)
            // From a hidden frame, Left and Right pick the nearest shown one on that side.
            app.chooseFrame(7); rig.draw()
            rig.press(Key.DirectionLeft)
            assertEquals(5, app.currentFrame.value)
            app.chooseFrame(7); rig.draw()
            rig.press(Key.DirectionRight)
            assertEquals(9, app.currentFrame.value)
            // Down moves by a row of the layout: 4 photos in 2 columns.
            val layout = keyframesLayout(4, 1.5f, 900f, 400f - 40f, MIN_PHOTO_WIDTH)
            assertEquals(2, layout.columns)
            app.chooseFrame(2); rig.draw()
            rig.press(Key.DirectionDown)
            assertEquals(9, app.currentFrame.value)
            rig.press(Key.DirectionUp)
            assertEquals(2, app.currentFrame.value)
            // A click makes the photo current and keeps the view; a double click opens Frame.
            val top = 40f + layout.height / 2
            val left = (900f - 2 * layout.width) / 2
            rig.click(left + layout.width * 1.5f, top)
            assertEquals(5, app.currentFrame.value)
            assertEquals(ViewMode.KEYFRAMES, app.viewMode.value)
            rig.click(left + layout.width * 0.5f, top, times = 2)
            assertEquals(2, app.currentFrame.value)
            assertEquals(ViewMode.FRAME, app.viewMode.value)
        }
    }

    @Test
    fun allKeyframesSwitchAddsOtherControlsAndEmptyStatesDoNotCrash() = runTest {
        val app = AppState(backgroundScope)
        app.open(java.nio.file.Files.createTempDirectory("kf").resolve("t.keylapse"), project(tint))
        withView(app, listOf(exposure, temperature, tint)) { rig ->
            rig.browser.overviewAll = true
            rig.draw()
            assertEquals(listOf(2, 5, 9, 14, 20), rig.browser.overview.sorted())
            rig.browser.overviewAll = false
            rig.draw()
            assertEquals(4, rig.browser.overview.size)
        }
        // Keyframes that have nothing to do with white balance only: the default list is empty, the switch is offered.
        val app2 = AppState(backgroundScope)
        app2.open(java.nio.file.Files.createTempDirectory("kf").resolve("t.keylapse"), project(tint).let {
            it.copy(keyframesByEngine = mapOf("fake" to KeyframeLayer(listOf(track(exposure, 3 to 1.0)))))
        })
        withView(app2, listOf(exposure, temperature, tint)) { rig ->
            assertTrue(rig.browser.overview.isEmpty())
            rig.browser.overviewAll = true
            rig.draw()
            assertEquals(setOf(3), rig.browser.overview)
        }
        // No keyframes at all.
        val app3 = AppState(backgroundScope)
        app3.open(java.nio.file.Files.createTempDirectory("kf").resolve("t.keylapse"),
            project(tint).copy(keyframesByEngine = emptyMap()))
        withView(app3, emptyList()) { rig -> assertTrue(rig.browser.overview.isEmpty()) }
    }

    @Test
    fun switchingViewsKeepsFrameSelectionAndFilter() = runTest {
        val app = AppState(backgroundScope)
        app.open(java.nio.file.Files.createTempDirectory("kf").resolve("t.keylapse"), project(tint))
        app.chooseFrame(9)
        app.setSelection(setOf(5, 9))
        app.setFrameFilter(io.github.brianm998.keylapse.app.state.FrameFilter.KEYFRAMES)
        for (mode in listOf(ViewMode.KEYFRAMES, ViewMode.GRID, ViewMode.KEYFRAMES)) app.setViewMode(mode)
        assertEquals(9, app.currentFrame.value)
        assertEquals(setOf(5, 9), app.selection.value.frames)
        assertEquals(io.github.brianm998.keylapse.app.state.FrameFilter.KEYFRAMES, app.frameFilter.value)
    }
}
