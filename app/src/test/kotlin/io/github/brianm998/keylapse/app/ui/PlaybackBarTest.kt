package io.github.brianm998.keylapse.app.ui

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
import kotlinx.coroutines.test.runTest
import kotlin.test.*

@OptIn(ExperimentalComposeUiApi::class, androidx.compose.ui.InternalComposeUiApi::class)
class PlaybackBarTest {
    @Test
    fun selectorStaysVisibleAndClickableAtTheMinimumWindowWidth() = runTest {
        val app = AppState(backgroundScope)
        app.open(java.nio.file.Files.createTempDirectory("pb").resolve("t.keylapse"),
            Project("/photos/seq", (1..30).map { FrameRecord("f$it.ARW", 0, 0) }, EngineRef("fake", "1")))
        val scene = ImageComposeScene(640, 34, Density(1f)) {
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
    fun engineControlFollowsWhichEnginesAreSetUpAndTheirCountsAndSwitches() = runTest {
        val app = AppState(backgroundScope)
        val file = java.nio.file.Files.createTempDirectory("pb").resolve("t.keylapse")
        app.open(file, twoEngines(second = false))
        val progress = kotlinx.coroutines.flow.MutableStateFlow(
            mapOf("rawtherapee" to EngineProgress(30, 0, 0), "adobe" to EngineProgress(30, 0, 0)),
        )
        val history = app.history.value?.entries?.size
        val scene = ImageComposeScene(900, 34, Density(1f)) {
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
        }
    }

    @Test
    fun narrowBarWithBothCountsAndTheKeyframeCountShowsNothingClippedOrOverlapping() = runTest {
        val app = AppState(backgroundScope)
        app.open(java.nio.file.Files.createTempDirectory("pb").resolve("t.keylapse"), twoEngines(832))
        app.setFrameFilter(FrameFilter.KEYFRAMES)
        val progress = kotlinx.coroutines.flow.MutableStateFlow(
            mapOf("rawtherapee" to EngineProgress(412, 420, 0), "adobe" to EngineProgress(18, 800, 0)),
        )
        fun controls(width: Int): List<IntRange> {
            val scene = ImageComposeScene(width, 34, Density(1f)) {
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
}
