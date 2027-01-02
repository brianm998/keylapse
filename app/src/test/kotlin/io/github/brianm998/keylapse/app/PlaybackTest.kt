package io.github.brianm998.keylapse.app

import androidx.compose.runtime.*
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyShortcut
import androidx.compose.ui.unit.Density
import io.github.brianm998.keylapse.app.playback.*
import io.github.brianm998.keylapse.app.state.*
import io.github.brianm998.keylapse.app.ui.frame.*
import io.github.brianm998.keylapse.app.ui.compare.CompareView
import io.github.brianm998.keylapse.app.ui.shell.*
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.graphics.toArgb
import io.github.brianm998.keylapse.core.*
import io.github.brianm998.keylapse.core.deflicker.DeflickerState
import io.github.brianm998.keylapse.engine.FakeEngine
import io.github.brianm998.keylapse.project.*
import io.github.brianm998.keylapse.render.preview.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.junit.jupiter.api.io.TempDir
import org.jetbrains.skia.Bitmap
import java.awt.image.BufferedImage
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import kotlin.test.*

class PlaybackTest {
    private fun project(dir: Path, count: Int) = Project(
        dir.toString(), (1..count).map { FrameRecord("$it.raw", 1, 1) }, EngineRef("fake", "1.0"),
        preview = PreviewSettings(64, 48),
    ).withBase(BaseLayer(mapOf("exposure" to SettingValue.Numeric(0.25))))
        .withDeflicker(DeflickerLayer(mapOf(1 to 1.0)), null)

    @Test
    fun clockSkipsLateAndMissingFramesWithoutMovingSelection(@TempDir dir: Path) = runBlocking {
        val app = AppState(this)
        app.open(dir.resolve("test"), project(Path.of("src"), 10))
        app.chooseFrame(2)
        val player = Player(app, 10)
        player.play()
        player.tick(0) { true }
        player.tick(41_666_666) { true }
        assertEquals(2, app.currentFrame.value)
        player.tick(125_000_000) { false }
        assertEquals(5, app.currentFrame.value)
        assertEquals(3L, player.dropped)
        player.tick(500_000_000) { true }
        assertEquals(10, app.currentFrame.value)
        assertEquals(PlaybackState.STOPPED, app.playback.value)
        player.step(-1)
        player.rate(30)
        player.loop = true
        player.play()
        player.tick(0) { true }
        player.tick(100_000_000) { true }
        assertEquals(2, app.currentFrame.value)
        player.step(1)
        player.tick(200_000_000) { true }
        assertEquals(3, app.currentFrame.value)
        assertEquals(setOf(2), app.selection.value.frames)
    }

    @Test
    fun playWhileDetachedAdvancesAndLeavesTheMainView(@TempDir dir: Path) = runBlocking {
        val app = AppState(this)
        app.open(dir.resolve("test"), project(Path.of("src"), 10))
        app.setViewMode(ViewMode.COMPARE)
        app.openFrameWindow()
        app.setViewMode(ViewMode.COMPARE)
        val raised = app.frameRaise.value
        val player = Player(app, 10)
        player.play()
        assertEquals(PlaybackState.PLAYING, app.playback.value)
        assertEquals(ViewMode.COMPARE, app.viewMode.value)
        assertEquals(raised, app.frameRaise.value, "Play must not raise the window")
        player.tick(0) { true }
        player.tick(125_000_000) { true }
        assertEquals(4, app.currentFrame.value)
        // Grid and Compare switches, popping in and out: nothing here pauses, as the viewer's rule shows.
        assertFalse(frameHidden(ViewMode.GRID, true))
        assertFalse(frameHidden(ViewMode.COMPARE, true))
        assertFalse(frameHidden(ViewMode.FRAME, true))
        assertFalse(frameHidden(ViewMode.FRAME, false))
        app.setViewMode(ViewMode.GRID)
        assertEquals(PlaybackState.PLAYING, app.playback.value)
        app.closeFrameWindow()
        assertEquals(ViewMode.FRAME, app.viewMode.value)
        assertEquals(false, frameHidden(app.viewMode.value, app.frameDetached.value))
        app.openFrameWindow()
        assertEquals(false, frameHidden(app.viewMode.value, app.frameDetached.value))
        assertEquals(PlaybackState.PLAYING, app.playback.value)
    }

    @Test
    fun dockedPlayGoesToFrameAndLeavingFramePauses(@TempDir dir: Path) = runBlocking {
        val app = AppState(this)
        app.open(dir.resolve("test"), project(Path.of("src"), 10))
        app.setViewMode(ViewMode.GRID)
        Player(app, 10).play()
        assertEquals(ViewMode.FRAME, app.viewMode.value)
        assertTrue(frameHidden(ViewMode.GRID, app.frameDetached.value))
        assertTrue(frameHidden(ViewMode.COMPARE, false))
    }

    @Test
    fun baseAndResolvedPreviewJobsDiffer(@TempDir dir: Path) {
        val src = Files.createDirectory(dir.resolve("src"))
        Files.write(src.resolve("1.raw"), byteArrayOf(1))
        val p = project(src, 1)
        val jobs = PreviewJobs(p, FakeEngine(dir.resolve("out")).controls("1.0"))
        assertEquals(SettingValue.Numeric(0.25), jobs.job(1, true).settings["exposure"])
        assertEquals(SettingValue.Numeric(1.25), jobs.job(1).settings["exposure"])
    }

    private fun jpeg(dir: Path, width: Int, height: Int, bright: Boolean = true): PreviewStatus.Ready {
        val file = dir.resolve("preview-$bright.jpg")
        val image = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
        for (y in 0 until height) for (x in 0 until width) image.setRGB(x, y, (x * 171 + y * 597) and 0xffff or (if (bright) 0xe00000 else 0))
        check(ImageIO.write(image, "jpg", file.toFile()))
        return PreviewStatus.Ready(file)
    }

    private suspend fun ImageRing.await(slot: Int, ready: PreviewStatus.Ready): Picture {
        while (picture(slot, ready).mark == "Loading…") yield()
        return picture(slot, ready).also { assertNull(it.mark) }
    }

    @Test
    fun twoThousandFramesStayBoundedAndRenderingKeepsOnlyItsOwnPicture(@TempDir dir: Path) = runBlocking {
        val ready = jpeg(dir, 32, 24)
        val limit = 32L * 24 * 4 * 4
        val ring = ImageRing(limit)
        val app = AppState(this)
        app.open(dir.resolve("test"), project(dir, 2000))
        val player = Player(app, 2000)
        player.play()
        val worker = launch { ring.run(32) }
        try {
            withTimeout(30_000) {
                for (n in 1..2000) {
                    ring.request(mapOf(n to ready))
                    ring.await(n, ready)
                    player.tick(((n - 1) * 1_000_000_000L + 23) / 24) { ring.picture(it, ready).mark == null }
                    assertEquals(n, app.currentFrame.value)
                    assertTrue(ring.bytes in 1..limit)
                }
            }
            assertEquals(0L, player.dropped)
            assertNull(ring.picture(1, PreviewStatus.Rendering).bitmap)
            ring.request(mapOf(1 to PreviewStatus.Rendering))
            withTimeout(5000) { ring.await(1, ready) }
            assertNotNull(ring.picture(1, PreviewStatus.Rendering).bitmap)
            val stale = ring.picture(2000, PreviewStatus.Rendering)
            assertNotNull(stale.bitmap)
            assertEquals("Rendering…", stale.mark)
            assertEquals("bad raw", ring.picture(2000, PreviewStatus.Failed("bad raw")).mark)
        } finally { worker.cancelAndJoin() }
    }

    @Test
    fun linkedPanesRetainMagnificationWhenStepping(@TempDir dir: Path) = runBlocking {
        val app = AppState(this)
        app.open(dir.resolve("test"), project(dir, 2))
        val viewer = Viewer(app, 2)
        val ready = jpeg(dir, 64, 48)
        viewer.statuses = mapOf(1 to ready, 2 to ready)
        val worker = launch { viewer.ring.run(64) }
        try {
            viewer.ring.request(viewer.statuses)
            withTimeout(5000) { viewer.ring.await(2, ready) }
            viewer.zoom.set(2f)
            viewer.zoom.pan(Offset(0.2f, 0.1f))
            viewer.player.step(1)
            val scene = OffscreenRenderer.render("linked", 808, 330) { CompareView(viewer) }
            assertEquals(2f, viewer.zoom.scale)
            assertEquals(Offset(0.2f, 0.1f), viewer.zoom.offset)
            assertEquals(scene.pixel(200, 150), scene.pixel(608, 150))
            assertTrue(scene.pixel(200, 150) ushr 16 and 255 > 80)
            viewer.zoom.set(1f)
            assertEquals(Offset.Zero, viewer.zoom.offset)
        } finally { worker.cancelAndJoin() }
    }

    @OptIn(ExperimentalComposeUiApi::class)
    @Test
    fun decodeAndPresent1920Offscreen(@TempDir dir: Path) = runBlocking {
        val light = jpeg(dir, 1920, 1080)
        val dark = jpeg(dir, 1920, 1080, false)
        fun ready(n: Int) = if (n % 2 == 0) dark else light
        val ring = ImageRing()
        val worker = launch { ring.run(1920) }
        val zoom = Zoom()
        var picture by mutableStateOf(Picture(null, null))
        val scene = ImageComposeScene(1920, 1080, Density(1f)) {
            Preview(picture, zoom, Modifier.fillMaxSize())
        }
        try {
            suspend fun present(n: Int) {
                ring.request((n..n + 5).associateWith(::ready))
                picture = ring.await(n, ready(n))
                assertEquals(1920, picture.bitmap?.width)
                // An offscreen scene can deliver recomposition on the next draw.
                // Charge every draw to the benchmark; count only the expected pixels.
                do {
                    val shown = scene.render().use { image ->
                        assertEquals(1920, image.width)
                        Bitmap.makeFromImage(image).use { pixels ->
                            val red = pixels.getColor(960, 540) ushr 16 and 255
                            (n % 2 == 1) == (red > 100)
                        }
                    }
                    if (!shown) yield()
                } while (!shown)
            }
            withTimeout(30_000) {
                present(1)
                val start = System.nanoTime()
                for (n in 2..49) present(n)
                val fps = 48e9 / (System.nanoTime() - start)
                val app = AppState(this)
                app.open(dir.resolve("benchmark"), project(dir, 25))
                val player = Player(app, 25)
                player.play()
                val epoch = System.nanoTime()
                player.tick(epoch) { true }
                while (app.playback.value == PlaybackState.PLAYING) {
                    delay(4)
                    val last = app.currentFrame.value
                    player.tick(System.nanoTime()) { ring.picture(it + 48, ready(it + 48)).mark == null }
                    if (last != app.currentFrame.value) present(app.currentFrame.value + 48)
                }
                val report = "1920×1080 JPEG decode and offscreen presentation: $fps fps, " +
                    "reaches 24 fps: ${fps >= 24}, dropped during 24 fps playback: ${player.dropped}"
                println(report)
                val output = Path.of(System.getProperty("keylapse.test.outputDir"))
                Files.createDirectories(output)
                Files.writeString(output.resolve("playback.txt"), report)
            }
        } finally {
            scene.close()
            worker.cancelAndJoin()
        }
        Unit
    }

    private fun jpegAt(file: Path, width: Int, height: Int) {
        val image = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
        for (y in 0 until height) for (x in 0 until width) image.setRGB(x, y, 0x30a060 + x * 3)
        check(ImageIO.write(image, "jpg", file.toFile()))
    }

    @OptIn(ExperimentalComposeUiApi::class)
    @Test
    fun theFullPictureReplacesTheDraftAtTheSameZoomAndPositionAndNeverTheOtherWayRound(@TempDir dir: Path) = runBlocking {
        // The draft is a pixel different in shape from the full picture.
        jpegAt(dir.resolve("draft.jpg"), 60, 45)
        jpegAt(dir.resolve("full.jpg"), 64, 47)
        val draft = PreviewStatus.Ready(dir.resolve("draft.jpg"), draft = true, fullComing = true, picture = "p")
        val full = PreviewStatus.Ready(dir.resolve("full.jpg"), picture = "p")
        val ring = ImageRing()
        val worker = launch { ring.run(64) }
        val zoom = Zoom()
        var picture by mutableStateOf(Picture(null, null))
        val scene = ImageComposeScene(320, 240, Density(1f)) { Preview(picture, zoom, Modifier.fillMaxSize()) }
        try {
            withTimeout(10_000) {
                ring.request(mapOf(1 to draft))
                while (ring.peek(1) == null) yield()
                val first = ring.picture(1, draft)
                assertTrue(first.draft, "the draft says its full preview is coming")
                assertNull(first.mark)
                zoom.set(2f)
                zoom.pan(Offset(0.2f, 0.1f))
                picture = first
                scene.render().close()

                ring.request(mapOf(1 to full))
                // While the full picture loads, the draft stays, with no "Loading…" between.
                val between = ring.picture(1, full)
                if (ring.peek(1)?.width == 60) {
                    assertNull(between.mark)
                    assertTrue(between.draft)
                }
                while (ring.peek(1)?.width != 64) yield()
                val swapped = ring.picture(1, full)
                assertFalse(swapped.draft)
                assertNull(swapped.mark)
                assertEquals(64, swapped.bitmap?.width)
                assertEquals(60f / 45, swapped.aspect, "laid out like the draft, so nothing moves")
                picture = swapped
                scene.render().close()
                assertEquals(2f, zoom.scale)
                assertEquals(Offset(0.2f, 0.1f), zoom.offset)

                // A draft of the same settings never replaces the full picture.
                ring.request(mapOf(1 to draft))
                repeat(20) { yield() }
                assertEquals(64, ring.peek(1)?.width)
                val again = ring.picture(1, draft)
                assertFalse(again.draft)
                assertNull(again.mark)
                // Other settings are another picture: its draft is loaded.
                ring.request(mapOf(1 to draft.copy(picture = "q")))
                while (ring.peek(1)?.width != 60) yield()
            }
        } finally {
            scene.close()
            worker.cancelAndJoin()
        }
        Unit
    }

    private fun twoEngineProject(dir: Path, count: Int): Project {
        val key = ControlKey("exposure", InterpolationKind.LINEAR, SettingValue.Numeric(0.0))
        val record = EngineRecord(
            version = "1", keyframes = KeyframeLayer(listOf(Keyframes(key, listOf(Keyframe(1, SettingValue.Numeric(1.0)))))),
        )
        return Project(
            dir.toString(), (1..count).map { FrameRecord("$it.raw", 1, 1) }, EngineRef("adobe", "1"),
            preview = PreviewSettings(64, 48), engines = mapOf("adobe" to record, "rawtherapee" to record),
        )
    }

    private fun red(picture: Picture) = picture.bitmap!!.asSkiaBitmap().getColor(2, 2) ushr 16 and 255

    @Test
    fun switchingEngineWhilePlayingKeepsPlayingAndLaterFramesComeFromTheChosenEngine(@TempDir dir: Path) = runBlocking {
        val app = AppState(this)
        app.open(dir.resolve("test"), twoEngineProject(dir, 10))
        val adobe = Files.createDirectory(dir.resolve("a")).let { jpeg(it, 64, 48, bright = true) }
        val other = Files.createDirectory(dir.resolve("r")).let { jpeg(it, 64, 48, bright = false) }
        val viewer = Viewer(app, 10)
        viewer.wanted = "adobe"
        viewer.beginEngine("adobe")
        viewer.statuses = (1..10).associateWith { adobe }
        val worker = launch { viewer.ring.run(64) }
        suspend fun load(engine: String, statuses: Map<Int, PreviewStatus>, frames: IntRange) {
            viewer.ring.request(frames.associate { viewer.ringSlot(engine, it) to statuses[it] })
            withTimeout(10_000) { while (frames.any { viewer.ring.peek(viewer.ringSlot(engine, it)) == null }) yield() }
        }
        try {
            load("adobe", viewer.statuses, 1..8)
            assertNull(viewer.picture(5).mark)
            assertTrue(red(viewer.picture(5)) > 0x80)
            val player = viewer.player
            player.rate(30)
            player.loop = true
            app.chooseFrame(2)
            player.play()
            player.tick(0) { true }
            player.tick(100_000_000) { true }
            assertEquals(5, app.currentFrame.value)
            viewer.zoom.set(2f)
            val steps = app.history.value?.entries?.size

            // Switch: through the same path as the left panel, which makes no history step.
            assertTrue(app.switchEngine(EngineRef("rawtherapee", "1")))
            assertEquals(steps, app.history.value?.entries?.size)
            viewer.wanted = "rawtherapee"
            viewer.beginEngine("rawtherapee")
            viewer.statuses = (1..10).associateWith { other }
            assertEquals(PlaybackState.PLAYING, app.playback.value)
            assertEquals(30, player.fps)
            assertTrue(player.loop)
            assertEquals(5, app.currentFrame.value)
            assertEquals(2f, viewer.zoom.scale)

            // Not loaded yet: the previous engine's picture stays, marked with its own engine, never as the chosen one.
            val before = viewer.picture(5)
            assertTrue(red(before) > 0x80)
            assertEquals("Showing Adobe until RawTherapee is ready", before.mark)

            player.tick(200_000_000) { viewer.picture(it).mark == null }
            assertEquals(PlaybackState.PLAYING, app.playback.value)
            assertEquals(8, app.currentFrame.value)
            load("rawtherapee", viewer.statuses, 5..10)
            player.tick(300_000_000) { viewer.picture(it).mark == null }
            assertEquals(PlaybackState.PLAYING, app.playback.value)
            assertEquals(1, app.currentFrame.value) // the loop wrapped round from 8
            player.tick(400_000_000) { true }
            assertEquals(4, app.currentFrame.value)
            load("rawtherapee", viewer.statuses, 1..4)
            val shown = viewer.picture(4)
            assertNull(shown.mark)
            assertTrue(red(shown) < 0x80)
        } finally { worker.cancelAndJoin() }
    }

    @Test
    fun switchingEngineWhileStoppedKeepsFrameZoomAndReference(@TempDir dir: Path) = runBlocking {
        val app = AppState(this)
        app.open(dir.resolve("test"), twoEngineProject(dir, 10))
        val viewer = Viewer(app, 10)
        viewer.wanted = "adobe"
        viewer.beginEngine("adobe")
        app.chooseFrame(7)
        viewer.reference = 3
        viewer.zoom.set(4f)
        viewer.zoom.pan(Offset(0.1f, 0.2f))
        viewer.player.rate(48)
        assertTrue(app.switchEngine(EngineRef("rawtherapee", "1")))
        viewer.wanted = "rawtherapee"
        viewer.beginEngine("rawtherapee")
        assertEquals(7, app.currentFrame.value)
        assertEquals(3, viewer.reference)
        assertEquals(4f, viewer.zoom.scale)
        assertEquals(Offset(0.1f, 0.2f), viewer.zoom.offset)
        assertEquals(48, viewer.player.fps)
        assertEquals(PlaybackState.STOPPED, app.playback.value)
    }

    @Test
    fun nextEngineGoesRoundTheSetUpEnginesAndHasItsOwnKey() = runBlocking {
        val project = twoEngineProject(Path.of("src"), 3)
        assertEquals(listOf("adobe", "rawtherapee"), setUpEngineIds(project))
        assertEquals("rawtherapee", nextSetUpEngine(project))
        assertEquals("adobe", nextSetUpEngine(project.withEngine(EngineRef("rawtherapee", "1"))))
        assertNull(nextSetUpEngine(project.copy(engines = project.engines - "rawtherapee")))
        assertNull(nextSetUpEngine(null))
        var asked = 0
        val commands = shortcuts(true, AppState(this), nextEngine = { asked++ }) {}
        assertEquals(commands.count { it.keys != null }, commands.mapNotNull { it.keys }.distinct().size)
        val next = commands.single { it.label == "Next engine" }
        assertEquals("View", next.menu)
        next.invoke()
        assertEquals(1, asked)
    }

    /** A deflicker run under the test's control: it applies (or not) when [gate] opens. */
    private class FakeRuns(private val scope: CoroutineScope, private val onApply: () -> Unit = {}) : DeflickerRuns {
        var starts = 0
        var cancels = 0
        var message: String? = null
        var applyOnFinish = true
        val gate = CompletableDeferred<Unit>()
        private var job: Job? = null
        private var appliedJob: Job? = null
        override fun start(open: (Project) -> Pair<io.github.brianm998.keylapse.engine.RawEngine, PreviewCache>): Job? {
            if (job?.isActive == true) return null
            starts++
            val running = scope.launch {
                gate.await()
                if (applyOnFinish) { onApply(); appliedJob = coroutineContext[Job] }
            }
            job = running
            return running
        }
        override fun current() = job?.takeIf { it.isActive }
        override fun applied(job: Job) = appliedJob === job
        override fun message() = message
        override fun cancel() { cancels++; message = "Cancelled"; job?.cancel() }
    }

    private val noEngine: (Project) -> Pair<io.github.brianm998.keylapse.engine.RawEngine, PreviewCache> = { error("not opened") }

    private suspend fun untilState(preview: SequencePreview, want: (SequencePreviewState) -> Boolean) =
        withTimeout(5_000) { while (!want(preview.state.value)) delay(5) }

    private fun updating(scope: CoroutineScope, app: AppState, runs: FakeRuns) =
        SequencePreview({ app.sequence.value?.project }, { 0L }, runs, scope)

    @Test
    fun updateAndPreviewRunsDeflickerThenWaitsForTheNewPicturesThenPlays(@TempDir dir: Path) = runBlocking {
        val app = openTen(this, dir)
        val runs = FakeRuns(this) { edit(app, 0.5) }
        val preview = updating(this, app, runs)
        val old = readiness(app, 10, 0)
        preview.observe(old)
        preview.updateAndPreview(noEngine)
        assertEquals(SequencePreviewState.UpdatingDeflicker, preview.state.value)
        preview.observe(old)
        assertEquals(SequencePreviewState.UpdatingDeflicker, preview.state.value, "the old pictures never play")
        runs.gate.complete(Unit)
        untilState(preview) { it is SequencePreviewState.Waiting }
        preview.observe(old)
        assertIs<SequencePreviewState.Waiting>(preview.state.value, "the old pictures still do not play")
        assertEquals(PlaybackState.STOPPED, app.playback.value)
        preview.observe(readiness(app, 10, 0))
        assertEquals(SequencePreviewState.Playing(emptyList()), preview.state.value)
        withTimeout(5_000) { preview.starts.first() }
    }

    @Test
    fun aCancelledOrFailedRunEndsIdleWithItsMessageAndNothingPlays(@TempDir dir: Path) = runBlocking {
        val app = openTen(this, dir)
        val runs = FakeRuns(this)
        val preview = updating(this, app, runs)
        preview.updateAndPreview(noEngine)
        preview.cancel()
        assertEquals(SequencePreviewState.Idle(), preview.state.value)
        assertEquals(1, runs.cancels)
        runs.gate.complete(Unit)
        delay(100)
        assertEquals(SequencePreviewState.Idle(), preview.state.value)

        val failing = FakeRuns(this).also { it.applyOnFinish = false; it.message = "Deflicker failed." }
        val second = updating(this, app, failing)
        second.updateAndPreview(noEngine)
        failing.gate.complete(Unit)
        untilState(second) { it is SequencePreviewState.Idle }
        assertEquals(SequencePreviewState.Idle("Deflicker failed."), second.state.value)
        second.observe(readiness(app, 10, 0))
        assertEquals(SequencePreviewState.Idle("Deflicker failed."), second.state.value)
    }

    @Test
    fun cancelDuringTheWaitEndsItAndARunGoingOnIsJoinedNotRestarted(@TempDir dir: Path) = runBlocking {
        val app = openTen(this, dir)
        val runs = FakeRuns(this) { edit(app, 0.5) }
        val preview = updating(this, app, runs)
        runs.start(noEngine)
        preview.updateAndPreview(noEngine)
        assertEquals(1, runs.starts, "joined, not started again")
        runs.gate.complete(Unit)
        untilState(preview) { it is SequencePreviewState.Waiting }
        preview.cancel()
        assertEquals(SequencePreviewState.Idle(), preview.state.value)
        preview.observe(readiness(app, 10, 0))
        assertEquals(SequencePreviewState.Idle(), preview.state.value)
    }

    @Test
    fun anEditDuringTheWaitKeepsWaitingAndOrdinaryPlayEndsOnlyTheWishToPlay(@TempDir dir: Path) = runBlocking {
        val app = openTen(this, dir)
        val runs = FakeRuns(this) { edit(app, 0.5) }
        val preview = updating(this, app, runs)
        preview.updateAndPreview(noEngine)
        runs.gate.complete(Unit)
        untilState(preview) { it is SequencePreviewState.Waiting }
        edit(app, 0.75)
        assertIs<SequencePreviewState.Waiting>(preview.state.value)

        val again = FakeRuns(this)
        val other = updating(this, app, again)
        other.updateAndPreview(noEngine)
        other.playbackChanged(PlaybackState.PLAYING)
        assertEquals(SequencePreviewState.Idle(), other.state.value)
        assertEquals(0, again.cancels, "the run goes on")
        again.gate.complete(Unit)
        delay(100)
        assertEquals(SequencePreviewState.Idle(), other.state.value)
    }

    @Test
    fun theNoticeFollowsStaleNotAppliedClearUndoRedoAndEngineSwitch(@TempDir dir: Path) = runBlocking {
        val app = openTen(this, dir)
        fun notice() = deflickerNotice(app.sequence.value!!.project)
        // Offsets without an analysis: an old project, no notice.
        assertNull(notice())
        val none = project(Path.of("src"), 10).withDeflicker(DeflickerLayer(), null)
        app.open(dir.resolve("other"), none)
        assertEquals("Deflicker not applied", notice())
        val analysis = io.github.brianm998.keylapse.core.deflicker.DeflickerAnalysis(
            emptyMap(), io.github.brianm998.keylapse.core.deflicker.Smoothing.Auto, null, DeflickerState.CONVERGED)
        app.execute(EditCommand.ApplyDeflicker(DeflickerLayer(mapOf(1 to 0.1)), analysis))
        assertNull(notice())
        edit(app, 1.0)
        assertEquals("Deflicker is out of date", notice())
        app.undo()
        assertNull(notice())
        app.redo()
        assertEquals("Deflicker is out of date", notice())
        app.execute(EditCommand.ClearDeflicker)
        assertEquals("Deflicker not applied", notice())
    }

    private fun readiness(app: AppState, ready: Int, waiting: Int, failed: List<Int> = emptyList(), why: String? = null) =
        PreviewReadiness(app.sequence.value!!.project, ready, waiting, failed, why)

    private fun openTen(scope: CoroutineScope, dir: Path): AppState =
        AppState(scope).also { it.open(dir.resolve("test"), project(Path.of("src"), 10)) }

    private fun edit(app: AppState, value: Double) =
        app.execute(EditCommand.ChangeBaseValue(ControlKey("exposure", InterpolationKind.LINEAR, SettingValue.Numeric(0.0)), SettingValue.Numeric(value)))

    @Test
    fun previewSequencePlaysFromFrameOneAtOnceWhenEveryFrameIsReadyAndDropsNothing(@TempDir dir: Path) = runBlocking {
        val app = openTen(this, dir)
        app.chooseFrame(7)
        app.sequencePreview.observe(readiness(app, 10, 0))
        app.sequencePreview.request()
        assertEquals(SequencePreviewState.Playing(emptyList()), app.sequencePreview.state.value)
        withTimeout(5_000) { app.sequencePreview.starts.first() }
        val player = Player(app, 10)
        player.playFromStart()
        assertEquals(1, app.currentFrame.value)
        assertEquals(PlaybackState.PLAYING, app.playback.value)
        player.tick(0) { true }
        player.tick(41_666_667) { true }
        assertEquals(2, app.currentFrame.value)
        assertEquals(0L, player.dropped)
        player.tick(1_000_000_000) { true }
        assertEquals(PlaybackState.STOPPED, app.playback.value)
        assertEquals(SequencePreviewState.Finished(emptyList()), app.sequencePreview.state.value)
    }

    @Test
    fun previewSequenceWaitsShowsTheProgressAndStartsByItself(@TempDir dir: Path) = runBlocking {
        var now = 0L
        val app = AppState(this).also { it.open(dir.resolve("test"), project(Path.of("src"), 10)) }
        val preview = SequencePreview({ app.sequence.value?.project }, { now })
        preview.request()
        preview.observe(readiness(app, 4, 6))
        val waiting = preview.state.value as SequencePreviewState.Waiting
        assertEquals(4, waiting.ready)
        assertEquals(10, waiting.total)
        assertEquals("4 of 10", SequencePreview.waitingText(waiting))
        assertEquals("412 of 832, about 6 min left", SequencePreview.waitingText(SequencePreviewState.Waiting(412, 832, 360, emptyList())))
        assertEquals(PlaybackState.STOPPED, app.playback.value, "nothing plays while waiting")
        preview.observe(readiness(app, 10, 0))
        assertEquals(SequencePreviewState.Playing(emptyList()), preview.state.value)
    }

    @Test
    fun playNowStartsAtOnceAndCancelAndOrdinaryPlayAndClosingEndTheWait(@TempDir dir: Path) = runBlocking {
        val app = openTen(this, dir)
        val preview = app.sequencePreview
        preview.request()
        preview.observe(readiness(app, 3, 7))
        preview.playNow()
        assertIs<SequencePreviewState.Playing>(preview.state.value)
        app.setPlayback(PlaybackState.PLAYING)
        app.setPlayback(PlaybackState.STOPPED)
        assertEquals(SequencePreviewState.Finished(emptyList()), preview.state.value)

        preview.request()
        assertIs<SequencePreviewState.Waiting>(preview.state.value)
        preview.cancel()
        assertEquals(SequencePreviewState.Idle(), preview.state.value)

        preview.request()
        Player(app, 10).play()
        assertEquals(SequencePreviewState.Idle(), preview.state.value)
        app.setPlayback(PlaybackState.STOPPED)

        preview.request()
        app.closeSequence()
        assertEquals(SequencePreviewState.Idle(), preview.state.value)
    }

    @Test
    fun anEditWhileWaitingKeepsWaitingForTheNewPicturesAndAnEngineSwitchEndsTheWait(@TempDir dir: Path) = runBlocking {
        val app = openTen(this, dir)
        val preview = app.sequencePreview
        val before = readiness(app, 10, 0)
        preview.request()
        preview.observe(readiness(app, 6, 4))
        edit(app, 1.0)
        // The previews have not seen the edit yet: what they still say is about the old pictures.
        preview.observe(before)
        assertIs<SequencePreviewState.Waiting>(preview.state.value)
        preview.observe(readiness(app, 9, 1))
        assertIs<SequencePreviewState.Waiting>(preview.state.value)
        app.undo()
        // Undo gives back the old project, whose pictures are all there.
        preview.observe(before)
        assertIs<SequencePreviewState.Playing>(preview.state.value)

        val second = AppState(this).also { it.open(dir.resolve("test"), twoEngineProject(Path.of("src"), 10)) }
        val other = second.sequencePreview
        other.request()
        other.observe(readiness(second, 2, 8))
        assertTrue(second.switchEngine(EngineRef("rawtherapee", "1")))
        other.observe(PreviewReadiness(second.sequence.value!!.project, 2, 8, emptyList()))
        assertEquals(SequencePreviewState.Idle(), other.state.value)
    }

    @Test
    fun failedFramesDoNotBlockTheStartAreListedAndAnEngineThatCannotRenderEndsItWithTheReason(@TempDir dir: Path) = runBlocking {
        val app = openTen(this, dir)
        val preview = app.sequencePreview
        preview.request()
        preview.observe(readiness(app, 6, 2, failed = listOf(9, 10)))
        assertEquals(listOf(9, 10), (preview.state.value as SequencePreviewState.Waiting).failed)
        preview.observe(readiness(app, 8, 0, failed = listOf(9, 10)))
        assertEquals(SequencePreviewState.Playing(listOf(9, 10)), preview.state.value)
        assertEquals("2 frames failed", SequencePreview.failedText(listOf(9, 10)))
        app.setPlayback(PlaybackState.PLAYING)
        app.setPlayback(PlaybackState.STOPPED)
        assertEquals(SequencePreviewState.Finished(listOf(9, 10)), preview.state.value)

        preview.observe(readiness(app, 0, 0, why = "RawTherapee is not installed"))
        preview.request()
        assertEquals(SequencePreviewState.Idle("RawTherapee is not installed"), preview.state.value)
    }

    @Test
    fun previewSequenceFromTheFrameWindowLeavesTheMainViewAndDoesNotRaiseIt(@TempDir dir: Path) = runBlocking {
        val app = openTen(this, dir)
        app.setViewMode(ViewMode.COMPARE)
        app.openFrameWindow()
        app.setViewMode(ViewMode.COMPARE)
        app.chooseFrame(6)
        val raised = app.frameRaise.value
        app.sequencePreview.observe(readiness(app, 10, 0))
        app.sequencePreview.request()
        withTimeout(5_000) { app.sequencePreview.starts.first() }
        Player(app, 10).playFromStart()
        assertEquals(1, app.currentFrame.value)
        assertEquals(PlaybackState.PLAYING, app.playback.value)
        assertEquals(ViewMode.COMPARE, app.viewMode.value)
        assertEquals(raised, app.frameRaise.value)
    }

    @Test
    fun viewMenuHasPreviewSequence(@TempDir dir: Path) = runBlocking {
        val app = openTen(this, dir)
        val item = shortcuts(true, app) {}.single { it.label == "Preview Sequence" }
        assertEquals("View", item.menu)
        app.sequencePreview.observe(readiness(app, 10, 0))
        item.invoke()
        assertIs<SequencePreviewState.Playing>(app.sequencePreview.state.value)
    }

    /** Offscreen only; the real menu bar and window are [UNTESTED]. */
    @Test
    fun theFrameWindowCommandFollowsTheStateAndDoesWhatTheButtonDoes(@TempDir dir: Path) = runBlocking {
        val app = AppState(this)
        for (meta in listOf(true, false)) {
            val commands = shortcuts(meta, app) {}
            assertEquals(commands.count { it.keys != null }, commands.mapNotNull { it.keys }.distinct().size)
            val c = commands.single { it.keys == KeyShortcut(Key.F, meta = meta, ctrl = !meta, shift = true) }
            assertEquals("View", c.menu)
            // No sequence: disabled, and the shortcut does nothing.
            assertFalse(c.enabled())
            assertEquals("Open Frame in New Window", c.title())
            c.invoke()
            assertFalse(app.frameDetached.value)
            app.open(dir.resolve("test"), project(Path.of("src"), 10))
            assertTrue(c.enabled())
            c.invoke()
            assertTrue(app.frameDetached.value)
            assertEquals("Close Frame Window", c.title())
            val item = appMenuModel(menuInputs(meta, commands)).single { it.name == "View" }.entries.single { it.keys == c.keys }
            assertEquals("Close Frame Window", item.label)
            assertTrue(item.enabled)
            item.run()
            assertFalse(app.frameDetached.value)
            assertEquals(ViewMode.FRAME, app.viewMode.value)
            app.closeSequence()
            assertFalse(appMenuModel(menuInputs(meta, commands)).single { it.name == "View" }.entries.single { it.keys == c.keys }.enabled)
        }
    }

    private val analysis = io.github.brianm998.keylapse.core.deflicker.DeflickerAnalysis(
        emptyMap(), io.github.brianm998.keylapse.core.deflicker.Smoothing.Auto, null, DeflickerState.CONVERGED)

    @Test
    fun aPictureWithoutDeflickerDiffersFromTheCorrectedOneOnlyByTheOffset(@TempDir dir: Path) {
        val src = Files.createDirectory(dir.resolve("src"))
        Files.write(src.resolve("1.raw"), byteArrayOf(1))
        val p = project(src, 1).withKeyframes(KeyframeLayer(listOf(Keyframes(
            ControlKey("exposure", InterpolationKind.LINEAR, SettingValue.Numeric(0.0)), listOf(Keyframe(1, SettingValue.Numeric(0.5)))))))
        val controls = FakeEngine(dir.resolve("out")).controls("1.0")
        val jobs = PreviewJobs(p, controls)
        val off = jobs.job(1, deflicker = false)
        assertEquals(PreviewJobs(p.withDeflicker(DeflickerLayer(), null), controls).job(1), off)
        assertEquals(SettingValue.Numeric(0.5), off.settings["exposure"])
        assertEquals(SettingValue.Numeric(1.5), jobs.job(1).settings["exposure"])
        assertEquals(jobs.job(1).settings - "exposure", off.settings - "exposure")
    }

    @Test
    fun theDeflickerSwitchIsAViewSettingThatFollowsUndoRedoClearAndNewSequences(@TempDir dir: Path) = runBlocking {
        val app = AppState(this, saveFile = { _, _ -> })
        app.open(dir.resolve("a"), project(Path.of("src"), 10))
        assertTrue(app.deflickerShown.value)
        assertTrue(app.hasDeflickerOffsets())
        val history = app.history.value
        val seq = app.sequence.value
        app.setDeflickerShown(false)
        assertFalse(app.deflickerShown.value)
        // A view setting only: no project, history or save change.
        assertSame(history, app.history.value)
        assertSame(seq, app.sequence.value)
        app.toggleDeflicker()
        assertTrue(app.deflickerShown.value)
        // A deflicker run that is applied, and Clear, bring it back on.
        app.setDeflickerShown(false)
        app.execute(EditCommand.ApplyDeflicker(DeflickerLayer(mapOf(1 to 0.3)), analysis))
        assertTrue(app.deflickerShown.value)
        app.setDeflickerShown(false)
        app.execute(EditCommand.ClearDeflicker)
        assertTrue(app.deflickerShown.value)
        // Without offsets it cannot be turned off.
        assertFalse(app.hasDeflickerOffsets())
        app.setDeflickerShown(false)
        assertTrue(app.deflickerShown.value)
        // Undo brings the offsets back; off, then redo (Clear) ends with it on again.
        app.undo()
        assertTrue(app.hasDeflickerOffsets())
        app.setDeflickerShown(false)
        assertFalse(app.deflickerShown.value)
        app.redo()
        assertFalse(app.hasDeflickerOffsets())
        assertTrue(app.deflickerShown.value)
        // A sequence that opens starts with it on.
        app.undo()
        app.setDeflickerShown(false)
        app.open(dir.resolve("b"), project(Path.of("src"), 10))
        assertTrue(app.deflickerShown.value)
        app.setDeflickerShown(false)
        app.closeSequence()
        assertTrue(app.deflickerShown.value)
    }

    @Test
    fun theDeflickerSwitchFollowsAnEngineSwitchAndHasAMenuItemWithoutAKey(@TempDir dir: Path) = runBlocking {
        val app = AppState(this, saveFile = { _, _ -> })
        // Only "adobe" has an offset layer: the other engine's record has none.
        app.open(dir.resolve("a"), twoEngineProject(dir, 10))
        val item = shortcuts(true, app) {}.single { it.label == "Show Deflicker" }
        assertEquals("View", item.menu)
        assertNull(item.keys)
        assertFalse(item.enabled())
        app.execute(EditCommand.ApplyDeflicker(DeflickerLayer(mapOf(1 to 0.3)), analysis))
        assertTrue(item.enabled())
        item.invoke()
        assertFalse(app.deflickerShown.value)
        assertTrue(app.switchEngine(EngineRef("rawtherapee", "1")))
        assertFalse(app.hasDeflickerOffsets())
        assertTrue(app.deflickerShown.value)
        assertFalse(item.enabled())
    }

    @Test
    fun aPreviewSequenceWithTheSwitchOffWaitsForTheUncorrectedPicturesAndASwitchNeverStartsItEarly(@TempDir dir: Path) = runBlocking {
        val app = openTen(this, dir)
        fun reading(ready: Int, plain: Boolean) = PreviewReadiness(app.sequence.value!!.project, ready, 10 - ready, emptyList(), null, plain)
        app.sequencePreview.observe(reading(5, false))
        app.sequencePreview.request()
        assertIs<SequencePreviewState.Waiting>(app.sequencePreview.state.value)
        // Switched while waiting: the corrected pictures are not the ones waited for, whatever they say.
        app.setDeflickerShown(false)
        assertIs<SequencePreviewState.Waiting>(app.sequencePreview.state.value)
        app.sequencePreview.observe(reading(10, false))
        assertIs<SequencePreviewState.Waiting>(app.sequencePreview.state.value, "a reading for the other setting starts nothing")
        app.sequencePreview.observe(reading(6, true))
        assertEquals(6, (app.sequencePreview.state.value as SequencePreviewState.Waiting).ready)
        app.sequencePreview.observe(reading(10, true))
        assertIs<SequencePreviewState.Playing>(app.sequencePreview.state.value)
        // Switching back while waiting for the corrected ones, whose last reading is complete, starts it: they are there.
        app.sequencePreview.reset()
        app.sequencePreview.observe(reading(3, true))
        app.sequencePreview.request()
        app.sequencePreview.observe(reading(10, false))
        assertIs<SequencePreviewState.Waiting>(app.sequencePreview.state.value)
        app.setDeflickerShown(true)
        assertIs<SequencePreviewState.Playing>(app.sequencePreview.state.value)
    }

    @Test
    fun switchingDeflickerWhilePlayingKeepsPlayingFromTheSameFrameAndTheLabelNamesThePicture(@TempDir dir: Path) = runBlocking {
        val app = AppState(this, saveFile = { _, _ -> })
        app.open(dir.resolve("test"), project(dir, 10))
        val corrected = Files.createDirectory(dir.resolve("c")).let { jpeg(it, 64, 48, bright = true) }
        val plain = Files.createDirectory(dir.resolve("p")).let { jpeg(it, 64, 48, bright = false) }
        val viewer = Viewer(app, 10)
        viewer.wanted = "fake"
        viewer.beginEngine("fake")
        viewer.statuses = (1..5).associateWith { corrected }
        viewer.plainStatuses = (1..5).associateWith { plain }
        val worker = launch { viewer.ring.run(64) }
        try {
            viewer.ring.request(
                (1..5).associate { viewer.ringSlot("fake", it) to viewer.statuses[it] } +
                    (1..5).associate { viewer.ringSlot("fake", plainSlot(it)) to viewer.plainStatuses[it] },
            )
            withTimeout(10_000) { while (viewer.ring.peek(viewer.ringSlot("fake", plainSlot(5))) == null || viewer.ring.peek(viewer.ringSlot("fake", 5)) == null) yield() }
            val player = viewer.player
            app.chooseFrame(2)
            player.play()
            player.tick(0) { true }
            player.tick(125_000_000) { viewer.playbackPicture(it).mark == null }
            assertEquals(5, app.currentFrame.value)
            assertNull(viewer.playbackPicture(5).boost)
            assertTrue(red(viewer.playbackPicture(5)) > 0x80)
            // Off, while playing: same frame, still playing, the uncorrected picture is marked as such.
            app.setDeflickerShown(false)
            viewer.deflickerOff = true
            assertEquals(PlaybackState.PLAYING, app.playback.value)
            assertEquals(5, app.currentFrame.value)
            val off = viewer.playbackPicture(5)
            assertEquals(WITHOUT_DEFLICKER_LABEL, off.boost)
            assertTrue(red(off) < 0x80)
            // A frame whose uncorrected picture is not there yet counts as dropped, as any missing picture does.
            player.tick(250_000_000) { viewer.playbackPicture(it).mark == null }
            assertEquals(8, app.currentFrame.value)
            assertEquals(PlaybackState.PLAYING, app.playback.value)
            assertTrue(player.dropped >= 1)
            // Boost shows the boosted corrected picture while paused and says "Boost", not "Without deflicker".
            app.setPlayback(PlaybackState.STOPPED)
            viewer.boostActive = true
            viewer.boostStatuses = emptyMap()
            val paused = viewer.picture(5, plain = true)
            assertNotEquals(WITHOUT_DEFLICKER_LABEL, paused.boost)
            viewer.boostActive = false
            viewer.deflickerOff = false
            app.setDeflickerShown(true)
            assertNull(viewer.playbackPicture(5).boost)
        } finally { worker.cancelAndJoin() }
    }

    /** The label is drawn offscreen in the Frame view, also when the same view is the frame window's. */
    @Test
    fun theFrameViewAndTheFrameWindowMarkThePictureWithoutDeflicker(@TempDir dir: Path) = runBlocking {
        val app = AppState(this, saveFile = { _, _ -> })
        app.open(dir.resolve("test"), project(dir, 3))
        val corrected = Files.createDirectory(dir.resolve("c")).let { jpeg(it, 64, 48, bright = true) }
        val plain = Files.createDirectory(dir.resolve("p")).let { jpeg(it, 64, 48, bright = false) }
        val viewer = Viewer(app, 3)
        viewer.wanted = "fake"
        viewer.beginEngine("fake")
        viewer.statuses = (1..3).associateWith { corrected }
        viewer.plainStatuses = (1..3).associateWith { plain }
        val worker = launch { viewer.ring.run(64) }
        try {
            viewer.ring.request(
                (1..3).associate { viewer.ringSlot("fake", it) to viewer.statuses[it] } +
                    (1..3).associate { viewer.ringSlot("fake", plainSlot(it)) to viewer.plainStatuses[it] },
            )
            withTimeout(10_000) { while (viewer.ring.peek(viewer.ringSlot("fake", plainSlot(1))) == null || viewer.ring.peek(viewer.ringSlot("fake", 1)) == null) yield() }
            for (detached in listOf(false, true)) {
                fun panel(off: Boolean): Int {
                    viewer.deflickerOff = off
                    val scene = ImageComposeScene(400, 300, Density(1f)) { io.github.brianm998.keylapse.app.theme.KeylapseTheme { FrameView(viewer, detached) } }
                    try {
                        scene.render().close()
                        val image = scene.render()
                        val bitmap = Bitmap.makeFromImage(image)
                        image.close()
                        // The label's own background (the panel colour) in the top right, below the window button.
                        val panelColor = io.github.brianm998.keylapse.app.theme.KeylapseColors.Panel.toArgb()
                        return (40 until 120).sumOf { y -> (200 until 400).count { x -> bitmap.getColor(x, y) == panelColor } }
                    } finally { scene.close() }
                }
                val without = panel(true)
                val with = panel(false)
                assertTrue(without > with + 200, "the label is drawn (detached=$detached): $without against $with")
            }
            assertEquals(WITHOUT_DEFLICKER_LABEL, viewer.picture(1, plain = true).boost)
        } finally { worker.cancelAndJoin() }
    }

    private fun menuInputs(meta: Boolean, commands: List<Shortcut>) = AppMenuInputs(
        meta = meta, commands = commands, recent = emptyList(), hasSequence = false, importRunning = false,
        testDataReady = null, testDataReason = null, helpTitle = "Help", guideTitle = "Guide",
        openFolder = {}, export = {}, exportTestData = {}, importFromCard = {}, cancelImport = {},
        settings = {}, suggest = {}, about = {}, guide = {}, quit = {},
    )
}
