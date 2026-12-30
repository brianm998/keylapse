package io.github.brianm998.keylapse.app.ui

import io.github.brianm998.keylapse.app.state.AppState
import io.github.brianm998.keylapse.app.state.EditCommand
import io.github.brianm998.keylapse.app.ui.grid.*
import io.github.brianm998.keylapse.core.*
import io.github.brianm998.keylapse.engine.ControlSpec
import io.github.brianm998.keylapse.engine.SharedControl
import io.github.brianm998.keylapse.project.*
import kotlinx.coroutines.test.runTest
import kotlin.test.*

class GridLayoutTest {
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
        engines = mapOf("fake" to io.github.brianm998.keylapse.project.EngineRecord(keyframes = KeyframeLayer(listOf(
            track(temperature, 2 to 4000.0, 9 to 7000.0),
            track(tintSpec, 5 to if (tintSpec === green) 1.2 else 10.0, 14 to if (tintSpec === green) 0.8 else -5.0),
            track(exposure, 20 to 1.0),
        )))),
    )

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
            app.undo()
            assertFalse(at(6).temperatureKeyframe)
            app.redo()
            assertEquals(5000.0, at(6).temperature!!, 1e-6)
        }
    }
}
