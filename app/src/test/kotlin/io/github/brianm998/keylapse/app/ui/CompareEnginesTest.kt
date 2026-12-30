package io.github.brianm998.keylapse.app.ui

import io.github.brianm998.keylapse.app.state.AppState
import io.github.brianm998.keylapse.app.OffscreenRenderer
import io.github.brianm998.keylapse.app.playback.*
import io.github.brianm998.keylapse.app.ui.compare.CompareView
import io.github.brianm998.keylapse.app.ui.frame.*
import io.github.brianm998.keylapse.core.*
import io.github.brianm998.keylapse.project.*
import io.github.brianm998.keylapse.render.preview.PreviewStatus
import kotlinx.coroutines.*
import org.junit.jupiter.api.io.TempDir
import java.awt.image.BufferedImage
import java.nio.file.Path
import javax.imageio.ImageIO
import kotlin.test.*

/** The Engines mode of Compare, with two fake engines whose pictures are plain colours. */
class CompareEnginesTest {
    private val red = 0xe02020
    private val green = 0x20e020
    private val blue = 0x2020e0
    private val yellow = 0xe0e020

    private fun project(dir: Path) = Project(
        dir.toString(), (1..2).map { FrameRecord("$it.raw", 1, 1) }, EngineRef("adobe", "1.0"),
        preview = PreviewSettings(64, 48),
    )

    private fun solid(dir: Path, name: String, rgb: Int): PreviewStatus.Ready {
        val file = dir.resolve("$name.jpg")
        val image = BufferedImage(64, 48, BufferedImage.TYPE_INT_RGB)
        for (y in 0 until 48) for (x in 0 until 64) image.setRGB(x, y, rgb)
        check(ImageIO.write(image, "jpg", file.toFile()))
        return PreviewStatus.Ready(file)
    }

    private fun Viewer.load(a: Map<Int, PreviewStatus>, b: Map<Int, PreviewStatus>) {
        statuses = a
        otherStatuses = b
        val window = LinkedHashMap<Int, PreviewStatus?>()
        for ((slot, s) in a) window[ringSlot("adobe", slot)] = s
        for ((slot, s) in b) window[ringSlot("rawtherapee", slot)] = s
        ring.request(window)
    }

    private suspend fun Viewer.loaded() {
        withTimeout(5000) {
            while (listOf(picture(1), picture(2), otherPicture(1), otherPicture(2)).any { it.mark == "Loading…" }) yield()
        }
    }

    private fun viewer(app: AppState): Viewer = Viewer(app, 2).also {
        it.beginEngine("adobe")
        it.wanted = "adobe"
        it.setUp = listOf("adobe", "rawtherapee")
        it.versus = "rawtherapee"
    }

    private fun near(expected: Int, actual: Int) {
        for (shift in listOf(16, 8, 0)) assertTrue(kotlin.math.abs((expected ushr shift and 255) - (actual ushr shift and 255)) < 40, "expected ${expected.toString(16)} got ${actual.toString(16)}")
    }

    @Test
    fun eachPaneShowsItsEngineForTheCurrentFrameAndAfterStepping(@TempDir dir: Path) = runBlocking {
        val app = AppState(this)
        app.open(dir.resolve("test"), project(dir))
        val v = viewer(app)
        v.load(
            mapOf(1 to solid(dir, "a1", red), 2 to solid(dir, "a2", green)),
            mapOf(1 to solid(dir, "b1", blue), 2 to solid(dir, "b2", yellow)),
        )
        val worker = launch { v.ring.run(64) }
        try {
            v.loaded()
            var scene = OffscreenRenderer.render("compare-engines-1", 808, 330) { CompareView(v) }
            near(red, scene.pixel(200, 150)); near(blue, scene.pixel(608, 150))
            assertNull(v.activePaneMark(1)); assertNull(v.otherPicture(1).mark)
            v.player.step(1)
            scene = OffscreenRenderer.render("compare-engines-2", 808, 330) { CompareView(v) }
            near(green, scene.pixel(200, 150)); near(yellow, scene.pixel(608, 150))
            assertEquals("RawTherapee", engineLabel(v.versus!!))
            assertEquals("Adobe", engineLabel(v.wanted))
        } finally { worker.cancelAndJoin() }
    }

    private fun Viewer.activePaneMark(slot: Int) = picture(slot).mark

    @Test
    fun sliderEditOnTheActiveEngineChangesOnlyItsPane(@TempDir dir: Path) = runBlocking {
        val app = AppState(this)
        app.open(dir.resolve("test"), project(dir))
        val v = viewer(app)
        val b = mapOf(1 to solid(dir, "b1", blue), 2 to solid(dir, "b2", blue))
        v.load(mapOf(1 to solid(dir, "a1", red), 2 to solid(dir, "a2", red)), b)
        val worker = launch { v.ring.run(64) }
        try {
            v.loaded()
            v.load(mapOf(1 to solid(dir, "a1-edited", green), 2 to solid(dir, "a2", red)), b)
            withTimeout(5000) { while (v.picture(1).mark != null) yield() }
            val scene = OffscreenRenderer.render("compare-engines-edit", 808, 330) { CompareView(v) }
            near(green, scene.pixel(200, 150)); near(blue, scene.pixel(608, 150))
        } finally { worker.cancelAndJoin() }
    }

    @Test
    fun aMissingOrFailedPreviewShowsOnItsOwnPaneOnly(@TempDir dir: Path) = runBlocking {
        val app = AppState(this)
        app.open(dir.resolve("test"), project(dir))
        val v = viewer(app)
        v.load(mapOf(1 to solid(dir, "a1", red), 2 to solid(dir, "a2", red)), mapOf(1 to PreviewStatus.Failed("bad raw")))
        val worker = launch { v.ring.run(64) }
        try {
            withTimeout(5000) { while (v.picture(1).mark == "Loading…") yield() }
            assertNull(v.picture(1).mark)
            assertEquals("bad raw", v.otherPicture(1).mark)
            assertEquals("Missing preview", v.otherPicture(2).mark)
            v.otherFailure = "rawtherapee is not installed"
            assertEquals("rawtherapee is not installed", v.otherPicture(1).mark)
            assertNull(v.picture(1).mark)
        } finally { worker.cancelAndJoin() }
    }

    @Test
    fun anEngineWithoutBoostSaysSoAndIsNotBoosted(@TempDir dir: Path) = runBlocking {
        val app = AppState(this)
        app.open(dir.resolve("test"), project(dir))
        val v = viewer(app)
        v.load(mapOf(1 to solid(dir, "a1", red)), mapOf(1 to solid(dir, "b1", blue)))
        val boosted = solid(dir, "a1-boost", yellow)
        v.boostStatuses = mapOf(1 to boosted)
        v.otherHasBoost = false
        v.boostActive = true
        val worker = launch { v.ring.run(64) }
        try {
            withTimeout(5000) { while (v.otherPicture(1).mark == "Loading…") yield() }
            val other = v.otherPicture(1)
            assertEquals(NO_BOOST_LABEL, other.boost)
            assertNotNull(other.bitmap)
        } finally { worker.cancelAndJoin() }
    }

    @Test
    fun theModeEndsWhenAnEngineStopsBeingSetUp(@TempDir dir: Path) = runBlocking {
        val v = viewer(AppState(this))
        v.syncEngines()
        assertEquals("rawtherapee", v.versus)
        v.setUp = listOf("adobe")
        v.syncEngines()
        assertNull(v.versus)
        v.setUp = listOf("adobe", "rawtherapee", "other")
        v.versus = "other"
        v.setUp = listOf("adobe", "rawtherapee")
        v.syncEngines()
        assertEquals("rawtherapee", v.versus)
    }
}
