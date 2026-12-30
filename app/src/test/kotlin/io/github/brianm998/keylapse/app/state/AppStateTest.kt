package io.github.brianm998.keylapse.app.state

import io.github.brianm998.keylapse.core.ControlKey
import io.github.brianm998.keylapse.core.DeflickerLayer
import io.github.brianm998.keylapse.core.InterpolationKind
import io.github.brianm998.keylapse.core.SettingValue
import io.github.brianm998.keylapse.core.SettingsLayers
import io.github.brianm998.keylapse.core.resolveAll
import io.github.brianm998.keylapse.core.valueAt
import io.github.brianm998.keylapse.project.EngineRef
import io.github.brianm998.keylapse.project.FrameRecord
import io.github.brianm998.keylapse.project.Project
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

private class TestClock(var millis: Long = 0) : Clock() {
    override fun getZone() = ZoneOffset.UTC
    override fun withZone(zone: java.time.ZoneId?) = this
    override fun instant(): Instant = Instant.ofEpochMilli(millis)
}

private val exposure = ControlKey("exposure", InterpolationKind.LINEAR, SettingValue.Numeric(0.0))
private val file = Path.of("project.keylapse")

private fun num(v: Double) = SettingValue.Numeric(v)

private fun newProject(): Project = Project(
    sourceFolder = "src",
    frames = (1..100).map { FrameRecord("f$it.raw", 1, 1) },
    engine = EngineRef("rt", "5.9"),

).withDeflicker(DeflickerLayer(mapOf(3 to 0.25)), null)

@OptIn(ExperimentalCoroutinesApi::class)
class AppStateTest {
    @Test
    fun rangeRetainsAnchorAndTogglePreservesOtherFrames() = runTest {
        val app = Rig(this).state
        app.chooseFrame(8)
        app.selectFrame(13, extend = true, toggle = false)
        assertEquals((8..13).toSet(), app.selection.value.frames)
        app.selectFrame(6, extend = true, toggle = false)
        app.selectFrame(7, extend = false, toggle = true)
        app.selectFrame(99, extend = false, toggle = true)
        assertEquals(setOf(6, 8, 99), app.selection.value.frames)
        assertEquals(99, app.currentFrame.value)
        app.selectFrame(110, extend = true, toggle = true)
        assertEquals(setOf(6, 8, 99, 100), app.selection.value.frames)
    }

    private class Rig(val scope: TestScope) {
        val clock = TestClock()
        val saves = mutableListOf<Project>()
        var failSave = false
        val state: AppState = AppState(
            scope = scope,
            clock = clock,
            mergeWindowMillis = 1_000,
            autosaveDelayMillis = 500,
            ioContext = EmptyCoroutineContext,
            saveFile = { _, p ->
                if (failSave) throw java.io.IOException("disk full")
                saves += p
            },
        ).also { it.open(file, newProject()) }

        val project: Project get() = state.sequence.value!!.project
        fun keyframeFrames(): List<Int>? = project.keyframes.byControl["exposure"]?.frames?.map { it.frame }
    }

    @Test
    fun `keyframe jumps visit every keyframe frame once and stop at the ends`() = runTest {
        val r = Rig(this)
        val other = ControlKey("tint", InterpolationKind.LINEAR, SettingValue.Numeric(0.0))
        r.state.execute(EditCommand.AddKeyframe(exposure, 10, num(1.0)))
        r.state.execute(EditCommand.AddKeyframe(other, 10, num(1.0)))
        r.state.execute(EditCommand.AddKeyframe(other, 5, num(1.0)))
        r.state.execute(EditCommand.AddKeyframe(exposure, 40, num(1.0)))
        r.state.setCurrentFrame(1)
        assertEquals(false, r.state.jumpToPreviousKeyframe())
        val seen = mutableListOf<Int>()
        while (r.state.jumpToNextKeyframe()) seen += r.state.currentFrame.value
        assertEquals(listOf(5, 10, 40), seen)
        assertEquals(40, r.state.currentFrame.value)
        val back = mutableListOf<Int>()
        while (r.state.jumpToPreviousKeyframe()) back += r.state.currentFrame.value
        assertEquals(listOf(10, 5), back)
    }

    @Test
    fun `keyframe filter prunes the selection, follows edits and resets`() = runTest {
        val r = Rig(this)
        for (f in listOf(1, 40, 90)) r.state.execute(EditCommand.AddKeyframe(exposure, f, num(1.0)))
        r.state.chooseFrame(10)
        r.state.selectFrame(95, extend = true, toggle = false)
        assertEquals(86, r.state.selection.value.frames.size)
        val history = r.state.history.value
        r.state.setFrameFilter(FrameFilter.KEYFRAMES)
        assertEquals(setOf(40, 90), r.state.selection.value.frames)
        assertEquals(95, r.state.currentFrame.value)
        assertSame(history, r.state.history.value)
        // Ranges and explicit selections only take shown frames.
        r.state.selectFrame(1, extend = true, toggle = false)
        assertEquals(setOf(1), r.state.selection.value.frames)
        r.state.chooseFrame(40)
        r.state.selectFrame(90, extend = true, toggle = false)
        assertEquals(setOf(40, 90), r.state.selection.value.frames)
        r.state.setSelection(setOf(2, 40))
        assertEquals(setOf(40), r.state.selection.value.frames)
        // An edit, undo or redo that hides a frame drops it from the selection.
        r.state.setSelection(setOf(40, 90))
        r.state.execute(EditCommand.DeleteKeyframe("exposure", 90))
        assertEquals(setOf(40), r.state.selection.value.frames)
        r.state.undo()
        assertEquals(setOf(40), r.state.selection.value.frames)
        r.state.setSelection(setOf(40, 90))
        r.state.redo()
        assertEquals(setOf(40), r.state.selection.value.frames)
        r.state.undo()
        assertEquals(listOf(1, 40, 90), keyframeFrames(r.project.keyframes))
        // Opening a sequence resets the filter.
        r.state.open(file, newProject())
        assertEquals(FrameFilter.ALL, r.state.frameFilter.value)
        r.state.setFrameFilter(FrameFilter.KEYFRAMES)
        r.state.closeSequence()
        assertEquals(FrameFilter.ALL, r.state.frameFilter.value)
    }

    @Test
    fun `edits are undone and redone with readable names`() = runTest {
        val r = Rig(this)
        val opened = r.project
        r.state.execute(EditCommand.AddKeyframe(exposure, 10, num(1.0)))
        r.state.execute(EditCommand.AddKeyframe(exposure, 20, num(2.0)))
        r.state.execute(EditCommand.MoveKeyframe("exposure", 20, 30))
        assertEquals(listOf(10, 30), r.keyframeFrames())
        assertEquals(
            listOf("Open", "Add exposure keyframe at frame 10", "Add exposure keyframe at frame 20", "Move exposure keyframe from frame 20 to 30"),
            r.state.history.value!!.labels,
        )
        r.state.undo()
        assertEquals(listOf(10, 20), r.keyframeFrames())
        r.state.redo()
        assertEquals(listOf(10, 30), r.keyframeFrames())
        r.state.execute(EditCommand.DeleteKeyframe("exposure", 10))
        assertEquals(listOf(30), r.keyframeFrames())
        r.state.jumpToHistory(0)
        assertSame(opened, r.project)
        r.state.jumpToHistory(2)
        assertEquals(listOf(10, 20), r.keyframeFrames())
    }

    @Test
    fun `new edit after undo drops redo entries`() = runTest {
        val r = Rig(this)
        r.state.execute(EditCommand.AddKeyframe(exposure, 10, num(1.0)))
        r.state.execute(EditCommand.AddKeyframe(exposure, 20, num(2.0)))
        r.state.undo()
        r.state.execute(EditCommand.AddKeyframe(exposure, 40, num(4.0)))
        val h = r.state.history.value!!
        assertTrue(!h.canRedo)
        assertEquals(2, h.entries.size)
        assertEquals(listOf(10, 40), r.keyframeFrames())
    }

    @Test
    fun `slider changes merge into one step`() = runTest {
        val r = Rig(this)
        r.state.execute(EditCommand.AddKeyframe(exposure, 10, num(0.0)))
        r.clock.millis += 5_000 // an add followed quickly by changes is one step; this one starts the changes apart
        for (i in 1..5) {
            r.clock.millis += 100
            r.state.execute(EditCommand.ChangeKeyframe("exposure", 10, num(i.toDouble())))
        }
        assertEquals(2, r.state.history.value!!.entries.size)
        r.state.undo()
        assertEquals(0.0, (r.project.keyframes.byControl["exposure"]!!.frames[0].value as SettingValue.Numeric).value)

        // base value drag merges; a pause longer than the window starts a new step
        r.state.execute(EditCommand.ChangeBaseValue(exposure, num(1.0)))
        r.clock.millis += 200
        r.state.execute(EditCommand.ChangeBaseValue(exposure, num(2.0)))
        r.clock.millis += 5_000
        r.state.execute(EditCommand.ChangeBaseValue(exposure, num(3.0)))
        assertEquals(3, r.state.history.value!!.entries.size)
    }

    @Test
    fun `invalid edits are rejected and leave history alone`() = runTest {
        val r = Rig(this)
        r.state.execute(EditCommand.AddKeyframe(exposure, 10, num(1.0)))
        assertIs<EditResult.Rejected>(r.state.execute(EditCommand.AddKeyframe(exposure, 10, num(2.0))))
        assertIs<EditResult.Rejected>(r.state.execute(EditCommand.AddKeyframe(exposure, 101, num(2.0))))
        assertIs<EditResult.Rejected>(r.state.execute(EditCommand.DeleteKeyframe("exposure", 11)))
        assertIs<EditResult.Rejected>(r.state.execute(EditCommand.MoveKeyframe("nothing", 1, 2)))
        assertEquals(1, r.state.history.value!!.entries.size)
    }

    @Test
    fun `no command alters deflicker values`() = runTest {
        val r = Rig(this)
        val deflicker = r.project.deflicker
        r.state.execute(EditCommand.AddKeyframe(exposure, 3, num(1.0)))
        r.state.execute(EditCommand.ChangeKeyframe("exposure", 3, num(2.0)))
        r.state.execute(EditCommand.MoveKeyframe("exposure", 3, 4))
        r.state.execute(EditCommand.ChangeBaseValue(exposure, num(1.0)))
        assertSame(deflicker, r.project.deflicker)
        r.state.execute(EditCommand.ChangeEngine(EngineRef("adobe", "1")))
        r.state.execute(EditCommand.DeleteKeyframe("exposure", 4)) // rejected: new engine has none
        // The new engine has no deflicker result; the old engine's stays with it.
        assertEquals(emptyMap(), r.project.deflicker.offsets)
        assertSame(deflicker, r.project.recordOf("rt").deflicker)
    }

    @Test
    fun `engine switch starts a new set, keeps the old and is undoable`() = runTest {
        val r = Rig(this)
        r.state.execute(EditCommand.AddKeyframe(exposure, 10, num(1.0)))
        r.state.execute(EditCommand.ChangeEngine(EngineRef("adobe", "1")))
        assertNull(r.keyframeFrames())
        assertEquals(listOf(10), r.project.keyframesByEngine["rt"]!!.byControl["exposure"]!!.frames.map { it.frame })
        r.state.execute(EditCommand.AddKeyframe(exposure, 50, num(1.0)))
        r.state.undo()
        r.state.undo()
        assertEquals("rt", r.project.engine.id)
        assertEquals(listOf(10), r.keyframeFrames())
        assertEquals(
            "Change engine to adobe 1",
            r.state.history.value!!.entries[1].name,
        )
    }

    private val temperature = ControlKey("temperature", InterpolationKind.MIRED, SettingValue.Numeric(5000.0))
    private val tint = ControlKey("tint", InterpolationKind.LINEAR, SettingValue.Numeric(0.0))

    private fun numAt(p: Project, id: String, frame: Int): Double =
        ((p.keyframes.byControl[id]!!.valueAt(frame)) as SettingValue.Numeric).value

    @Test
    fun `suggested keyframes are one undo step and keep resolved settings without keyframes`() = runTest {
        val r = Rig(this)
        r.state.execute(EditCommand.ChangeBaseValue(exposure, num(0.7)))
        val before = r.project
        val controls = listOf(exposure, temperature)
        fun resolved(p: Project) = resolveAll(SettingsLayers(p.base, p.keyframes, deflicker = p.deflicker), 100, controls)
        val frames = listOf(1, 25, 50, 100)
        assertEquals(EditResult.Applied, r.state.execute(EditCommand.ApplySuggestedKeyframes(controls, frames, EditCommand.SuggestMode.ADD)))
        assertEquals(resolved(before), resolved(r.project))
        assertEquals("Add 4 suggested keyframes", r.state.history.value!!.entries.last().name)
        assertEquals(2, r.state.history.value!!.entries.size)
        r.state.undo()
        assertNull(r.keyframeFrames())
        r.state.redo()
        assertEquals(frames, r.keyframeFrames())
    }

    @Test
    fun `add keeps existing keyframes, replace samples the old curve`() = runTest {
        val r = Rig(this)
        r.state.execute(EditCommand.AddKeyframe(temperature, 1, num(3000.0)))
        r.state.execute(EditCommand.AddKeyframe(temperature, 100, num(9000.0)))
        r.state.execute(EditCommand.AddKeyframe(exposure, 10, num(1.0)))
        r.state.execute(EditCommand.AddKeyframe(tint, 5, num(2.0)))
        val old = r.project
        val oldTint = old.keyframes.byControl["tint"]!!.frames
        val deflicker = old.deflicker

        r.state.execute(EditCommand.ApplySuggestedKeyframes(listOf(temperature, exposure), listOf(10, 50), EditCommand.SuggestMode.ADD))
        assertEquals(listOf(1, 10, 50, 100), r.project.keyframes.byControl["temperature"]!!.frames.map { it.frame })
        assertEquals(listOf(10, 50), r.keyframeFrames())
        assertEquals(1.0, numAt(r.project, "exposure", 10))
        assertEquals(numAt(old, "temperature", 50), numAt(r.project, "temperature", 50))
        r.state.undo()

        r.state.execute(EditCommand.ApplySuggestedKeyframes(listOf(temperature), listOf(25, 75), EditCommand.SuggestMode.REPLACE))
        assertEquals("Replace keyframes with 2 suggested", r.state.history.value!!.entries.last().name)
        assertEquals(listOf(25, 75), r.project.keyframes.byControl["temperature"]!!.frames.map { it.frame })
        assertEquals(numAt(old, "temperature", 25), numAt(r.project, "temperature", 25), 1e-9)
        assertEquals(numAt(old, "temperature", 75), numAt(r.project, "temperature", 75), 1e-9)
        assertEquals(listOf(10), r.keyframeFrames())
        assertEquals(oldTint, r.project.keyframes.byControl["tint"]!!.frames)
        assertSame(deflicker, r.project.deflicker)
    }

    @Test
    fun `suggested keyframes reject bad input and ignore no-op adds`() = runTest {
        val r = Rig(this)
        r.state.execute(EditCommand.AddKeyframe(exposure, 10, num(1.0)))
        val n = r.state.history.value!!.entries.size
        val add = EditCommand.SuggestMode.ADD
        assertIs<EditResult.Rejected>(r.state.execute(EditCommand.ApplySuggestedKeyframes(listOf(exposure), listOf(0, 5), add)))
        assertIs<EditResult.Rejected>(r.state.execute(EditCommand.ApplySuggestedKeyframes(listOf(exposure), listOf(101), add)))
        assertIs<EditResult.Rejected>(r.state.execute(EditCommand.ApplySuggestedKeyframes(emptyList(), listOf(5), add)))
        assertEquals(EditResult.NoChange, r.state.execute(EditCommand.ApplySuggestedKeyframes(listOf(exposure), listOf(10), add)))
        assertEquals(n, r.state.history.value!!.entries.size)
    }

    @Test
    fun `boost is a view setting outside history and project, off on open and close, paused by playback`() = runTest {
        val r = Rig(this)
        r.state.execute(EditCommand.AddKeyframe(exposure, 10, num(1.0)))
        val history = r.state.history.value
        val project = r.project
        r.state.setBoost(true)
        assertTrue(r.state.boost.value)
        assertSame(history, r.state.history.value)
        assertSame(project, r.project)
        assertTrue(boostShown(true, PlaybackState.STOPPED))
        assertEquals(false, boostShown(true, PlaybackState.PLAYING))
        r.state.setPlayback(PlaybackState.PLAYING)
        assertTrue(r.state.boost.value)
        r.state.open(file, newProject())
        assertEquals(false, r.state.boost.value)
        r.state.toggleBoost()
        r.state.closeSequence()
        assertEquals(false, r.state.boost.value)
        r.state.setBoostBlocked("no vibrance")
        r.state.setBoost(true)
        assertEquals(false, r.state.boost.value)
        r.state.setBoostBlocked(null)
        r.state.toggleBoost()
        assertTrue(r.state.boost.value)
        r.state.setBoostBlocked("lost")
        assertEquals(false, r.state.boost.value)
    }

    @Test
    fun `view changes keep frame and selection`() = runTest {
        val r = Rig(this)
        r.state.chooseFrame(42)
        r.state.setSelection(setOf(40, 41, 42, 500))
        ViewMode.entries.forEach { r.state.setViewMode(it) }
        assertEquals(42, r.state.currentFrame.value)
        assertEquals(setOf(40, 41, 42), r.state.selection.value.frames)
        r.state.setPlayback(PlaybackState.PLAYING)
        assertEquals(PlaybackState.PLAYING, r.state.playback.value)
        r.state.setCurrentFrame(1000)
        assertEquals(100, r.state.currentFrame.value)
        assertEquals(setOf(40, 41, 42), r.state.selection.value.frames)
    }

    @Test
    fun `autosave runs shortly after an edit, once for a burst`() = runTest {
        val r = Rig(this)
        r.state.execute(EditCommand.AddKeyframe(exposure, 10, num(1.0)))
        advanceTimeBy(300)
        r.state.execute(EditCommand.AddKeyframe(exposure, 20, num(1.0)))
        advanceTimeBy(100)
        runCurrent()
        assertEquals(0, r.saves.size)
        advanceTimeBy(200)
        runCurrent()
        assertEquals(1, r.saves.size)
        assertSame(r.project, r.saves[0])
        assertIs<SaveStatus.Saved>(r.state.saveStatus.value)
    }

    @Test
    fun `save failure is shown and edits stay in memory until a later save works`() = runTest {
        val r = Rig(this)
        r.failSave = true
        r.state.execute(EditCommand.AddKeyframe(exposure, 10, num(1.0)))
        advanceTimeBy(600)
        runCurrent()
        assertEquals(SaveStatus.Failed("disk full"), r.state.saveStatus.value)
        assertEquals(listOf(10), r.keyframeFrames())
        r.failSave = false
        r.state.close()
        assertIs<SaveStatus.Saved>(r.state.saveStatus.value)
        assertSame(r.project, r.saves.last())
    }

    @Test
    fun `closing saves pending edits at once and cancels the timer`() = runTest {
        val r = Rig(this)
        r.state.execute(EditCommand.AddKeyframe(exposure, 10, num(1.0)))
        r.state.close()
        assertEquals(1, r.saves.size)
        advanceTimeBy(5_000)
        runCurrent()
        assertEquals(1, r.saves.size)
    }
}
