package io.github.brianm998.keylapse.app.ui

import io.github.brianm998.keylapse.app.SceneWork
import io.github.brianm998.keylapse.app.runTestAndWait
import io.github.brianm998.keylapse.app.settleScene

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.foundation.focusable
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import io.github.brianm998.keylapse.app.state.AppState
import io.github.brianm998.keylapse.app.state.EditCommand
import io.github.brianm998.keylapse.app.theme.KeylapseTheme
import io.github.brianm998.keylapse.app.thumbs.rememberBrowser
import io.github.brianm998.keylapse.app.thumbs.resolvedSettings
import io.github.brianm998.keylapse.app.ui.curves.*
import io.github.brianm998.keylapse.app.ui.strip.FrameAxis
import io.github.brianm998.keylapse.app.ui.strip.ThumbnailStrip
import io.github.brianm998.keylapse.app.ui.strip.stripPitch
import io.github.brianm998.keylapse.core.*
import io.github.brianm998.keylapse.engine.ControlSpec
import io.github.brianm998.keylapse.project.*
import androidx.compose.runtime.State
import androidx.compose.runtime.snapshots.Snapshot
import java.awt.image.BufferedImage
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import javax.swing.SwingUtilities
import kotlin.concurrent.thread
import org.jetbrains.skia.Bitmap
import io.github.brianm998.keylapse.core.deflicker.*
import io.github.brianm998.keylapse.render.deflicker.measurePreview
import kotlin.system.measureNanoTime
import kotlin.test.*

@OptIn(ExperimentalComposeUiApi::class, androidx.compose.ui.InternalComposeUiApi::class)
class CurvesTest {
    private val wb = ControlKey("wb", InterpolationKind.MIRED, SettingValue.Numeric(5500.0))
    private val spec = ControlSpec("Temperature", null, "WB", 2000.0, 12000.0, 5500.0, 50.0, InterpolationKind.MIRED, cliName = "wb")

    private fun project(count: Int, vararg keys: Pair<Int, Double>) = Project(
        "/photos/seq", (1..count).map { FrameRecord("f$it.ARW", 0, 0) }, EngineRef("fake", "1"),
        engines = mapOf("fake" to io.github.brianm998.keylapse.project.EngineRecord(keyframes = KeyframeLayer(
            listOf(Keyframes(wb, keys.map { Keyframe(it.first, SettingValue.Numeric(it.second)) })),
        ))),
    )

    @Test
    fun temperatureFollowsMiredInterpolationFromTheResolver() {
        val resolved = project(3, 1 to 2000.0, 3 to 6000.0).resolvedSettings(listOf(spec))
        val s = curveSeries(3, emptyList(), emptyMap(), resolved, mapOf("wb" to "Temperature"), mapOf("wb" to setOf(1, 3)))
            .single { it.id == "setting:wb" }
        assertEquals(1e6 / ((1e6 / 2000 + 1e6 / 6000) / 2), s.values[1], 1.0)
        assertTrue(s.values[1] < 3100)
        assertEquals(setOf(1, 3), s.keyframes)
    }

    @Test
    fun framesWithoutMeasurementLeaveGaps() {
        val infos = listOf(FrameInfo("a", iso = 100, shutterSeconds = 1.0, aperture = 1.0), null,
            FrameInfo("c", iso = 200, shutterSeconds = 1.0, aperture = 1.0))
        val series = curveSeries(3, infos, mapOf(1 to 0.0, 3 to -2.0), emptyList(), emptyMap(), emptyMap())
        val exposure = series.single { it.id == EXPOSURE }
        assertEquals(0.0, exposure.values[0])
        assertTrue(exposure.values[1].isNaN())
        assertEquals(-1.0, exposure.values[2])
        val luminance = series.single { it.id == LUMINANCE }
        assertTrue(luminance.values[1].isNaN())
        val runs = luminance.runs(FrameAxis(1, 0, 100, 3), 300f)
        assertEquals(listOf(listOf(1), listOf(3)), runs.map { r -> r.map { it.frame } })
        assertEquals(50f, runs[0][0].x)
    }

    @Test
    fun robustPreviewDropsClippedHighlightsAndMarksDarkAreas() {
        val image = BufferedImage(8, 4, BufferedImage.TYPE_INT_RGB)
        for (x in 0..3) for (y in 0..3) image.setRGB(x, y, if (x == 0) 0xFFFFFF else 0xBCBCBC)
        val file = java.nio.file.Files.createTempFile("light", ".png")
        try {
            javax.imageio.ImageIO.write(image, "png", file.toFile())
            assertEquals(-1.0, (measurePreview(file, 8) as Luminance.Value).ev, 0.02)
            assertIs<Luminance.Insufficient>(measurePreview(file, 8, RelativeArea(0.5, 0.0, 1.0, 1.0)))
        } finally {
            java.nio.file.Files.delete(file)
        }
    }

    @Test
    fun smoothingOnlyChangesTargetAndAllLinesShareOneScale() {
        val before = mapOf(1 to -1.0, 2 to -3.0, 3 to -1.0)
        val after = before.mapValues { -2.0 }
        val analysis = DeflickerAnalysis(before, Smoothing.Fixed(1), null, DeflickerState.CONVERGED, before = before, after = after)
        val lines = lightCurves(4, emptyMap(), analysis, Smoothing.Fixed(9))
        assertContentEquals(before.values.toList(), lines[0].values.take(3))
        assertTrue(lines[1].values[1] > -3.0)
        assertEquals(0.5, lines[2].unit(2))
        assertTrue(lines.all { it.values.last().isNaN() })
    }

    @Test
    fun withoutAnAnalysisOrOffsetsThereIsOneBrightnessLineAndANote() {
        val lines = lightCurves(3, mapOf(1 to -1.0, 2 to -2.0), null, Smoothing.Fixed(9))
        assertEquals(listOf(LUMINANCE), lines.map { it.id })
        assertEquals("Brightness", lines.single().label)
        assertEquals("Deflicker not run", deflickerNote(null, false))
        val all = curveSeries(3, emptyList(), mapOf(1 to -1.0), emptyList(), emptyMap(), emptyMap())
        assertTrue(all.none { it.id == "target" || it.id == "after" })
    }

    @Test
    fun withAnAnalysisThereAreBeforeTargetAndAfterAndNoNote() {
        val m = mapOf(1 to -1.0, 2 to -3.0, 3 to -1.0)
        val analysis = DeflickerAnalysis(m, Smoothing.Fixed(1), null, DeflickerState.CONVERGED, before = m, after = m)
        val lines = lightCurves(3, emptyMap(), analysis, Smoothing.Fixed(1), hasOffsets = true)
        assertEquals(listOf(LUMINANCE, "target", "after"), lines.map { it.id })
        assertEquals(listOf("Before", "Target", "After"), lines.map { it.label })
        assertNull(deflickerNote(analysis, true))
    }

    @Test
    fun offsetsWithoutAnAnalysisShowBrightnessAndSayNoMeasurementsWereSaved() {
        val lines = lightCurves(3, mapOf(1 to -1.0), null, Smoothing.DEFAULT, hasOffsets = true)
        assertEquals(listOf(LUMINANCE), lines.map { it.id })
        assertEquals("Deflicker applied, no measurements saved", deflickerNote(null, true))
    }

    private fun amountOf(layer: DeflickerLayer, analysis: DeflickerAnalysis? = null, keyed: Boolean = false) =
        curveSeries(4, emptyList(), emptyMap(), emptyList(), if (keyed) mapOf("wb" to "Temperature") else emptyMap(),
            if (keyed) mapOf("wb" to setOf(1)) else emptyMap(), analysis, Smoothing.DEFAULT, layer)

    @Test
    fun deflickerAmountHasTheSavedValuesItsOwnScaleAndComesLast() {
        val m = mapOf(1 to -1.0, 2 to -2.0, 3 to -1.0, 4 to -1.0)
        val analysis = DeflickerAnalysis(m, Smoothing.DEFAULT, null, DeflickerState.CONVERGED, before = m, after = m)
        val without = amountOf(DeflickerLayer(), analysis, keyed = true)
        val with = amountOf(DeflickerLayer(mapOf(1 to 0.04, 3 to 0.3)), analysis, keyed = true)
        assertTrue(without.none { it.id == DEFLICKER_AMOUNT })
        assertEquals(without.map { it.id }, with.dropLast(1).map { it.id })
        assertEquals(without.map { it.scaleText() }, with.dropLast(1).map { it.scaleText() })
        val s = with.last()
        assertEquals(DEFLICKER_AMOUNT, s.id)
        assertContentEquals(doubleArrayOf(0.04, 0.0, 0.3, 0.0), s.values)
        assertTrue(s.keyframes.isEmpty())
        assertEquals(0.0, s.min); assertEquals(0.3, s.max)
        assertEquals("0.00 to 0.30 EV", s.scaleText())
        val negative = amountOf(DeflickerLayer(mapOf(2 to -0.05))).last()
        assertEquals(-0.05, negative.min); assertEquals(0.0, negative.max)
        assertTrue(negative.unitOf(0.0) in 0.0..1.0)
    }

    @Test
    fun deflickerAmountStaysWithoutKeyframesOrAnAnalysis() {
        val layer = DeflickerLayer(mapOf(2 to 0.1))
        assertTrue(amountOf(layer).any { it.id == DEFLICKER_AMOUNT })
        val stale = DeflickerAnalysis(mapOf(1 to -1.0), Smoothing.DEFAULT, null, DeflickerState.CONVERGED,
            before = mapOf(1 to -1.0), after = mapOf(1 to -1.0))
        assertTrue(amountOf(layer, stale).any { it.id == DEFLICKER_AMOUNT })
        assertTrue(amountOf(DeflickerLayer()).none { it.id == DEFLICKER_AMOUNT })
    }

    @Test
    fun deflickerAmountFollowsRunClearUndoAndRedo() = runTestAndWait {
        val app = AppState(backgroundScope)
        app.open(java.nio.file.Files.createTempDirectory("curves").resolve("t.keylapse"), project(3))
        fun has() = app.sequence.value!!.project.let { p ->
            curveSeries(3, emptyList(), emptyMap(), emptyList(), emptyMap(), emptyMap(), p.analysis, Smoothing.DEFAULT, p.deflicker)
        }.any { it.id == DEFLICKER_AMOUNT }
        assertFalse(has())
        val m = mapOf(1 to -1.0, 2 to -2.0, 3 to -1.0)
        app.execute(EditCommand.ApplyDeflicker(DeflickerLayer(mapOf(1 to 0.1)),
            DeflickerAnalysis(m, Smoothing.Fixed(5), null, DeflickerState.CONVERGED, before = m, after = m)))
        assertTrue(has())
        app.execute(EditCommand.ClearDeflicker); assertFalse(has())
        app.undo(); assertTrue(has())
        app.undo(); assertFalse(has())
        app.redo(); assertTrue(has())
    }

    @Test
    fun deflickerAmountLegendDrawsOffscreenAndSurvivesLegendClicks() = runTestAndWait {
        val app = AppState(backgroundScope)
        app.open(java.nio.file.Files.createTempDirectory("curves").resolve("t.keylapse"), project(20))
        val m = (1..20).associateWith { -1.0 }
        app.execute(EditCommand.ApplyDeflicker(DeflickerLayer(mapOf(3 to 0.25)),
            DeflickerAnalysis(m, Smoothing.Fixed(5), null, DeflickerState.CONVERGED, before = m, after = m)))
        val sceneWork = SceneWork()
        val scene = ImageComposeScene(1400, 200, Density(1f), coroutineContext = kotlinx.coroutines.Dispatchers.Unconfined + sceneWork) {
            KeylapseTheme { CurvesStrip(app, LazyListState(), 80.dp, 120.dp, emptyMap(), null, listOf(spec)) }
        }
        try {
            repeat(3) { scene.render().close() }
            // The legend entry is the first text after the others; press its left part twice (hide, show) and draw each time.
            for (x in listOf(1300f, 1300f)) {
                scene.sendPointerEvent(PointerEventType.Press, Offset(x, 10f))
                scene.sendPointerEvent(PointerEventType.Release, Offset(x, 10f))
                repeat(2) { scene.render().close() }
            }
        } finally {
            scene.close()
            sceneWork.awaitNone()
        }
    }

    @Test
    fun runClearUndoAndRedoSwitchTheCase() = runTestAndWait {
        val app = AppState(backgroundScope)
        app.open(java.nio.file.Files.createTempDirectory("curves").resolve("t.keylapse"), project(3))
        fun note() = app.sequence.value!!.project.let { deflickerNote(it.analysis, it.deflicker.offsets.isNotEmpty()) }
        assertEquals("Deflicker not run", note())
        val m = mapOf(1 to -1.0, 2 to -2.0, 3 to -1.0)
        app.execute(EditCommand.ApplyDeflicker(DeflickerLayer(mapOf(1 to 0.1)),
            DeflickerAnalysis(m, Smoothing.Fixed(5), null, DeflickerState.CONVERGED, before = m, after = m)))
        assertNull(note())
        app.execute(EditCommand.ClearDeflicker)
        assertEquals("Deflicker not run", note())
        app.undo(); assertNull(note())
        app.undo(); assertEquals("Deflicker not run", note())
        app.redo(); assertNull(note())
    }

    @Test
    fun theStripWithoutARunShowsTheNoteOffscreen() = runTestAndWait {
        val app = AppState(backgroundScope)
        app.open(java.nio.file.Files.createTempDirectory("curves").resolve("t.keylapse"), project(20))
        val sceneWork = SceneWork()
        val scene = ImageComposeScene(900, 200, Density(1f), coroutineContext = kotlinx.coroutines.Dispatchers.Unconfined + sceneWork) {
            KeylapseTheme { CurvesStrip(app, LazyListState(), 80.dp, 120.dp, emptyMap(), null, listOf(spec)) }
        }
        try {
            repeat(3) { scene.render().close() }
            val image = scene.render()
            assertTrue(image.width == 900)
            image.close()
        } finally {
            scene.close()
            sceneWork.awaitNone()
        }
    }

    @Test
    fun axisMatchesTheThumbnailsAtSeveralZoomLevelsAndClickSelectsAFrame() = runTestAndWait {
        val app = AppState(backgroundScope)
        val dir = java.nio.file.Files.createTempDirectory("curves")
        app.open(dir.resolve("t.keylapse"), project(2000, 1 to 3000.0, 1500 to 6000.0))
        app.setFrameFilter(io.github.brianm998.keylapse.app.state.FrameFilter.ALL)
        app.setCurrentFrame(1)
        for (stripHeight in listOf(60.dp, 100.dp, 160.dp)) {
            val state = LazyListState()
            val sceneWork = SceneWork()
            val scene = ImageComposeScene(900, 400, Density(1f), coroutineContext = kotlinx.coroutines.Dispatchers.Unconfined + sceneWork) {
                KeylapseTheme {
                    val browser = rememberBrowser(app)!!
                    Column(Modifier.focusRequester(browser.focus).focusable()) {
                        CurvesStrip(app, state, stripHeight, 120.dp, emptyMap(), null, listOf(spec))
                        ThumbnailStrip(browser, stripHeight, state)
                    }
                }
            }
            try {
                repeat(3) { scene.render().close() }
                state.dispatchRawDelta(1234f)
                repeat(3) { scene.render().close() }
                val pitch = stripPitch(stripHeight).value.toInt()
                val axis = FrameAxis(state.firstVisibleItemIndex + 1, state.firstVisibleItemScrollOffset, pitch, 2000)
                assertTrue(state.layoutInfo.visibleItemsInfo.size > 2)
                for (item in state.layoutInfo.visibleItemsInfo) {
                    assertEquals(item.offset + pitch / 2f, axis.center(item.index + 1), 0.01f, "frame ${item.index + 1} at $stripHeight")
                }
                // The curves occupy the top 120 dp, below the toggle row: press a point of the plot.
                val target = state.layoutInfo.visibleItemsInfo[3].index + 1
                val at = Offset(axis.center(target), 90f)
                scene.sendPointerEvent(PointerEventType.Press, at)
                scene.sendPointerEvent(PointerEventType.Release, at)
                repeat(4) { scene.render().close() }
                assertEquals(target, app.currentFrame.value, "click at $stripHeight")
            } finally {
                scene.close()
                sceneWork.awaitNone()
            }
        }
    }

    @Test
    fun filteredCurvesLineUpWithTheFilteredThumbnailsAndClickChoosesThem() = runTestAndWait {
        val app = AppState(backgroundScope)
        val dir = java.nio.file.Files.createTempDirectory("curves")
        val keys = (1..2000 step 100).toList()
        app.open(dir.resolve("t.keylapse"), project(2000, *keys.map { it to 3000.0 + it }.toTypedArray()))
        app.setFrameFilter(io.github.brianm998.keylapse.app.state.FrameFilter.KEYFRAMES)
        val stripHeight = 100.dp
        val state = LazyListState()
        val sceneWork = SceneWork()
        val scene = ImageComposeScene(900, 400, Density(1f), coroutineContext = kotlinx.coroutines.Dispatchers.Unconfined + sceneWork) {
            KeylapseTheme {
                val browser = rememberBrowser(app)!!
                Column(Modifier.focusRequester(browser.focus).focusable()) {
                    CurvesStrip(app, state, stripHeight, 120.dp, emptyMap(), null, listOf(spec))
                    ThumbnailStrip(browser, stripHeight, state)
                }
            }
        }
        try {
            repeat(3) { scene.render().close() }
            state.dispatchRawDelta(500f)
            repeat(3) { scene.render().close() }
            val pitch = stripPitch(stripHeight).value.toInt()
            val shown = io.github.brianm998.keylapse.app.ui.strip.ShownFrames.of(keys, 2000)
            val axis = FrameAxis(state.firstVisibleItemIndex + 1, state.firstVisibleItemScrollOffset, pitch, shown)
            assertTrue(state.layoutInfo.visibleItemsInfo.size > 2)
            for (item in state.layoutInfo.visibleItemsInfo) {
                assertEquals(item.offset + pitch / 2f, axis.center(keys[item.index]), 0.01f)
            }
            val target = keys[state.layoutInfo.visibleItemsInfo[2].index]
            val at = Offset(axis.center(target), 90f)
            scene.sendPointerEvent(PointerEventType.Press, at)
            scene.sendPointerEvent(PointerEventType.Release, at)
            repeat(4) { scene.render().close() }
            assertEquals(target, app.currentFrame.value)
        } finally {
            scene.close()
            sceneWork.awaitNone()
        }
    }

    @Test
    fun curvesDrawWithNoKeyframesInTheFilter() = runTestAndWait {
        val app = AppState(backgroundScope)
        val dir = java.nio.file.Files.createTempDirectory("curves")
        app.open(dir.resolve("t.keylapse"), project(20))
        app.setFrameFilter(io.github.brianm998.keylapse.app.state.FrameFilter.KEYFRAMES)
        val sceneWork = SceneWork()
        val scene = ImageComposeScene(900, 300, Density(1f), coroutineContext = kotlinx.coroutines.Dispatchers.Unconfined + sceneWork) {
            KeylapseTheme { CurvesStrip(app, LazyListState(), 80.dp, 200.dp, emptyMap(), null, listOf(spec)) }
        }
        try {
            repeat(3) { scene.render().close() }
            scene.sendPointerEvent(PointerEventType.Press, Offset(100f, 150f))
            scene.sendPointerEvent(PointerEventType.Release, Offset(100f, 150f))
            repeat(2) { scene.render().close() }
            assertEquals(1, app.currentFrame.value)
        } finally {
            scene.close()
            sceneWork.awaitNone()
        }
    }

    @Test
    fun drawsTwoThousandFramesQuickly() = runTestAndWait {
        val app = AppState(backgroundScope)
        val dir = java.nio.file.Files.createTempDirectory("curves")
        app.open(dir.resolve("t.keylapse"), project(2000, 1 to 3000.0, 1500 to 6000.0))
        app.setFrameFilter(io.github.brianm998.keylapse.app.state.FrameFilter.ALL)
        app.setCurrentFrame(1)
        val state = LazyListState()
        val sceneWork = SceneWork()
        val scene = ImageComposeScene(900, 300, Density(1f), coroutineContext = kotlinx.coroutines.Dispatchers.Unconfined + sceneWork) {
            KeylapseTheme { CurvesStrip(app, state, 80.dp, 200.dp, emptyMap(), null, listOf(spec)) }
        }
        try {
            repeat(5) { scene.render().close() }
            val times = List(60) { measureNanoTime { app.setCurrentFrame(it + 1); scene.render().close() } / 1e6 }.drop(10).sorted()
            println("Curves, 2,000 frames, p95 = ${times[(times.size * 95) / 100]} ms")
            assertTrue(times[(times.size * 95) / 100] < 100)
        } finally {
            scene.close()
            sceneWork.awaitNone()
        }
    }

    private fun dragScene(app: AppState, state: LazyListState, body: (ImageComposeScene, FrameAxis) -> Unit) {
        val sceneWork = SceneWork()
        val scene = ImageComposeScene(900, 400, Density(1f), coroutineContext = kotlinx.coroutines.Dispatchers.Unconfined + sceneWork) {
            KeylapseTheme { CurvesStrip(app, state, 60.dp, 120.dp, emptyMap(), null, listOf(spec)) }
        }
        try {
            repeat(3) { scene.render().close() }
            body(scene, FrameAxis(state.firstVisibleItemIndex + 1, state.firstVisibleItemScrollOffset, stripPitch(60.dp).value.toInt(), 100))
        } finally {
            scene.close()
            sceneWork.awaitNone()
        }
    }

    private fun framesOf(app: AppState) = app.sequence.value!!.project.keyframes.byControl.getValue("wb").frames

    @Test
    fun hitTestOnlyTakesVisibleMarkersWithinToleranceAndTheTopmostWins() {
        val axis = FrameAxis(1, 0, 10, 100)
        val a = Series("setting:a", "A", "", DoubleArray(100) { 1.0 }, setOf(5), 0.0..2.0)
        val b = Series("setting:b", "B", "", DoubleArray(100) { 1.0 }, setOf(5, 9), 0.0..2.0)
        val y = 6f + 88f * 0.5f
        assertEquals(KeyframeHit("b", 5), hitKeyframe(listOf(a, b), axis, 100f, axis.center(5) + 2, y))
        assertEquals(KeyframeHit("a", 5), hitKeyframe(listOf(a), axis, 100f, axis.center(5), y))
        assertNull(hitKeyframe(emptyList(), axis, 100f, axis.center(5), y))
        assertNull(hitKeyframe(listOf(a, b), axis, 100f, axis.center(5) + 30, y))
        assertNull(hitKeyframe(listOf(a, b), axis, 100f, axis.center(5), y + 30))
    }

    @Test
    fun draggingAMarkerMovesTheKeyframeInOneUndoStepAndEscapeOrOccupiedChangeNothing() = runTestAndWait {
        val app = AppState(backgroundScope)
        val dir = java.nio.file.Files.createTempDirectory("curves")
        app.open(dir.resolve("t.keylapse"), project(100, 2 to 3000.0, 5 to 6000.0, 9 to 4000.0))
        app.setFrameFilter(io.github.brianm998.keylapse.app.state.FrameFilter.ALL)
        app.setCurrentFrame(1)
        dragScene(app, LazyListState()) { scene, axis ->
            fun settle() = settleScene(scene)
            fun drag(from: Int, to: Int, y: Float, escape: Boolean = false) {
                scene.sendPointerEvent(PointerEventType.Press, Offset(axis.center(from), y),
                    buttons = androidx.compose.ui.input.pointer.PointerButtons(isPrimaryPressed = true))
                settle()
                scene.sendPointerEvent(PointerEventType.Move, Offset(axis.center(to), y),
                    buttons = androidx.compose.ui.input.pointer.PointerButtons(isPrimaryPressed = true))
                settle()
                if (escape) {
                    scene.sendKeyEvent(androidx.compose.ui.input.key.KeyEvent(androidx.compose.ui.input.key.Key.Escape, androidx.compose.ui.input.key.KeyEventType.KeyDown))
                    scene.sendKeyEvent(androidx.compose.ui.input.key.KeyEvent(androidx.compose.ui.input.key.Key.Escape, androidx.compose.ui.input.key.KeyEventType.KeyUp))
                    settle()
                }
                scene.sendPointerEvent(PointerEventType.Release, Offset(axis.center(to), y))
                settle()
            }
            val labels = app.history.value!!.labels.size
            // The plot fills the strip's 120 dp below the legend row; a value at the bottom of its range sits 6 px above the bottom.
            // The legend row's height is not fixed, so look for the row that grabs it; misses only scrub.
            val y = (96..119).map { it.toFloat() }.firstOrNull { y ->
                drag(2, 4, y)
                framesOf(app).any { it.frame == 4 }
            } ?: error("the marker could not be grabbed; frame ${app.currentFrame.value}, history ${app.history.value!!.labels}")
            assertEquals(listOf(4, 5, 9), framesOf(app).map { it.frame })
            assertEquals(SettingValue.Numeric(3000.0), framesOf(app).first().value)
            assertEquals(labels + 1, app.history.value!!.labels.size)
            // Occupied target and Escape change nothing.
            drag(4, 5, y)
            assertEquals(listOf(4, 5, 9), framesOf(app).map { it.frame })
            drag(4, 7, y, escape = true)
            assertEquals(listOf(4, 5, 9), framesOf(app).map { it.frame })
            assertEquals(labels + 1, app.history.value!!.labels.size)
            app.undo()
            assertEquals(listOf(2, 5, 9), framesOf(app).map { it.frame })
        }
    }

    /** Metadata whose lookups off the [drawing] thread wait for [open], so a test decides when the strip's background calculation ends. */
    private class GatedMetadata(private val drawing: Thread) : AbstractMap<String, FrameInfo>() {
        private val gate = Semaphore(0)
        private val waiting = Semaphore(0)
        @Volatile var worker: Thread? = null
            private set
        override val entries: Set<Map.Entry<String, FrameInfo>> = emptySet()
        override fun get(key: String): FrameInfo? {
            // The first frame stands for the whole calculation.
            if (Thread.currentThread() !== drawing && key == "f1.ARW") {
                worker = Thread.currentThread()
                waiting.release()
                gate.acquire()
            }
            return null
        }
        fun open(calculations: Int = 1) = gate.release(calculations)
        fun awaitCalculation() = assertTrue(waiting.tryAcquire(30, TimeUnit.SECONDS), "no background calculation started")
    }

    /**
     * An offscreen scene has no UI thread: the thread that calculates the curves also stores them, even in the middle of a
     * draw. This puts that store before each state read of a frame in turn, with a marker held so that it is drawn as well.
     */
    @Test
    fun curvesStoredAtAnyPointOfADrawNeverMixWithTheEarlierOnes() = runTestAndWait {
        val app = AppState(backgroundScope)
        val dir = java.nio.file.Files.createTempDirectory("curves")
        app.open(dir.resolve("t.keylapse"), project(100, 2 to 3000.0, 5 to 6000.0))
        app.setFrameFilter(io.github.brianm998.keylapse.app.state.FrameFilter.ALL)
        app.setCurrentFrame(1)
        val metadata = GatedMetadata(Thread.currentThread())
        // The state the calculating thread writes: the strip's curves.
        val curves = AtomicReference<State<*>?>()
        val writes = Snapshot.registerGlobalWriteObserver { if (Thread.currentThread() === metadata.worker) curves.set(it as? State<*>) }
        val sceneWork = SceneWork()
        val scene = ImageComposeScene(900, 400, Density(1f), coroutineContext = kotlinx.coroutines.Dispatchers.Unconfined + sceneWork) {
            KeylapseTheme { CurvesStrip(app, LazyListState(), 60.dp, 120.dp, metadata, null, listOf(spec)) }
        }
        try {
            // Compose reports state changes to scenes from the Swing thread, offscreen too; wait for that, so the next render draws them.
            fun render(): Bitmap {
                SwingUtilities.invokeAndWait { Snapshot.sendApplyNotifications() }
                return scene.render().use { Bitmap.makeFromImage(it) }
            }
            fun settle() = settleScene(scene)
            settle()
            val axis = FrameAxis(1, 0, stripPitch(60.dp).value.toInt(), 100)
            fun pointer(type: PointerEventType, x: Float, y: Float) = scene.sendPointerEvent(type, Offset(x, y),
                buttons = androidx.compose.ui.input.pointer.PointerButtons(isPrimaryPressed = type != PointerEventType.Release))
            val x = axis.center(2)
            // Escape is only taken while a marker is held, which shows that the press at this height grabbed it.
            val y = (96..119).map { it.toFloat() }.first { y ->
                pointer(PointerEventType.Press, x, y)
                settle()
                val grabbed = scene.sendKeyEvent(androidx.compose.ui.input.key.KeyEvent(
                    androidx.compose.ui.input.key.Key.Escape, androidx.compose.ui.input.key.KeyEventType.KeyDown))
                pointer(PointerEventType.Release, x, y)
                settle()
                grabbed
            }
            pointer(PointerEventType.Press, x, y)
            settle()

            /** Lets the waiting calculation end and returns once its curves are stored; another thread looks, outside the draw's snapshot. */
            fun store(before: Any?) {
                metadata.open()
                val look = thread { while (curves.get().let { it == null || it.value === before } && !Thread.interrupted()) Thread.onSpinWait() }
                look.join(30_000)
                if (look.isAlive) { look.interrupt(); fail("the calculating thread stored no curves") }
            }
            fun edit(step: Int) {
                app.execute(EditCommand.ChangeKeyframe("wb", 5, SettingValue.Numeric(6000.0 + step)))
                settle()
                metadata.awaitCalculation()
            }
            edit(1)
            store(null)
            settle()

            var at = 0
            var reads: Int
            do {
                at++
                edit(at + 1)
                val earlier = curves.get()!!.value
                val to = if (at % 2 == 0) 3 else 4
                val column = axis.center(to).toInt()
                fun Bitmap.plotColumn() = (40..119).map { getColor(column, it) }
                val without = render().use { it.plotColumn() }
                // The held marker moves, so the frame is drawn again.
                pointer(PointerEventType.Move, axis.center(to), y)
                reads = 0
                val with = Snapshot.observe(readObserver = { if (++reads == at) store(earlier) }) { render() }.use { it.plotColumn() }
                assertTrue(without.zip(with).count { (a, b) -> a != b } > 20, "the held marker was not drawn in the frame for read $at")
                if (reads < at) store(earlier)
                settle()
            } while (reads >= at)
        } finally {
            metadata.open(1_000)
            writes.dispose()
            scene.close()
            sceneWork.awaitNone()
        }
    }
}
