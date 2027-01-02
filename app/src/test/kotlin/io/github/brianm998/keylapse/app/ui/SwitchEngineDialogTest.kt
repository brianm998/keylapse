package io.github.brianm998.keylapse.app.ui

import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.unit.Density
import io.github.brianm998.keylapse.app.TestRig
import io.github.brianm998.keylapse.app.state.EditCommand
import io.github.brianm998.keylapse.app.state.PendingSwitch
import io.github.brianm998.keylapse.app.state.SwitchOutcome
import io.github.brianm998.keylapse.app.state.keyframeFrames
import io.github.brianm998.keylapse.app.theme.KeylapseTheme
import io.github.brianm998.keylapse.app.ui.engine.CANCEL
import io.github.brianm998.keylapse.app.ui.engine.RECREATE
import io.github.brianm998.keylapse.app.ui.engine.SwitchEngineDialog
import io.github.brianm998.keylapse.app.ui.engine.switchEngineExplanation
import io.github.brianm998.keylapse.app.ui.engine.switchEngineTitle
import io.github.brianm998.keylapse.core.ControlKey
import io.github.brianm998.keylapse.core.InterpolationKind
import io.github.brianm998.keylapse.core.SettingValue
import io.github.brianm998.keylapse.engine.HostSystem
import io.github.brianm998.keylapse.project.EngineRef
import io.github.brianm998.keylapse.verify.EngineFacts
import io.github.brianm998.keylapse.verify.EngineKind
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalComposeUiApi::class)
class SwitchEngineDialogTest {
    private val rigs = ArrayList<TestRig>()

    @AfterTest fun clean() = rigs.forEach { it.close() }

    private val both = EngineFacts(HostSystem.MACOS, rawTherapeeInstalled = true, dngConverterInstalled = true, photoshopInstalled = false, photoshopWorking = false)
    private val exposure = ControlKey("exposure", InterpolationKind.LINEAR, SettingValue.Numeric(0.0))

    private fun pending(frames: Int) = PendingSwitch(EngineKind.ADOBE, "Adobe", frames, EngineRef("rawtherapee", "1.0"))

    /** Draws the dialog offscreen and clicks [button] by its position. */
    private fun clickOffscreen(frames: Int, button: String?): Pair<List<String>, List<String>> {
        val placed = LinkedHashMap<String, Rect>()
        val seen = ArrayList<String>()
        val scene = ImageComposeScene(900, 600, Density(1f)) {
            KeylapseTheme { SwitchEngineDialog(pending(frames), { seen += RECREATE }, { seen += CANCEL }) { text, r -> placed[text] = r } }
        }
        try {
            scene.render().close()
            if (button != null) {
                val at = placed.getValue(button).center
                scene.sendPointerEvent(PointerEventType.Press, at)
                scene.render().close()
                scene.sendPointerEvent(PointerEventType.Release, at)
                scene.render().close()
            }
            return placed.keys.toList() to seen
        } finally {
            scene.close()
        }
    }

    @Test fun theDialogSaysHowManyKeyframesAndWhichEngine() {
        assertEquals("Re-create 12 keyframes for Adobe?", switchEngineTitle(pending(12)))
        assertEquals("Re-create 1 keyframe for Adobe?", switchEngineTitle(pending(1)))
        val plural = switchEngineExplanation(pending(12))
        val singular = switchEngineExplanation(pending(1))
        for (text in listOf(plural, singular)) {
            assertTrue("temperature and tint converted to look similar" in text, text)
            assertTrue("starting point" in text, text)
            assertTrue("go through the keyframes again and adjust them" in text, text)
        }
        assertTrue("on the same frames" in plural, plural)
        assertTrue("on the same frame," in singular, singular)
    }

    @Test fun bothButtonsAreDrawnAndAnswerClicks() {
        assertEquals(listOf("Re-create", "Cancel"), clickOffscreen(3, null).first)
        assertEquals(listOf("Re-create"), clickOffscreen(3, "Re-create").second)
        assertEquals(listOf("Cancel"), clickOffscreen(1, "Cancel").second)
    }

    private fun rig(): TestRig = TestRig(facts = both).also { rigs += it; it.photos("a.ARW", "b.ARW", "c.ARW") }

    private suspend fun TestRig.open() {
        session.importFolder(source).join()
    }

    private fun TestRig.id() = app.sequence.value!!.project.engine.id

    @Test fun withoutKeyframesTheSwitchIsAtOnceAndMakesNoKeyframes() = runBlocking {
        val r = rig()
        r.open()
        assertEquals(SwitchOutcome.Switched, r.engines.choose(EngineKind.ADOBE))
        assertNull(r.engines.pending.value)
        assertEquals("adobe", r.id())
        assertEquals(emptyList(), keyframeFrames(r.app.sequence.value!!.project.keyframes))
        assertEquals(emptyList(), r.app.sequence.value!!.project.setUpEngines.map { it.id })
        assertEquals(listOf("Open"), r.app.history.value!!.labels)
    }

    @Test fun theFirstSwitchAsksAndChangesNothingUntilAnswered() = runBlocking {
        val r = rig()
        r.open()
        r.app.execute(EditCommand.AddKeyframe(exposure, 2, SettingValue.Numeric(1.0)))
        val before = r.app.sequence.value!!.project
        val outcome = assertIs<SwitchOutcome.Asked>(r.engines.choose(EngineKind.ADOBE))
        assertEquals(1, outcome.pending.keyframeFrames)
        assertEquals("Re-create 1 keyframe for Adobe?", switchEngineTitle(outcome.pending))
        assertEquals(outcome.pending, r.engines.pending.value)
        assertTrue(r.app.sequence.value!!.project === before)
        assertEquals("rawtherapee", r.engines.status.value.installed?.id)
    }

    @Test fun cancelKeepsTheActiveEngine() = runBlocking {
        val r = rig()
        r.open()
        r.app.execute(EditCommand.AddKeyframe(exposure, 2, SettingValue.Numeric(1.0)))
        val before = r.app.sequence.value!!.project
        r.engines.choose(EngineKind.ADOBE)
        r.engines.cancelSwitch()
        assertNull(r.engines.pending.value)
        assertTrue(r.app.sequence.value!!.project === before)
        assertEquals(2, r.app.history.value!!.labels.size)
    }

    @Test fun recreateThenSwitchingBackAndForthNeedsNoDialog() = runBlocking {
        val r = rig()
        r.open()
        r.app.execute(EditCommand.AddKeyframe(exposure, 2, SettingValue.Numeric(1.0)))
        r.engines.choose(EngineKind.ADOBE)
        assertEquals(SwitchOutcome.Switched, r.engines.confirmSwitch())
        assertEquals("adobe", r.id())
        val project = r.app.sequence.value!!.project
        assertEquals(listOf(2), keyframeFrames(project.keyframes))
        assertEquals(listOf(2), keyframeFrames(project.recordOf("rawtherapee").keyframes))
        val steps = r.app.history.value!!.labels.size
        assertEquals(SwitchOutcome.Switched, r.engines.choose(EngineKind.RAWTHERAPEE))
        assertNull(r.engines.pending.value)
        assertEquals("rawtherapee", r.id())
        assertEquals(SwitchOutcome.Switched, r.engines.choose(EngineKind.ADOBE))
        assertEquals("adobe", r.id())
        assertEquals(steps, r.app.history.value!!.labels.size)
    }

    @Test fun anEngineThatIsNotInstalledRefusesTheSwitchAndChangesNothing() = runBlocking {
        val r = rig()
        r.open()
        r.app.execute(EditCommand.AddKeyframe(exposure, 2, SettingValue.Numeric(1.0)))
        r.facts = EngineFacts(HostSystem.MACOS, rawTherapeeInstalled = true, dngConverterInstalled = false, photoshopInstalled = false, photoshopWorking = false)
        val before = r.app.sequence.value!!.project
        val history = r.app.history.value
        val refused = assertIs<SwitchOutcome.Refused>(r.engines.choose(EngineKind.ADOBE))
        assertTrue(refused.reason.isNotBlank())
        assertNull(r.engines.pending.value)
        assertTrue(r.app.sequence.value!!.project === before)
        assertTrue(r.app.history.value === history)
        assertEquals(refused.reason, r.engines.status.value.switchProblem)
        // Stops working between asking and answering: refused too.
        r.facts = both
        assertIs<SwitchOutcome.Asked>(r.engines.choose(EngineKind.ADOBE))
        assertNull(r.engines.status.value.switchProblem)
        r.facts = EngineFacts(HostSystem.MACOS, rawTherapeeInstalled = true, dngConverterInstalled = false, photoshopInstalled = false, photoshopWorking = false)
        assertIs<SwitchOutcome.Refused>(r.engines.confirmSwitch())
        assertTrue(r.app.sequence.value!!.project === before)
        assertNotNull(r.engines.status.value.switchProblem)
        assertFalse(r.app.history.value!!.labels.any { it.startsWith("Re-create") })
    }

    private fun TestRig.withScales() {
        // The fake engine's tint runs around 0, like Adobe's.
        scaleFor = { io.github.brianm998.keylapse.engine.adobe.AdobeWhiteBalance() }
    }

    @Test fun theCameraColourLookupRunsAndTheSwitchStillWorks() = runBlocking {
        val r = rig()
        var asked = 0
        r.withScales()
        r.cameraColour = { asked++; null }
        r.open()
        r.app.execute(EditCommand.AddKeyframe(exposure, 2, SettingValue.Numeric(1.0)))
        r.engines.choose(EngineKind.ADOBE)
        assertEquals(SwitchOutcome.Switched, r.engines.confirmSwitch())
        assertEquals(1, asked)
        assertEquals("adobe", r.id())
    }

    @Test fun aFailedCameraColourLookupNeverBlocksTheSwitch() = runBlocking {
        val r = rig()
        r.withScales()
        r.cameraColour = { throw java.io.IOException("boom") }
        r.open()
        r.app.execute(EditCommand.AddKeyframe(exposure, 2, SettingValue.Numeric(1.0)))
        r.engines.choose(EngineKind.ADOBE)
        assertEquals(SwitchOutcome.Switched, r.engines.confirmSwitch())
        assertEquals("adobe", r.id())
    }

    @Test fun aProjectThatChangesDuringTheLookupIsNotEdited() = runBlocking {
        val r = rig()
        r.withScales()
        r.open()
        r.app.execute(EditCommand.AddKeyframe(exposure, 2, SettingValue.Numeric(1.0)))
        r.engines.choose(EngineKind.ADOBE)
        var other = false
        r.cameraColour = {
            // Something else re-creates for Adobe while the camera is being read.
            other = r.app.execute(EditCommand.RecreateKeyframes(EngineRef("adobe", "1.0"), emptyList(), emptyList())) is io.github.brianm998.keylapse.app.state.EditResult.Applied
            null
        }
        val labels = r.app.history.value!!.labels.size
        assertEquals(SwitchOutcome.Unchanged, r.engines.confirmSwitch())
        assertTrue(other)
        // Only the other edit is in the history: the stale Re-create was not run.
        assertEquals(labels + 1, r.app.history.value!!.labels.size)
    }
}
