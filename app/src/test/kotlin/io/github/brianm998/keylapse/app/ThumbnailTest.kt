package io.github.brianm998.keylapse.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.focusable
import androidx.compose.ui.focus.focusRequester
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import io.github.brianm998.keylapse.app.state.AppState
import io.github.brianm998.keylapse.app.theme.KeylapseTheme
import io.github.brianm998.keylapse.app.thumbs.*
import io.github.brianm998.keylapse.app.ui.grid.FrameGrid
import io.github.brianm998.keylapse.app.ui.strip.*
import io.github.brianm998.keylapse.core.FrameInfo
import io.github.brianm998.keylapse.engine.FakeEngine
import io.github.brianm998.keylapse.engine.FrameJob
import io.github.brianm998.keylapse.project.*
import io.github.brianm998.keylapse.render.preview.*
import kotlinx.coroutines.test.runTest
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

@OptIn(ExperimentalComposeUiApi::class)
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
    fun smallFilesSurviveMemoryEviction(@TempDir dir: Path) = runTest {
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
    fun scrollTwoThousandFrames(@TempDir dir: Path) = runTest {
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
            jobs.map { FrameRecord(it.source.fileName.toString(), 0, 0) }, EngineRef(engine.id, "1")), previews = queue)
        lateinit var browser: FrameBrowser
        val row = LazyListState()
        val grid = LazyGridState()
        val scene = ImageComposeScene(800, 540, Density(1f)) {
            KeylapseTheme {
                browser = rememberBrowser(app)!!
                Column(Modifier.focusRequester(browser.focus).focusable()) {
                    Box(Modifier.weight(1f)) { FrameGrid(browser, grid) }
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
        }
        awaitLease(2000, false)
    }
}
