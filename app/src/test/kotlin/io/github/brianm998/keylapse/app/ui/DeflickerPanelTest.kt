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
import io.github.brianm998.keylapse.core.*
import io.github.brianm998.keylapse.core.deflicker.*
import io.github.brianm998.keylapse.engine.FakeEngine
import io.github.brianm998.keylapse.project.*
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
}
