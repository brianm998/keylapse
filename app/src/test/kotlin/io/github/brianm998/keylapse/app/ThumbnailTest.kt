package io.github.brianm998.keylapse.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.focusable
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Density
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.unit.dp
import io.github.brianm998.keylapse.app.state.AppState
import io.github.brianm998.keylapse.app.state.EditCommand
import io.github.brianm998.keylapse.app.state.FrameFilter
import io.github.brianm998.keylapse.core.ControlKey
import io.github.brianm998.keylapse.core.InterpolationKind
import io.github.brianm998.keylapse.core.SettingValue
import io.github.brianm998.keylapse.app.theme.KeylapseTheme
import io.github.brianm998.keylapse.app.thumbs.*
import io.github.brianm998.keylapse.app.ui.grid.FrameGrid
import io.github.brianm998.keylapse.app.ui.strip.*
import io.github.brianm998.keylapse.core.FrameInfo
import io.github.brianm998.keylapse.engine.FakeEngine
import io.github.brianm998.keylapse.engine.FrameJob
import io.github.brianm998.keylapse.project.*
import io.github.brianm998.keylapse.render.preview.*
import kotlinx.coroutines.runBlocking
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.toAwtImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.delay
import org.junit.jupiter.api.io.TempDir
import java.awt.image.BufferedImage
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import kotlin.system.measureNanoTime
import kotlin.test.*

@OptIn(ExperimentalComposeUiApi::class, androidx.compose.ui.InternalComposeUiApi::class)
class ThumbnailTest {
    @Test
    fun partialScrollAndExposureSteps() {
        val axis = FrameAxis(12, 60, 100, 2000)
        assertEquals(12, axis.frameAt(39f))
        assertEquals(13, axis.frameAt(40f))
        assertEquals(18, axis.frameAt(axis.center(18)))
        assertEquals(1, axis.frameAt(-5000f))
        assertEquals(2000, axis.frameAt(250000f))
        val first = FrameInfo("a", shutterSeconds = 1.0, iso = 100, aperture = 4.0)
        assertFalse(exposureStep(first, first.copy(iso = 107)))
        assertTrue(exposureStep(first, first.copy(iso = 108)))
        assertFalse(exposureStep(first, first.copy(aperture = 8.0, shutterSeconds = 4.0)))
        assertTrue(exposureStep(first, first.copy(aperture = null, shutterSeconds = 0.5)))
        assertFalse(exposureStep(first, first.copy(iso = null)))
    }

    @Test
    fun shownFramesMapBetweenPositionsAndFrames() {
        val shown = ShownFrames.of(listOf(1, 40, 90), 100)
        assertEquals(3, shown.size)
        assertEquals(40, shown.frameAt(1))
        assertEquals(2, shown.positionOf(90))
        assertEquals(-1, shown.positionOf(41))
        assertEquals(0, shown.nearestPosition(1))
        assertEquals(0, shown.nearestPosition(20)) // a tie goes to the earlier frame
        assertEquals(1, shown.nearestPosition(21))
        assertEquals(2, shown.nearestPosition(100))
        assertEquals(-1, ShownFrames.of(emptyList(), 100).nearestPosition(5))
        val axis = FrameAxis(2, 30, 100, shown)
        assertEquals(40, axis.frameAt(0f))
        assertEquals(90, axis.frameAt(axis.center(90)))
        assertEquals(20f, axis.center(40))
        assertTrue(axis.center(41).isNaN())
        assertEquals(1, axis.frameAt(-5000f))
        val all = ShownFrames.all(5)
        assertEquals(3, all.positionOf(4))
        assertEquals(5, all.nearestPosition(50) + 1)
    }

    @Test
    fun filteredFilmstripAndGridListOnlyKeyframesWithRealNumbers(@TempDir dir: Path) = runTestAndWait {
        val source = Files.createDirectory(dir.resolve("source"))
        val keys = (1..2000 step 7).toList()
        val app = AppState(backgroundScope)
        val control = ControlKey("exposure", InterpolationKind.LINEAR, SettingValue.Numeric(0.0))
        app.open(dir.resolve("test.keylapse"), Project(source.toString(),
            (1..2000).map { FrameRecord("$it.raw", 0, 0) }, EngineRef("fake", "1")))
        for (f in keys) app.execute(EditCommand.AddKeyframe(control, f, SettingValue.Numeric(1.0)))
        app.setCurrentFrame(5)
        app.setFrameFilter(FrameFilter.KEYFRAMES)
        lateinit var browser: FrameBrowser
        val row = LazyListState()
        val grid = LazyGridState()
        val sceneWork = SceneWork()
        val scene = ImageComposeScene(800, 540, Density(1f), coroutineContext = kotlinx.coroutines.Dispatchers.Unconfined + sceneWork) {
            KeylapseTheme {
                browser = rememberBrowser(app)!!
                Column(Modifier.focusRequester(browser.focus).focusable()) {
                    Box(Modifier.weight(1f)) { FrameGrid(browser, state = grid) }
                    ThumbnailStrip(browser, 80.dp, row)
                }
            }
        }
        // A slow runner needs more frames before the lazy lists settle: render until the condition holds.
        fun renderUntil(step: () -> Unit = {}, done: () -> Boolean) {
            var n = 0
            while (n++ < 600) { step(); scene.render().close(); if (done()) return }
        }
        try {
            renderUntil { runCatching { browser.shown.size }.getOrNull() == keys.size && browser.strip.isNotEmpty() && browser.grid.isNotEmpty() }
            assertEquals(keys.size, browser.shown.size)
            assertTrue(browser.strip.isNotEmpty() && browser.strip.all { it in keys }, "${browser.strip}")
            assertTrue(browser.grid.isNotEmpty() && browser.grid.all { it in keys }, "${browser.grid}")
            repeat(40) { row.dispatchRawDelta(48f); grid.dispatchRawDelta(24f); scene.render().close() }
            renderUntil({ row.dispatchRawDelta(48f); grid.dispatchRawDelta(24f) }) { row.firstVisibleItemIndex > 5 }
            assertTrue(row.firstVisibleItemIndex > 5)
            assertTrue(browser.strip.all { it in keys } && browser.grid.all { it in keys })
            // A hidden current frame stays current; arrows move between shown frames.
            assertEquals(5, app.currentFrame.value)
            fun key(k: androidx.compose.ui.input.key.Key) = browser.move(k, shift = false, toggle = false)
            assertTrue(key(androidx.compose.ui.input.key.Key.DirectionRight))
            assertEquals(8, app.currentFrame.value)
            key(androidx.compose.ui.input.key.Key.DirectionLeft)
            assertEquals(1, app.currentFrame.value)
            key(androidx.compose.ui.input.key.Key.MoveEnd)
            assertEquals(keys.last(), app.currentFrame.value)
            // The filmstrip follows the current frame.
            renderUntil { keys.last() in browser.strip && keys.last() in browser.grid }
            assertTrue(keys.last() in browser.strip && keys.last() in browser.grid, "${browser.strip}")
            // Turning the filter off restores every frame without moving the current frame.
            app.setFrameFilter(FrameFilter.ALL)
            renderUntil { browser.shown.size == 2000 }
            assertEquals(2000, browser.shown.size)
            assertEquals(keys.last(), app.currentFrame.value)
        } finally {
            scene.close()
            sceneWork.awaitNone()
        }
    }

    @Test
    fun keyframeLabelReadsFrameAndPositionWithoutSolidDiamondAndMarksStackOnNarrowTiles(@TempDir dir: Path) = runTestAndWait {
        assertEquals("1429 (21/30)", keyframeCaption(1429, 21, 30))
        val source = Files.createDirectory(dir.resolve("source"))
        val keys = (1409..1438).toList()
        val app = AppState(backgroundScope)
        val control = ControlKey("exposure", InterpolationKind.LINEAR, SettingValue.Numeric(0.0))
        app.open(dir.resolve("test.keylapse"), Project(source.toString(),
            (1..2000).map { FrameRecord("$it.raw", 0, 0) }, EngineRef("fake", "1")))
        for (f in keys) app.execute(EditCommand.AddKeyframe(control, f, SettingValue.Numeric(1.0)))
        val tileHeight = 60
        // Renders one tile of the given width and returns its pixels.
        fun render(frame: Int, widthDp: Int, label: Boolean, marks: Boolean, unreviewed: Set<Int> = emptySet()): IntArray {
            val sceneWork = SceneWork()
            val scene = ImageComposeScene(400, tileHeight, Density(1f), coroutineContext = kotlinx.coroutines.Dispatchers.Unconfined + sceneWork) {
                KeylapseTheme {
                    val browser = rememberBrowser(app)!!
                    val tile = androidx.compose.runtime.remember { FrameBrowser(browser.app, app.sequence.value!!, null, null, mutableStateOf(false), { _, _ -> }, emptyMap(),
                        mutableStateOf(0), mutableStateOf(io.github.brianm998.keylapse.app.state.Selection()),
                        mutableStateOf(keys.toSet()), mutableStateOf(browser.shown), mutableStateOf(unreviewed),
                        mutableStateOf(browser.keyframeList)) }
                    Box(Modifier.focusRequester(browser.focus).focusable()) {
                    tile.Tile(frame, Modifier.size(widthDp.dp, tileHeight.dp), keyframeLabel = label,
                        caption = { if (marks) { Mark("▲", androidx.compose.ui.graphics.Color.Red); Mark("Boost", androidx.compose.ui.graphics.Color.Blue) } })
                    }
                }
            }
            try {
                repeat(4) { scene.render().close() }
                val image = scene.render()
                val pixels = IntArray(400 * tileHeight)
                image.toComposeImageBitmap().readPixels(pixels)
                image.close()
                return pixels
            } finally {
                scene.close()
                sceneWork.awaitNone()
            }
        }
        fun IntArray.count(colour: Int) = count { it and 0xffffff == colour }
        // Thin glyphs such as ◇ are anti-aliased, so count pixels that are mostly yellow.
        fun IntArray.yellowish() = count { val r = it shr 16 and 255; val g = it shr 8 and 255; val b = it and 255; r > 150 && g > 100 && b < 110 && r - b > 90 }
        fun IntArray.captionRows(): IntRange {
            val canvas = 0x1A1A1A
            val rows = (0 until tileHeight).filter { y -> (0 until 400).any { x -> this[y * 400 + x] and 0xffffff == canvas } }
            return rows.first()..rows.last()
        }
        assertTrue(render(1429, 300, label = false, marks = false).yellowish() > 0, "◆ with All frames")
        assertEquals(0, render(1429, 300, label = true, marks = false).yellowish(), "no ◆ with Keyframes")
        assertTrue(render(1429, 300, label = true, marks = false, unreviewed = setOf(1429)).yellowish() > 0, "◇ stays")
        // Label alone, and with marks beside it on a wide tile: one line. On 112 dp the marks move above it.
        val alone = render(1429, 300, label = true, marks = false)
        val wide = render(1429, 300, label = true, marks = true)
        val narrow = render(1429, 112, label = true, marks = true)
        val line = alone.captionRows().count()
        assertEquals(line, wide.captionRows().count(), "one line on a wide tile")
        assertTrue(narrow.captionRows().count() >= 2 * line - 2, "two lines on a 112 dp tile")
        // The bottom line of the narrow tile holds only the label, whole: as many label pixels as alone.
        val bottom = alone.captionRows()
        fun IntArray.labelPixels(rows: IntRange, width: Int) =
            rows.sumOf { y -> (4 until width).count { x -> val c = this[y * 400 + x] and 0xffffff; c != 0x1A1A1A && c != 0x242424 } }
        assertEquals(alone.labelPixels(bottom, 106), narrow.labelPixels(bottom, 106), "label whole on the bottom line")
        // Marks are above: no mark-coloured pixel in the bottom line.
        val red = 0xFF0000
        assertTrue((bottom.first..bottom.last).none { y -> (0 until 400).any { x -> narrow[y * 400 + x] and 0xffffff == red } }, "marks not on the number's line")
        assertTrue(narrow.count(red) > 0, "marks shown")
    }

    @Test
    fun gridCaptionsShowWhiteBalanceOnlyWithTheKeyframeFilterAtBothSizes(@TempDir dir: Path) = runTestAndWait {
        val source = Files.createDirectory(dir.resolve("source"))
        val temperature = io.github.brianm998.keylapse.engine.ControlSpec("Temperature", io.github.brianm998.keylapse.engine.SharedControl.TEMPERATURE,
            "Temperature", 2000.0, 12000.0, 5500.0, 50.0, InterpolationKind.LINEAR)
        val tint = io.github.brianm998.keylapse.engine.ControlSpec("Tint", io.github.brianm998.keylapse.engine.SharedControl.TINT,
            "Tint", -50.0, 50.0, 0.0, 1.0, InterpolationKind.LINEAR)
        val app = AppState(backgroundScope)
        app.open(dir.resolve("test.keylapse"), Project(source.toString(),
            (1..12).map { FrameRecord("$it.raw", 0, 0) }, EngineRef("fake", "1")))
        app.execute(EditCommand.AddKeyframe(io.github.brianm998.keylapse.app.ui.right.ControlsModel.key(temperature), 3, SettingValue.Numeric(4500.0)))
        app.execute(EditCommand.AddKeyframe(io.github.brianm998.keylapse.app.ui.right.ControlsModel.key(tint), 3, SettingValue.Numeric(12.0)))
        fun render(size: Float, controls: List<io.github.brianm998.keylapse.engine.ControlSpec>): List<Int> {
            val sceneWork = SceneWork()
            val scene = ImageComposeScene(900, 500, Density(1f), coroutineContext = kotlinx.coroutines.Dispatchers.Unconfined + sceneWork) {
                KeylapseTheme {
                    val browser = rememberBrowser(app)!!
                    browser.size = size
                    Box(Modifier.fillMaxSize().focusRequester(browser.focus).focusable()) { FrameGrid(browser, controls) }
                }
            }
            try {
                repeat(4) { scene.render().close() }
                val image = scene.render()
                val pixels = IntArray(900 * 500)
                image.toComposeImageBitmap().readPixels(pixels)
                image.close()
                return pixels.toList()
            } finally {
                scene.close()
                sceneWork.awaitNone()
            }
        }
        val controls = listOf(temperature, tint)
        for (size in listOf(112f, 280f)) {
            app.setFrameFilter(FrameFilter.ALL)
            assertEquals(render(size, emptyList()), render(size, controls), "no captions with All frames at $size")
            app.setFrameFilter(FrameFilter.KEYFRAMES)
            assertNotEquals(render(size, emptyList()), render(size, controls), "captions with Keyframes at $size")
            render(size, emptyList())
        }
    }

    @Test
    fun fittedGridFollowsTheFilterAndKeysAndClicksWork(@TempDir dir: Path) = runTestAndWait {
        val source = Files.createDirectory(dir.resolve("source"))
        val app = AppState(backgroundScope)
        val control = ControlKey("exposure", InterpolationKind.LINEAR, SettingValue.Numeric(0.0))
        app.open(dir.resolve("test.keylapse"), Project(source.toString(),
            (1..30).map { FrameRecord("$it.raw", 0, 0) }, EngineRef("fake", "1")))
        for (f in listOf(2, 5, 9, 14)) app.execute(EditCommand.AddKeyframe(control, f, SettingValue.Numeric(1.0)))
        app.setFrameFilter(FrameFilter.KEYFRAMES)
        lateinit var browser: FrameBrowser
        val sceneWork = SceneWork()
        val scene = ImageComposeScene(900, 400, Density(1f), coroutineContext = kotlinx.coroutines.Dispatchers.Unconfined + sceneWork) {
            KeylapseTheme {
                browser = rememberBrowser(app)!!
                Box(Modifier.focusRequester(browser.focus).onKeyEvent(browser::navigate).focusable()) {
                    if (app.viewMode.collectAsState().value == io.github.brianm998.keylapse.app.state.ViewMode.GRID) FrameGrid(browser)
                }
            }
        }
        fun draw() = repeat(4) { scene.render().close() }
        // Effects publish grid, columns and the view on the scene's own coroutines: render until the state holds (real time, bounded).
        fun settle(until: () -> Boolean) {
            val end = System.nanoTime() + 10_000_000_000L
            while (true) {
                scene.render().close()
                if (until()) break
                check(System.nanoTime() < end) { "state did not settle" }
                Thread.sleep(10)
            }
            draw()
        }
        fun press(key: androidx.compose.ui.input.key.Key) {
            scene.sendKeyEvent(androidx.compose.ui.input.key.KeyEvent(key, androidx.compose.ui.input.key.KeyEventType.KeyDown))
            scene.sendKeyEvent(androidx.compose.ui.input.key.KeyEvent(key, androidx.compose.ui.input.key.KeyEventType.KeyUp))
            draw()
        }
        fun click(x: Float, y: Float, times: Int = 1) {
            repeat(times) {
                scene.sendPointerEvent(androidx.compose.ui.input.pointer.PointerEventType.Press, androidx.compose.ui.geometry.Offset(x, y))
                scene.sendPointerEvent(androidx.compose.ui.input.pointer.PointerEventType.Release, androidx.compose.ui.geometry.Offset(x, y))
            }
            draw()
        }
        try {
            app.setViewMode(io.github.brianm998.keylapse.app.state.ViewMode.GRID)
            settle { browser.grid == setOf(2, 5, 9, 14) && browser.columns == 2 }
            val keys = androidx.compose.ui.input.key.Key
            // Fit is on for Keyframes and off for All frames; all four keyframes are visible in two columns.
            assertTrue(browser.fit(FrameFilter.KEYFRAMES))
            assertFalse(browser.fit(FrameFilter.ALL))
            assertEquals(setOf(2, 5, 9, 14), browser.grid)
            assertEquals(2, browser.columns)
            app.chooseFrame(2); settle { app.currentFrame.value == 2 }
            press(keys.DirectionRight); settle { app.currentFrame.value == 5 }; assertEquals(5, app.currentFrame.value)
            press(keys.DirectionDown); settle { app.currentFrame.value == 14 }; assertEquals(14, app.currentFrame.value)
            press(keys.DirectionUp); settle { app.currentFrame.value == 5 }; assertEquals(5, app.currentFrame.value)
            press(keys.MoveEnd); settle { app.currentFrame.value == 14 }; assertEquals(14, app.currentFrame.value)
            press(keys.MoveHome); settle { app.currentFrame.value == 2 }; assertEquals(2, app.currentFrame.value)
            click(460f, 20f); settle { app.currentFrame.value == 5 }; assertEquals(5, app.currentFrame.value)
            click(440f, 20f, times = 2)
            settle { app.viewMode.value == io.github.brianm998.keylapse.app.state.ViewMode.FRAME && browser.columns == 0 }
            assertEquals(2, app.currentFrame.value)
            assertEquals(io.github.brianm998.keylapse.app.state.ViewMode.FRAME, app.viewMode.value)
            // Without a grid on screen Up and Down do nothing, and Left and Right still move.
            assertEquals(0, browser.columns)
            for (key in listOf(keys.DirectionUp, keys.DirectionDown)) {
                press(key); draw(); assertEquals(2, app.currentFrame.value)
                assertEquals(setOf(2), app.selection.value.frames)
            }
            press(keys.DirectionRight); settle { app.currentFrame.value == 5 }; assertEquals(5, app.currentFrame.value)
            app.setViewMode(io.github.brianm998.keylapse.app.state.ViewMode.GRID); settle { browser.columns == 2 }
            app.chooseFrame(2); settle { app.currentFrame.value == 2 }
            // Adding a keyframe updates the fitted layout.
            app.execute(EditCommand.AddKeyframe(control, 20, SettingValue.Numeric(1.0)))
            settle { browser.grid == setOf(2, 5, 9, 14, 20) }
            assertEquals(setOf(2, 5, 9, 14, 20), browser.grid)
            // The slider's size takes over, and Fit turns it back on.
            browser.setFit(FrameFilter.KEYFRAMES, false)
            assertFalse(browser.fit(FrameFilter.KEYFRAMES))
            browser.setFit(FrameFilter.KEYFRAMES, true)
            assertTrue(browser.fit(FrameFilter.KEYFRAMES))
        } finally {
            scene.close()
            sceneWork.awaitNone()
        }
    }

    @Test
    fun noKeyframesShowsTheMessageAndNothingCrashes(@TempDir dir: Path) = runTestAndWait {
        val app = AppState(backgroundScope)
        app.open(dir.resolve("test.keylapse"), Project("src", (1..10).map { FrameRecord("$it.raw", 0, 0) }, EngineRef("fake", "1")))
        app.setFrameFilter(FrameFilter.KEYFRAMES)
        lateinit var browser: FrameBrowser
        val sceneWork = SceneWork()
        val scene = ImageComposeScene(800, 540, Density(1f), coroutineContext = kotlinx.coroutines.Dispatchers.Unconfined + sceneWork) {
            KeylapseTheme {
                browser = rememberBrowser(app)!!
                Column(Modifier.focusRequester(browser.focus).focusable()) {
                    Box(Modifier.weight(1f)) { FrameGrid(browser, state = LazyGridState()) }
                    ThumbnailStrip(browser, 80.dp, LazyListState())
                }
            }
        }
        try {
            repeat(3) { scene.render().close() }
            assertEquals(0, browser.shown.size)
            assertTrue(browser.strip.isEmpty() && browser.grid.isEmpty())
            app.setFrameFilter(FrameFilter.ALL)
            repeat(3) { scene.render().close() }
            assertEquals(10, browser.shown.size)
        } finally {
            scene.close()
            sceneWork.awaitNone()
        }
    }

    @Test
    fun smallFilesSurviveMemoryEviction(@TempDir dir: Path) = runTestAndWait {
        val cache = ThumbnailCache(1)
        var first: androidx.compose.ui.graphics.ImageBitmap? = null
        val files = listOf("a.jpg", "b.jpg").map { dir.resolve(it) }
        for (file in files) {
            ImageIO.write(BufferedImage(1280, 720, BufferedImage.TYPE_INT_RGB), "jpg", file.toFile())
            val thumb = assertNotNull(cache.load(file))
            assertEquals(320, thumb.width)
            assertEquals(180, thumb.height)
            if (first == null) first = thumb
            assertSame(thumb, cache.load(file))
            Files.delete(file)
        }
        assertEquals(2L, Files.list(dir.resolve("thumbs")).use { it.count() })
        val reloaded = cache.load(files.first())
        assertNotSame(first, reloaded)
        assertEquals(320, reloaded?.width)
        assertNull(cache.load(dir.resolve("missing.jpg")))
    }

    @Test
    fun scrollTwoThousandFrames(@TempDir dir: Path) = runTestAndWait {
        val disk = PreviewCache(dir.resolve("cache"), 32L * 1024 * 1024)
        val engine = FakeEngine(dir)
        val queue = PreviewQueue(backgroundScope, engine, "1", disk, 160)
        val source = Files.createDirectory(dir.resolve("source"))
        val jobs = (1..2000).map { i ->
            val file = Files.createFile(source.resolve("$i.raw"))
            val job = FrameJob(file, i, emptyMap())
            val image = BufferedImage(160, 90, BufferedImage.TYPE_INT_RGB)
            image.setRGB(0, 0, i)
            val temp = dir.resolve("preview.jpg")
            ImageIO.write(image, "jpg", temp.toFile())
            disk.put(PreviewKey.of(job, engine.id, "1", 160), temp)
            job
        }
        queue.setFrames(jobs)
        suspend fun awaitLease(frame: Int, held: Boolean) = withContext(Dispatchers.Default) {
            val key = PreviewKey.of(jobs[frame - 1], engine.id, "1", 160)
            withTimeout(5000) {
                while (disk.isInUse(key) != held) delay(5)
            }
        }
        val app = AppState(backgroundScope)
        app.open(dir.resolve("test.keylapse"), Project(source.toString(),
            jobs.map { FrameRecord(it.source.fileName.toString(), 0, 0) }, EngineRef(engine.id, "1")))
        lateinit var browser: FrameBrowser
        val row = LazyListState()
        val grid = LazyGridState()
        // The tiles write thumbnails into [dir] on their own threads; those must have left before the test ends.
        val work = SceneWork()
        val scene = ImageComposeScene(800, 540, Density(1f), coroutineContext = Dispatchers.Unconfined + work) {
            KeylapseTheme {
                browser = rememberBrowser(app, queue)!!
                Column(Modifier.focusRequester(browser.focus).focusable()) {
                    Box(Modifier.weight(1f)) { FrameGrid(browser, state = grid) }
                    ThumbnailStrip(browser, 80.dp, row)
                }
            }
        }
        try {
            repeat(5) { scene.render().close() }
            val times = List(150) {
                measureNanoTime {
                    row.dispatchRawDelta(48f)
                    grid.dispatchRawDelta(24f)
                    scene.render().close()
                } / 1e6
            }.drop(30)
            assertTrue(row.firstVisibleItemIndex > 40)
            assertTrue(grid.firstVisibleItemIndex > 100)
            assertTrue(browser.strip.size in 1..8)
            assertTrue(browser.grid.size in 1..30)
            println("2,000 frames, simultaneous strip/grid scroll, p95 = ${times.sorted()[113]} ms (Mac target <16 ms)")
            println("Frame times in ms: $times")
            awaitLease(browser.strip.last(), true)
            awaitLease(browser.grid.last(), true)
            awaitLease(2, false)
            app.chooseFrame(2000)
            repeat(5) { scene.render().close() }
            assertTrue(2000 in browser.strip && 2000 in browser.grid, "${browser.strip} ${browser.grid}")
            awaitLease(2000, true)
        } finally {
            scene.close()
            work.awaitNone()
        }
        awaitLease(2000, false)
    }

    private fun solidFile(dir: Path, name: String, rgb: Int): PreviewStatus.Ready {
        val file = dir.resolve("$name.jpg")
        val image = BufferedImage(64, 48, BufferedImage.TYPE_INT_RGB)
        for (y in 0 until 48) for (x in 0 until 64) image.setRGB(x, y, rgb)
        check(ImageIO.write(image, "jpg", file.toFile()))
        return PreviewStatus.Ready(file)
    }

    private fun HeldTilePicture.colour(): Int? = picture?.toAwtImage()?.getRGB(32, 24)?.let { it and 0xffffff }

    private fun near(actual: Int?, expected: Int) = actual != null &&
        listOf(16, 8, 0).all { kotlin.math.abs((expected ushr it and 255) - (actual ushr it and 255)) < 40 }

    @Test
    fun tilesKeepTheirPictureUntilTheNewOneIsLoaded(@TempDir dir: Path) = runBlocking {
        val red = 0xe02020; val green = 0x20e020; val blue = 0x2020e0; val yellow = 0xe0e020
        val queue = Any()
        val frame = mutableStateOf(1)
        val boostActive = mutableStateOf(true)
        val status = mutableStateOf<PreviewStatus?>(solidFile(dir, "n1", red))
        val boostStatus = mutableStateOf<PreviewStatus?>(solidFile(dir, "b1", yellow))
        var held = HeldTilePicture(null, false, null)
        val cache = ThumbnailCache()
        val work = SceneWork()
        val scene = ImageComposeScene(100, 100, Density(1f), coroutineContext = Dispatchers.Unconfined + work) {
            held = heldTilePicture(cache, queue, frame.value, 0, boostActive.value, status.value, boostStatus.value)
        }
        suspend fun settle(until: () -> Boolean) = withTimeout(5000) {
            while (true) { scene.render().close(); if (until()) break; delay(10) }
        }
        suspend fun hold() { repeat(15) { scene.render().close(); delay(10) } }
        try {
            settle { held.boosted && near(held.colour(), yellow) && held.markStatus !is PreviewStatus.Waiting }
            // Boost on, the normal render finishes first: the boosted picture stays, marked as pending.
            status.value = solidFile(dir, "n2", green); boostStatus.value = PreviewStatus.Waiting
            hold()
            assertTrue(held.boosted); assertTrue(near(held.colour(), yellow)); assertEquals(PreviewStatus.Waiting, held.markStatus)
            boostStatus.value = PreviewStatus.Rendering
            hold()
            assertTrue(held.boosted); assertTrue(near(held.colour(), yellow)); assertEquals(PreviewStatus.Rendering, held.markStatus)
            boostStatus.value = solidFile(dir, "b2", blue)
            settle { near(held.colour(), blue) }
            assertTrue(held.boosted); assertTrue(held.markStatus is PreviewStatus.Ready)
            // The boosted render finishes first: the boosted picture is replaced by the new boosted one, never by the normal one.
            status.value = PreviewStatus.Waiting; boostStatus.value = solidFile(dir, "b3", red)
            settle { near(held.colour(), red) }
            assertTrue(held.boosted)
            boostStatus.value = PreviewStatus.Failed("boom")
            hold()
            assertTrue(held.boosted); assertTrue(near(held.colour(), red)); assertTrue(held.markStatus is PreviewStatus.Failed)
            // Another frame in the same tile never shows this frame's picture.
            frame.value = 2; status.value = null; boostStatus.value = null
            hold()
            assertNull(held.picture); assertFalse(held.boosted)
            // Turning Boost off leaves a normal picture, and the boosted one does not come back on turning it on.
            frame.value = 1; status.value = solidFile(dir, "n4", green); boostStatus.value = solidFile(dir, "b4", yellow)
            settle { held.boosted && near(held.colour(), yellow) }
            boostActive.value = false
            settle { !held.boosted && near(held.colour(), green) }
            status.value = solidFile(dir, "n5", blue)
            boostStatus.value = PreviewStatus.Waiting
            settle { near(held.colour(), blue) }
            boostActive.value = true
            hold()
            assertFalse(held.boosted); assertTrue(near(held.colour(), blue))
            // Boost off: an edit keeps the old picture while the new one renders and loads.
            boostActive.value = false
            status.value = PreviewStatus.Waiting
            hold()
            assertTrue(near(held.colour(), blue)); assertEquals(PreviewStatus.Waiting, held.markStatus)
            status.value = PreviewStatus.Rendering
            hold()
            assertTrue(near(held.colour(), blue))
            status.value = solidFile(dir, "n6", red)
            settle { near(held.colour(), red) }
            assertFalse(held.boosted)
        } finally {
            scene.close()
            work.awaitNone()
        }
    }
}
