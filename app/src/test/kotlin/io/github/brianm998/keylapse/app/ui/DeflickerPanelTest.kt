package io.github.brianm998.keylapse.app.ui

import androidx.compose.runtime.*
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.unit.Density
import io.github.brianm998.keylapse.app.state.*
import io.github.brianm998.keylapse.app.theme.KeylapseTheme
import io.github.brianm998.keylapse.app.ui.frame.ReferenceAreaOverlay
import io.github.brianm998.keylapse.app.ui.right.DeflickerPanel
import io.github.brianm998.keylapse.app.ui.right.StillJumping
import io.github.brianm998.keylapse.app.ui.right.deflickerStatusLine
import io.github.brianm998.keylapse.core.*
import io.github.brianm998.keylapse.core.deflicker.*
import io.github.brianm998.keylapse.engine.FakeEngine
import io.github.brianm998.keylapse.project.*
import io.github.brianm998.keylapse.render.deflicker.DeflickerStage
import io.github.brianm998.keylapse.render.preview.PreviewCache
import kotlinx.coroutines.*
import java.nio.file.Files
import kotlin.test.*

@OptIn(ExperimentalComposeUiApi::class)
class DeflickerPanelTest {
    @Test
    fun drawMoveResizeAndScaleWithThePicture() {
        var area by mutableStateOf<RelativeArea?>(null)
        val scene = ImageComposeScene(400, 200, Density(1f)) {
            ReferenceAreaOverlay(area, 1f) { area = it }
        }
        fun drag(start: Offset, end: Offset) {
            scene.sendPointerEvent(PointerEventType.Press, start)
            scene.sendPointerEvent(PointerEventType.Move, end)
            scene.render().close()
            scene.sendPointerEvent(PointerEventType.Release, end)
            scene.render().close()
        }
        try {
            scene.render().close()
            drag(Offset(200f, 100f), Offset(100f, 50f))
            assertEquals(RelativeArea(.25, .25, .5, .5), area)
            drag(Offset(150f, 75f), Offset(250f, 125f))
            assertEquals(RelativeArea(.5, .5, .75, .75), area)
            drag(Offset(300f, 150f), Offset(350f, 175f))
            assertEquals(Area(400, 200, 300, 150), area!!.pixels(800, 400))
        } finally {
            scene.close()
        }
    }

    @Test
    fun clickingAFrameThatStillJumpsSelectsIt() = runBlocking {
        val root = Files.createTempDirectory("panel")
        val source = Files.createDirectory(root.resolve("photos"))
        val frames = (1..9).map { FrameRecord(Files.createFile(source.resolve("f$it")).fileName.toString(), 0, 0) }
        val project = Project(source.toString(), frames, EngineRef("fake", "1.0"))
        val app = AppState(this, saveFile = { _, _ -> })
        val jumps = listOf(FrameJump(7, 0.2), FrameJump(3, 0.1))
        val scene = ImageComposeScene(300, 200, Density(1f)) { KeylapseTheme { StillJumping(jumps) { app.chooseFrame(it) } } }
        try {
            app.open(root.resolve("p"), project)
            scene.render().close()
            // The first button is the worst frame; the second sits below it.
            fun click(at: Offset) {
                scene.sendPointerEvent(PointerEventType.Press, at)
                scene.sendPointerEvent(PointerEventType.Release, at)
                scene.render().close()
            }
            click(Offset(15f, 12f))
            assertEquals(7, app.currentFrame.value)
            assertEquals(setOf(7), app.selection.value.frames)
            click(Offset(15f, 42f))
            assertEquals(3, app.currentFrame.value)
        } finally {
            scene.close()
            app.close()
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun smoothingSwitchesBetweenAutoAndAFixedWindowAndSurvivesReopening() = runBlocking {
        val root = Files.createTempDirectory("panel")
        val source = Files.createDirectory(root.resolve("photos"))
        val frames = (1..3).map { FrameRecord(Files.createFile(source.resolve("f$it")).fileName.toString(), 0, 0) }
        val analysis = DeflickerAnalysis(mapOf(1 to 0.0), Smoothing.Fixed(9), null, DeflickerState.CONVERGED)
        val saved = Project(source.toString(), frames, EngineRef("fake", "1.0"),
            engines = mapOf("fake" to EngineRecord(analysis = analysis)))
        val app = AppState(this, saveFile = { _, _ -> })
        val scene = ImageComposeScene(240, 600, Density(1f)) { KeylapseTheme { DeflickerPanel(app) {} } }
        try {
            // A new project starts on Auto.
            app.open(root.resolve("new"), saved.withAnalysis(null))
            assertEquals(Smoothing.Auto, app.deflicker.controls.value.options.smoothing)
            scene.render().close()
            app.deflicker.window(21)
            assertEquals(Smoothing.Fixed(21), app.deflicker.controls.value.options.smoothing)
            scene.render().close()
            app.deflicker.auto()
            assertEquals(Smoothing.Auto, app.deflicker.controls.value.options.smoothing)
            // Reopened, a project keeps the window of its saved result; an Auto result reopens as Auto.
            val reopened = ProjectFile.decode(ProjectFile.encode(saved))
            app.open(root.resolve("old"), reopened)
            assertEquals(Smoothing.Fixed(9), app.deflicker.controls.value.options.smoothing)
            scene.render().close()
            val auto = ProjectFile.decode(ProjectFile.encode(saved.withAnalysis(analysis.copy(smoothing = Smoothing.Auto))))
            app.open(root.resolve("auto"), auto)
            assertEquals(Smoothing.Auto, app.deflicker.controls.value.options.smoothing)
        } finally {
            scene.close()
            app.close()
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun fakeRunAndClearAreAtomicAndEditsInvalidateResults() = runBlocking {
        val root = Files.createTempDirectory("panel")
        val source = Files.createDirectory(root.resolve("photos"))
        val engine = FakeEngine(root.resolve("engine"))
        val cache = PreviewCache(root.resolve("cache"), 10_000_000)
        val frames = (1..6).map { FrameRecord(Files.createFile(source.resolve("f$it")).fileName.toString(), 0, 0) }
        val key = ControlKey("exposure", InterpolationKind.LINEAR, SettingValue.Numeric(0.0))
        val keys = KeyframeLayer(listOf(Keyframes(key, frames.indices.map {
            Keyframe(it + 1, SettingValue.Numeric(if (it % 2 == 0) .2 else -.2))
        })))
        val original = Project(source.toString(), frames, EngineRef("fake", "1.0"), engines = mapOf("fake" to io.github.brianm998.keylapse.project.EngineRecord(keyframes = keys)))
        val app = AppState(this, saveFile = { _, _ -> })
        app.open(root.resolve("project"), original)
        val controller = app.deflicker
        fun <T : Any> need(value: T?, what: String): T = assertNotNull(value, "$what; controls=${controller.controls.value}")
        val scene = ImageComposeScene(240, 600, Density(1f)) { KeylapseTheme { DeflickerPanel(app) {} } }
        try {
            controller.area(RelativeArea(.25, .25, .75, .75))
            engine.inject(2, FakeEngine.Fault.STALL)
            val stalled = need(controller.start { engine to cache }, "first start")
            withTimeout(10000) { while (engine.attemptsFor(2) == 0) delay(5) }
            scene.render().close()
            controller.cancel()
            stalled.join()
            assertFalse(need(app.history.value, "history").canUndo)
            engine.inject(2, FakeEngine.Fault.FAIL_ALWAYS)
            need(controller.start { engine to cache }, "second start").join()
            val done = need(app.sequence.value, "sequence").project
            val analysis = assertNotNull(done.analysis, controller.controls.value.message)
            assertEquals(setOf(2), analysis.skipped)
            assertEquals(5, analysis.before.size)
            assertEquals(5, analysis.after.size)
            assertTrue(analysis.passes > 0)
            assertSame(keys, done.keyframes)
            assertEquals(analysis, ProjectFile.decode(ProjectFile.encode(done)).analysis)
            assertEquals(1, need(app.history.value, "history").position)
            scene.render().close()
            val attempts = frames.indices.map { engine.attemptsFor(it + 1) }
            controller.window(3)
            scene.render().close()
            assertEquals(attempts, frames.indices.map { engine.attemptsFor(it + 1) })
            app.execute(EditCommand.ClearDeflicker)
            assertNull(need(app.sequence.value, "sequence").project.analysis)
            assertTrue(need(app.sequence.value, "sequence").project.deflicker.offsets.isEmpty())
            assertSame(keys, need(app.sequence.value, "sequence").project.keyframes)
            app.undo()
            assertSame(done, need(app.sequence.value, "sequence").project)
            app.undo()
            assertSame(original, need(app.sequence.value, "sequence").project)
            app.redo()
            app.execute(EditCommand.ChangeKeyframe("exposure", 1, SettingValue.Numeric(.4)))
            assertEquals(DeflickerState.STALE, need(need(app.sequence.value, "sequence").project.analysis, "analysis after edit").state)
            scene.render().close()
            controller.area(null)
            assertNull(controller.controls.value.options.reference)
        } finally {
            scene.close()
            app.close()
            root.toFile().deleteRecursively()
        }
    }

    /** A project of six frames, frames 1 and 2 not yet reviewed, and an engine that waits at frame 2 until [gate] opens (it delegates to the fake for every other member). */
    private class Gated(val root: java.nio.file.Path, val scope: CoroutineScope) {
        val gate = CompletableDeferred<Unit>()
        val reached = CompletableDeferred<Unit>()
        private val fake = FakeEngine(root.resolve("engine"))
        val engine = object : io.github.brianm998.keylapse.engine.RawEngine by fake {
            override val previewRevision get() = fake.previewRevision
            override suspend fun renderPreviews(jobs: List<io.github.brianm998.keylapse.engine.FrameJob>, longEdge: Int) =
                if (jobs.none { it.index == 2 }) fake.renderPreviews(jobs, longEdge)
                else { reached.complete(Unit); gate.await(); fake.renderPreviews(jobs, longEdge) }
        }
        val cache = PreviewCache(root.resolve("cache"), 10_000_000)
        val key = ControlKey("exposure", InterpolationKind.LINEAR, SettingValue.Numeric(0.0))
        val original: Project
        val app: AppState

        init {
            val source = Files.createDirectory(root.resolve("photos"))
            val frames = (1..6).map { FrameRecord(Files.createFile(source.resolve("f$it")).fileName.toString(), 0, 0) }
            val keys = KeyframeLayer(listOf(Keyframes(key, frames.indices.map {
                Keyframe(it + 1, SettingValue.Numeric(if (it % 2 == 0) .2 else -.2))
            })))
            original = Project(source.toString(), frames, EngineRef("fake", "1.0"),
                engines = mapOf("fake" to EngineRecord(keyframes = keys, unreviewed = setOf(1, 2))))
            app = AppState(scope, saveFile = { _, _ -> })
            app.open(root.resolve("project"), original)
        }
    }

    @Test
    fun editsThatDoNotMatterDoNotStopARunAndAreKeptWithItsResult() = runBlocking {
        val root = Files.createTempDirectory("panel")
        val t = Gated(root, this)
        try {
            val running = t.app.deflicker.start { t.engine to t.cache }!!
            withTimeout(10000) { t.reached.await() }
            assertTrue(t.app.markReviewed(setOf(1)))
            assertTrue(t.app.setExportPhotoFormat("TIFF8"))
            delay(200)
            assertTrue(running.isActive)
            assertNull(t.app.deflicker.controls.value.message)
            t.gate.complete(Unit)
            withTimeout(10000) { running.join() }
            val done = t.app.sequence.value!!.project
            assertNotNull(done.analysis, t.app.deflicker.controls.value.message)
            assertEquals(setOf(2), done.unreviewed)
            assertEquals("TIFF8", done.exportPhotoFormat)
            assertSame(t.original.keyframes, done.keyframes)
            assertEquals(1, t.app.history.value!!.position)
        } finally {
            t.app.close()
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun aKeyframeEditUndoOrEngineSwitchStopsTheRunBeforeTheStageEndsAndAppliesNothing() = runBlocking {
        val root = Files.createTempDirectory("panel")
        val t = Gated(root, this)
        try {
            suspend fun stopped(change: () -> Unit) {
                val running = t.app.deflicker.start { t.engine to t.cache }!!
                withTimeout(10000) { t.reached.await() }
                change()
                // The gate stays shut: the run ends because it was stopped, not because the stage finished.
                withTimeout(10000) { running.join() }
                assertFalse(t.gate.isCompleted)
                assertEquals(STOPPED_BY_EDIT, t.app.deflicker.controls.value.message)
                assertNull(t.app.sequence.value!!.project.analysis)
                assertTrue(t.app.sequence.value!!.project.deflicker.offsets.isEmpty())
            }
            stopped { t.app.execute(EditCommand.ChangeKeyframe("exposure", 1, SettingValue.Numeric(.4))) }
            assertEquals(1, t.app.history.value!!.position)
            stopped { t.app.undo() }
            assertEquals(0, t.app.history.value!!.position)
            stopped { t.app.execute(EditCommand.ChangeBaseValue(ControlKey("temperature", InterpolationKind.MIRED, SettingValue.Numeric(5500.0)), SettingValue.Numeric(5000.0))) }
            t.app.deflicker.start { t.engine to t.cache }!!.also {
                withTimeout(10000) { t.reached.await() }
                t.app.closeSequence()
                withTimeout(10000) { it.join() }
            }
            assertNull(t.app.sequence.value)
        } finally {
            t.app.close()
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun updateAndPreviewRunsTheStaleDeflickerAsOneUndoStepThenWaitsForTheNewPictures() = runBlocking {
        val root = Files.createTempDirectory("panel")
        val t = Gated(root, this)
        t.gate.complete(Unit)
        val scene = ImageComposeScene(240, 600, Density(1f)) { KeylapseTheme { DeflickerPanel(t.app) {} } }
        try {
            withTimeout(20000) { t.app.deflicker.start { t.engine to t.cache }!!.join() }
            t.app.execute(EditCommand.ChangeKeyframe("exposure", 1, SettingValue.Numeric(.4)))
            val stale = t.app.sequence.value!!.project
            assertEquals(DeflickerState.STALE, stale.analysis!!.state)
            scene.render().close()
            val position = t.app.history.value!!.position
            t.app.sequencePreview.updateAndPreview { t.engine to t.cache }
            withTimeout(20000) { while (t.app.sequencePreview.state.value !is SequencePreviewState.Waiting) delay(5) }
            val done = t.app.sequence.value!!.project
            assertNotEquals(DeflickerState.STALE, done.analysis!!.state)
            assertSame(stale.keyframes, done.keyframes)
            assertEquals(position + 1, t.app.history.value!!.position)
            assertNull(deflickerNotice(done))
            t.app.sequencePreview.observe(PreviewReadiness(done, 6, 0, emptyList()))
            assertEquals(SequencePreviewState.Playing(emptyList()), t.app.sequencePreview.state.value)
            scene.render().close()
        } finally {
            scene.close()
            t.app.close()
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun aRunStoppedByAnEditEndsIdleWithTheMessageAndNothingPlays() = runBlocking {
        val root = Files.createTempDirectory("panel")
        val t = Gated(root, this)
        try {
            t.app.sequencePreview.updateAndPreview { t.engine to t.cache }
            withTimeout(10000) { t.reached.await() }
            t.app.execute(EditCommand.ChangeKeyframe("exposure", 1, SettingValue.Numeric(.4)))
            withTimeout(10000) { while (t.app.sequencePreview.state.value is SequencePreviewState.UpdatingDeflicker) delay(5) }
            assertEquals(SequencePreviewState.Idle(STOPPED_BY_EDIT), t.app.sequencePreview.state.value)
            t.gate.complete(Unit)
            t.app.sequencePreview.observe(PreviewReadiness(t.app.sequence.value!!.project, 6, 0, emptyList()))
            assertIs<SequencePreviewState.Idle>(t.app.sequencePreview.state.value)
        } finally {
            t.app.close()
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun statusLineShowsStageFramesAndTimeLeftOnlyWhenKnown() {
        val pass = DeflickerProgress(2, 0.1, DeflickerStage.PASS, 240, 832, 240)
        assertEquals("Pass 2 of at most 5 · 240 of 832 · about 4 min 0 s left in this pass", deflickerStatusLine(pass))
        assertEquals("Pass 2 of at most 5 · 240 of 832", deflickerStatusLine(pass.copy(secondsLeft = null)))
        assertEquals("Measuring before correction · 0 of 832", deflickerStatusLine(DeflickerProgress(0, null, DeflickerStage.MEASURE, 0, 832)))
        assertEquals("Testing the photos’ response · 12 of 832", deflickerStatusLine(DeflickerProgress(0, null, DeflickerStage.RESPONSE, 12, 832)))
        assertEquals("Measuring before correction…", deflickerStatusLine(DeflickerProgress()))
        assertNull(stageSecondsLeft(12, 832, 2_000_000_000L))
        assertNull(stageSecondsLeft(6, 832, 60_000_000_000L))
        assertNull(stageSecondsLeft(832, 832, 60_000_000_000L))
        assertEquals(10L, stageSecondsLeft(24, 72, 5_000_000_000L))
    }

    @Test
    fun theStatusLineAndBarAreDrawnOffscreenWhileRunning() = runBlocking {
        val root = Files.createTempDirectory("panel")
        val t = Gated(root, this)
        val scene = ImageComposeScene(240, 600, Density(1f)) { KeylapseTheme { DeflickerPanel(t.app) {} } }
        try {
            val running = t.app.deflicker.start { t.engine to t.cache }!!
            withTimeout(10000) { t.reached.await() }
            withTimeout(10000) { while (t.app.deflicker.controls.value.progress?.total != 6) delay(5) }
            scene.render().close()
            assertEquals(DeflickerStage.MEASURE, t.app.deflicker.controls.value.progress!!.stage)
            running.cancel()
            running.join()
        } finally {
            scene.close()
            t.app.close()
            root.toFile().deleteRecursively()
        }
    }
}
