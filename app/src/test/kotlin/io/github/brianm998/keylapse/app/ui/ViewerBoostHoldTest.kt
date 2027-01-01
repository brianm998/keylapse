package io.github.brianm998.keylapse.app.ui

import androidx.compose.ui.graphics.toAwtImage
import io.github.brianm998.keylapse.app.playback.*
import io.github.brianm998.keylapse.app.state.AppState
import io.github.brianm998.keylapse.app.state.EditCommand
import io.github.brianm998.keylapse.app.ui.frame.Viewer
import io.github.brianm998.keylapse.core.*
import io.github.brianm998.keylapse.engine.FakeEngine
import io.github.brianm998.keylapse.project.*
import io.github.brianm998.keylapse.render.preview.PreviewStatus
import kotlinx.coroutines.*
import org.junit.jupiter.api.io.TempDir
import java.awt.image.BufferedImage
import java.nio.file.Path
import javax.imageio.ImageIO
import kotlin.test.*

/** With Boost on the boosted picture stays until the new one is loaded; a drag waits for the picture it shows. */
class ViewerBoostHoldTest {
    private val red = 0xe02020
    private val green = 0x20e020
    private val blue = 0x2020e0
    private val yellow = 0xe0e020

    private fun project(dir: Path) = Project(dir.toString(), (1..2).map { FrameRecord("$it.raw", 1, 1) }, EngineRef("fake", "1.0"), preview = PreviewSettings(64, 48))

    private fun solid(dir: Path, name: String, rgb: Int): PreviewStatus.Ready {
        val file = dir.resolve("$name.jpg")
        val image = BufferedImage(64, 48, BufferedImage.TYPE_INT_RGB)
        for (y in 0 until 48) for (x in 0 until 64) image.setRGB(x, y, rgb)
        check(ImageIO.write(image, "jpg", file.toFile()))
        return PreviewStatus.Ready(file)
    }

    private fun Picture.near(expected: Int): Boolean {
        val actual = bitmap!!.toAwtImage().getRGB(32, 24)
        return listOf(16, 8, 0).all { kotlin.math.abs((expected ushr it and 255) - (actual ushr it and 255)) < 40 }
    }

    private fun Viewer.show(normal: PreviewStatus?, boosted: PreviewStatus?) {
        statuses = mapOf(1 to normal).filterValues { it != null }.mapValues { it.value!! }
        boostStatuses = mapOf(1 to boosted).filterValues { it != null }.mapValues { it.value!! }
        ring.request(linkedMapOf(ringSlot("fake", boostSlot(1)) to boosted, ringSlot("fake", 1) to normal))
    }

    private fun viewer(app: AppState, dir: Path) = Viewer(app, 2).also {
        it.beginEngine("fake")
        it.wanted = "fake"
        it.boostActive = true
        it.boostSwitched(true)
        it.controls = FakeEngine(dir, boostable = true).controls("1.0")
    }

    private suspend fun Viewer.until(check: () -> Boolean) = withTimeout(5000) { while (!check()) yield() }

    @Test
    fun anEditKeepsTheOldBoostedPictureWithABoostLabelUntilTheNewOneIsLoaded(@TempDir dir: Path) = runBlocking {
        val app = AppState(this); app.open(dir.resolve("t"), project(dir))
        val v = viewer(app, dir)
        v.show(solid(dir, "n1", red), solid(dir, "b1", yellow))
        val worker = launch { v.ring.run(64) }
        try {
            v.until { v.picture(1).mark == null }
            assertEquals(BOOST_LABEL, v.picture(1).boost)
            // The normal render comes first, then the boosted one: the boosted picture never changes to the normal one.
            val newNormal = solid(dir, "n2", green)
            v.show(newNormal, PreviewStatus.Waiting)
            v.until { v.ring.peek(v.ringSlot("fake", 1)) != null && v.picture(1).mark == "Queued" }
            repeat(20) { yield() }
            assertTrue(v.picture(1).near(yellow)); assertEquals(BOOST_LABEL, v.picture(1).boost); assertEquals("Queued", v.picture(1).mark)
            v.show(newNormal, PreviewStatus.Rendering)
            assertEquals("Rendering…", v.picture(1).mark); assertTrue(v.picture(1).near(yellow))
            val newBoost = solid(dir, "b2", blue)
            v.show(newNormal, newBoost)
            while (v.picture(1).mark != null) { assertTrue(v.picture(1).near(yellow)); assertEquals(BOOST_LABEL, v.picture(1).boost); yield() }
            assertTrue(v.picture(1).near(blue))
            // A failed boosted render keeps the picture and says why.
            v.show(newNormal, PreviewStatus.Failed("boom"))
            assertEquals("boom", v.picture(1).mark); assertTrue(v.picture(1).near(blue)); assertEquals(BOOST_LABEL, v.picture(1).boost)
        } finally { worker.cancelAndJoin() }
    }

    @Test
    fun turningBoostOffForgetsTheBoostedPicturesSoTheOutdatedOneNeverComesBack(@TempDir dir: Path) = runBlocking {
        val app = AppState(this); app.open(dir.resolve("t"), project(dir))
        val v = viewer(app, dir)
        v.show(solid(dir, "n1", red), solid(dir, "b1", yellow))
        val worker = launch { v.ring.run(64) }
        try {
            v.until { v.picture(1).mark == null }
            v.boostActive = false
            v.boostSwitched(false)
            assertNull(v.ring.peek(v.ringSlot("fake", boostSlot(1))))
            val newNormal = solid(dir, "n2", green)
            v.show(newNormal, null)
            v.until { v.picture(1).mark == null }
            v.boostActive = true
            v.boostSwitched(true)
            // Asked for again with the old file's status: it is the same file, but it was forgotten, so it loads again and the normal picture shows meanwhile.
            v.show(newNormal, PreviewStatus.Waiting)
            repeat(20) { yield() }
            assertNull(v.picture(1).boost)
            assertTrue(v.picture(1).near(green))
        } finally { worker.cancelAndJoin() }
    }

    @Test
    fun aBoostedDragEndsOnlyWhenTheBoostedPictureIsLoadedOrFailed(@TempDir dir: Path) = runBlocking {
        val app = AppState(this); app.open(dir.resolve("t"), project(dir))
        val exposure = FakeEngine(dir, boostable = true).controls("1.0").single { it.key == FakeEngine.EXPOSURE_KEY }
        val key = ControlKey(exposure.cliName, exposure.interpolation, SettingValue.Numeric(exposure.default))
        val v = viewer(app, dir)
        v.hasBoost = true
        val b1 = solid(dir, "b1", yellow)
        v.show(solid(dir, "n1", red), b1)
        val worker = launch { v.ring.run(64) }
        try {
            v.until { v.picture(1).mark == null }
            v.beginDrag()
            app.execute(EditCommand.ChangeBaseValue(key, SettingValue.Numeric(exposure.max)))
            v.dragTo(app.sequence.value!!.project)
            v.endDrag()
            assertEquals(1, v.dragFrame)
            // The normal render is ready and loaded: the drag still waits for the boosted one.
            v.show(solid(dir, "n2", green), PreviewStatus.Waiting)
            v.settle()
            assertEquals(1, v.dragFrame)
            // Ready but not loaded: still waiting; the held picture is on screen.
            val b2 = solid(dir, "b2", blue)
            v.statuses = v.statuses; v.boostStatuses = mapOf(1 to b2)
            v.settle()
            assertEquals(1, v.dragFrame)
            v.show(v.statuses[1], b2)
            v.until { v.waitOver() }
            v.settle()
            assertEquals(0, v.dragFrame)
            assertTrue(v.picture(1).near(blue))
            // A failed boosted render ends the wait and shows why.
            v.beginDrag()
            app.execute(EditCommand.ChangeBaseValue(key, SettingValue.Numeric(exposure.min)))
            v.dragTo(app.sequence.value!!.project)
            v.endDrag()
            assertEquals(1, v.dragFrame)
            v.boostStatuses = mapOf(1 to PreviewStatus.Failed("no engine"))
            v.settle()
            assertEquals(0, v.dragFrame)
            assertEquals("no engine", v.picture(1).mark); assertTrue(v.picture(1).near(blue))
        } finally { worker.cancelAndJoin() }
    }

    @Test
    fun withBoostOffReleasingWaitsUntilTheNewFileIsLoaded(@TempDir dir: Path) = runBlocking {
        val app = AppState(this); app.open(dir.resolve("t"), project(dir))
        val exposure = FakeEngine(dir, boostable = true).controls("1.0").single { it.key == FakeEngine.EXPOSURE_KEY }
        val key = ControlKey(exposure.cliName, exposure.interpolation, SettingValue.Numeric(exposure.default))
        val v = viewer(app, dir)
        v.boostActive = false
        v.show(solid(dir, "n1", red), null)
        val worker = launch { v.ring.run(64) }
        try {
            v.until { v.picture(1).mark == null }
            v.beginDrag()
            v.until { v.live?.frame?.value?.picture != null }
            app.execute(EditCommand.ChangeBaseValue(key, SettingValue.Numeric(exposure.max)))
            v.dragTo(app.sequence.value!!.project)
            v.endDrag()
            assertEquals(1, v.dragFrame)
            val n2 = solid(dir, "n2", green)
            v.statuses = mapOf(1 to n2)
            v.settle()
            assertEquals(1, v.dragFrame, "ready but not loaded: the pre-drag picture must not come back")
            v.show(n2, null)
            v.until { v.waitOver() }
            v.settle()
            assertEquals(0, v.dragFrame)
            assertTrue(v.picture(1).near(green))
        } finally { worker.cancelAndJoin() }
    }

    @Test
    fun aDragBeforeTheRealRenderContinuesTheLastOneAndOtherChangesStartAfresh(@TempDir dir: Path) = runBlocking {
        val app = AppState(this); app.open(dir.resolve("t"), project(dir))
        val exposure = FakeEngine(dir, boostable = true).controls("1.0").single { it.key == FakeEngine.EXPOSURE_KEY }
        val key = ControlKey(exposure.cliName, exposure.interpolation, SettingValue.Numeric(exposure.default))
        val v = viewer(app, dir)
        v.boostActive = false
        v.hasBoost = false
        v.statuses = mapOf(1 to solid(dir, "n1", red))
        fun set(value: Double) = app.execute(EditCommand.ChangeBaseValue(key, SettingValue.Numeric(value)))
        fun move(value: Double) { set(value); v.dragTo(app.sequence.value!!.project) }
        v.beginDrag(exposure)
        val first = v.live
        // The sharp base is decoded before the first step, as it is in a real drag.
        v.until { first!!.frame.value.picture != null }
        move(exposure.max)
        v.endDrag()
        assertEquals(1, v.dragFrame)
        // Pressed again before the real render: the same live picture goes on.
        v.beginDrag(exposure)
        assertSame(first, v.live)
        move(exposure.min)
        v.endDrag()
        assertSame(first, v.live)
        // Another setting changed in between: afresh.
        set(exposure.max)
        v.beginDrag(exposure)
        val second = v.live
        assertNotSame(first, second)
        v.endDrag()
        // Another control: afresh.
        v.beginDrag(null)
        assertNotSame(second, v.live)
        v.endDrag()
        // The real render arrived: the drag ends and the next starts from it.
        v.statuses = mapOf(1 to solid(dir, "n2", green))
        v.settle()
        assertEquals(0, v.dragFrame)
        v.beginDrag(exposure)
        assertNotSame(first, v.live)
        v.endDrag()
    }

    private suspend fun undoWhileWaiting(dir: Path, boost: Boolean) {
        val scope = CoroutineScope(currentCoroutineContext())
        val app = AppState(scope); app.open(dir.resolve("t"), project(dir))
        val exposure = FakeEngine(dir, boostable = true).controls("1.0").single { it.key == FakeEngine.EXPOSURE_KEY }
        val key = ControlKey(exposure.cliName, exposure.interpolation, SettingValue.Numeric(exposure.default))
        val v = viewer(app, dir)
        v.boostActive = boost
        v.hasBoost = boost
        val start = if (boost) solid(dir, "b1", yellow) else solid(dir, "n1", red)
        val startColour = if (boost) yellow else red
        v.show(solid(dir, "n1", red), if (boost) start else null)
        val worker = scope.launch { v.ring.run(64) }
        try {
            v.until { v.picture(1).mark == null }
            v.beginDrag()
            v.until { boost || v.live?.frame?.value?.picture != null }
            app.execute(EditCommand.ChangeBaseValue(key, SettingValue.Numeric(exposure.max)))
            v.dragTo(app.sequence.value!!.project)
            v.endDrag()
            assertEquals(1, v.dragFrame)
            // The old status is still the one showing for the new settings: the wait goes on.
            v.settle()
            assertEquals(1, v.dragFrame, "no undo: the approximation stays")
            // Undone before the new render is ready: the queue is back at the cached original.
            app.undo()
            v.settle()
            assertEquals(0, v.dragFrame, "undo ends the wait")
            v.until { v.picture(1).mark == null }
            assertTrue(v.picture(1).near(startColour))
            // Redone: the real render of the redone value shows when it is ready.
            app.redo()
            val n2 = solid(dir, "n2", green)
            val b2 = solid(dir, "b2", blue)
            v.show(n2, if (boost) b2 else null)
            v.until { v.picture(1).mark == null && v.picture(1).near(if (boost) blue else green) }
        } finally { worker.cancelAndJoin() }
    }

    @Test
    fun undoWhileWaitingBringsBackTheOriginalWithBoostOff(@TempDir dir: Path) = runBlocking { undoWhileWaiting(dir, false) }

    @Test
    fun undoWhileWaitingBringsBackTheOriginalWithBoostOn(@TempDir dir: Path) = runBlocking { undoWhileWaiting(dir, true) }
}
