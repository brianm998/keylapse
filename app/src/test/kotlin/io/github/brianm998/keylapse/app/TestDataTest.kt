package io.github.brianm998.keylapse.app

import io.github.brianm998.keylapse.app.state.EditCommand
import io.github.brianm998.keylapse.app.state.ExportController
import io.github.brianm998.keylapse.app.state.ExportRun
import io.github.brianm998.keylapse.app.state.TestDataController
import io.github.brianm998.keylapse.app.state.TestDataMenu
import io.github.brianm998.keylapse.core.ControlKey
import io.github.brianm998.keylapse.core.Curve
import io.github.brianm998.keylapse.core.InterpolationKind
import io.github.brianm998.keylapse.core.Keyframe
import io.github.brianm998.keylapse.core.KeyframeLayer
import io.github.brianm998.keylapse.core.Keyframes
import io.github.brianm998.keylapse.core.SettingValue
import io.github.brianm998.keylapse.core.SettingsLayers
import io.github.brianm998.keylapse.core.resolveAll
import io.github.brianm998.keylapse.engine.FakeEngine
import io.github.brianm998.keylapse.project.EngineRef
import io.github.brianm998.keylapse.project.Project
import io.github.brianm998.keylapse.project.ProjectFile
import io.github.brianm998.keylapse.project.RenderEntry
import io.github.brianm998.keylapse.project.RenderFingerprint
import io.github.brianm998.keylapse.project.RenderRecordStore
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TestDataTest {
    private val rigs = ArrayList<TestRig>()

    @AfterTest fun clean() = rigs.forEach { it.close() }

    private val exposure = ControlKey("exposure", InterpolationKind.LINEAR, SettingValue.Numeric(0.0))

    private suspend fun opened(frames: Int = 30, keyframes: Boolean = true): TestRig {
        val r = TestRig().apply { photos(*(1..frames).map { "%02d.ARW".format(it) }.toTypedArray()) }.also { rigs += it }
        r.session.importFolder(r.source).join()
        if (keyframes) {
            r.app.execute(EditCommand.AddKeyframe(exposure, 5, SettingValue.Numeric(1.0)))
            r.app.execute(EditCommand.AddKeyframe(exposure, 20, SettingValue.Numeric(-1.0)))
        }
        return r
    }

    private fun project(r: TestRig): Project = r.app.sequence.value!!.project

    private fun record(r: TestRig, complete: Boolean = true, first: Int = 1, last: Int = 30, project: Project = project(r)) {
        val id = project.engine.id
        RenderRecordStore(r.session.renderRecordFile(project))
            .record(RenderEntry(id, RenderFingerprint.of(project, id), first, last, project.frames.size, complete))
    }

    private fun controller(r: TestRig, debug: Boolean = true) = TestDataController(r.session) { debug }

    private fun disabled(c: TestDataController) = assertIs<TestDataMenu.Disabled>(c.menu()).reason

    @Test fun theItemIsAbsentWithoutDebugBehaviours() = runBlocking {
        val r = opened()
        record(r)
        assertEquals(TestDataMenu.Hidden, controller(r, debug = false).menu())
    }

    @Test fun noSequenceNoRenderAndFailedOrIncompleteRendersDisableIt() = runBlocking {
        val none = TestRig().also { rigs += it }
        assertTrue(disabled(controller(none)).contains("Open a sequence"))
        assertNull(controller(none).prepare())

        val r = opened()
        val c = controller(r)
        assertTrue(disabled(c).contains("not been rendered"))
        record(r, complete = false)
        assertTrue(disabled(c).contains("did not make every frame"))
        assertNull(c.prepare())
        record(r)
        assertEquals(TestDataMenu.Ready, c.menu())
    }

    @Test fun aPartialRangeDisablesItAndSaysWhy() = runBlocking {
        val r = opened()
        record(r, first = 3, last = 30)
        assertTrue(disabled(controller(r)).contains("only frames 3 to 30 of 30"))
        record(r, first = 1, last = 12)
        assertTrue(disabled(controller(r)).contains("only frames 1 to 12 of 30"))
    }

    @Test fun changingTheSettingsOrTheFramesAfterwardsDisablesIt() = runBlocking {
        val r = opened()
        record(r)
        val c = controller(r)
        assertEquals(TestDataMenu.Ready, c.menu())
        r.app.execute(EditCommand.AddKeyframe(exposure, 10, SettingValue.Numeric(0.5)))
        assertTrue(disabled(c).contains("changed since"))
        r.app.undo()
        assertEquals(TestDataMenu.Ready, c.menu(), "back to what was rendered")
        val p = project(r)
        r.app.open(r.app.sequence.value!!.file, p.copy(frames = p.frames.dropLast(1)))
        assertTrue(disabled(c).isNotEmpty())
    }

    @Test fun anotherEngineChosenDisablesItUntilThatEngineHasRendered() = runBlocking {
        val r = opened()
        record(r)
        val p = project(r)
        val other = p.copy(
            engine = EngineRef("other", "2"),
            engines = p.engines + ("other" to p.recordOf(p.engine.id).copy(version = "2")),
        )
        r.app.open(r.app.sequence.value!!.file, other)
        val c = controller(r)
        assertTrue(disabled(c).contains("other"))
        record(r, project = other)
        assertEquals(TestDataMenu.Ready, c.menu())
        // Both engines have keyframes; only the one that rendered is marked, and the other changes when the project does.
        val data = assertNotNull(c.prepare())
        assertEquals(listOf("other", p.engine.id).sorted(), data.engines.map { it.engineId })
        assertEquals(mapOf("other" to true, p.engine.id to false), data.engines.associate { it.engineId to it.rendered })
    }

    @Test fun aGoodRenderSurvivesARestart() = runBlocking {
        val r = opened(10)
        java.nio.file.Files.createDirectories(r.root.resolve("out"))
        val export = ExportController(r.scope, r.session, kotlinx.coroutines.Dispatchers.IO, home = r.root.resolve("home"))
        export.open()
        export.update { it.copy(folder = r.root.resolve("out").toString(), fileName = "clip.mov") }
        export.start()!!.join()
        assertIs<ExportRun.Finished>(export.run.value)
        assertEquals(TestDataMenu.Ready, controller(r).menu())

        // Restart: the project is saved and loaded again, and a new controller reads the record from disk.
        val file = r.app.sequence.value!!.file
        val loaded = ProjectFile.decode(ProjectFile.encode(project(r)))
        r.app.open(file, loaded)
        assertEquals(TestDataMenu.Ready, controller(r).menu())
    }

    @Test fun aLaterIncompleteExportReplacesAnEarlierGoodRecord() = runBlocking {
        val r = TestRig(onEngine = { it.inject(7, FakeEngine.Fault.FAIL_ALWAYS) }).apply { photos(*(1..10).map { "%02d.ARW".format(it) }.toTypedArray()) }.also { rigs += it }
        r.session.importFolder(r.source).join()
        r.app.execute(EditCommand.AddKeyframe(exposure, 2, SettingValue.Numeric(1.0)))
        record(r, last = 10)
        assertEquals(TestDataMenu.Ready, controller(r).menu())
        Files.createDirectories(r.root.resolve("out"))
        val export = ExportController(r.scope, r.session, kotlinx.coroutines.Dispatchers.IO, home = r.root.resolve("home"))
        export.open()
        export.update { it.copy(folder = r.root.resolve("out").toString(), fileName = "clip.mov") }
        export.start()!!.join()
        assertIs<ExportRun.Incomplete>(export.run.value)
        assertTrue(disabled(controller(r)).contains("did not make every frame"))
    }

    @Test fun endKeyframesAreAddedToTheCopyOnlyAndChangeNoResolvedFrame() = runBlocking {
        val r = opened(30, keyframes = false)
        r.app.execute(EditCommand.AddKeyframe(exposure, 12, SettingValue.Numeric(1.0)))
        record(r)
        val before = project(r)
        val undoDepth = r.app.history.value!!.entries.size
        val data = assertNotNull(controller(r).prepare())
        val track = data.engines.single().keyframes.byControl.getValue("exposure")
        assertEquals(listOf(1, 12, 30), track.frames.map { it.frame })
        // The value in effect at both ends is the only keyframe's value.
        assertEquals(SettingValue.Numeric(1.0), track.frames.first().value)
        assertEquals(SettingValue.Numeric(1.0), track.frames.last().value)
        for (curve in Curve.entries) {
            val a = resolveAll(SettingsLayers(keyframes = before.keyframes), 30, listOf(exposure), curve = curve)
            val b = resolveAll(SettingsLayers(keyframes = data.engines.single().keyframes), 30, listOf(exposure), curve = curve)
            assertEquals(a, b, "curve $curve")
        }
        assertEquals(before, project(r), "the project is not changed")
        assertEquals(undoDepth, r.app.history.value!!.entries.size, "the undo history is not changed")
        assertTrue(data.openEnds.isEmpty())
    }

    @Test fun twoKeyframesWithDifferentValuesGetNoEndKeyframesBecauseTheCubicWouldMove() = runBlocking {
        val r = opened(30)
        record(r)
        val data = assertNotNull(controller(r).prepare())
        assertEquals(listOf(5, 20), data.engines.single().keyframes.byControl.getValue("exposure").frames.map { it.frame })
        assertEquals(listOf("${project(r).engine.id}/exposure"), data.openEnds)
    }

    @Test fun anEndKeyframeThatWouldBendTheCurveIsLeftOutAndNamed() {
        val control = ControlKey("exposure", InterpolationKind.LINEAR, SettingValue.Numeric(0.0))
        val points = listOf(5 to 0.0, 10 to 2.0, 15 to 1.0, 25 to 3.0).map { Keyframe(it.first, SettingValue.Numeric(it.second)) }
        val layer = KeyframeLayer(listOf(Keyframes(control, points)))
        val (out, skipped) = TestDataController.withEnds(layer, 30)
        // Adding a point with the value in effect gives the first segment a zero slope, which moves the cubic.
        for (curve in Curve.entries) {
            assertEquals(
                resolveAll(SettingsLayers(keyframes = layer), 30, listOf(control), curve = curve),
                resolveAll(SettingsLayers(keyframes = out), 30, listOf(control), curve = curve),
            )
        }
        assertEquals(listOf("exposure"), skipped)
        assertTrue(out.byControl.getValue("exposure").frames.size >= points.size)
    }
}
