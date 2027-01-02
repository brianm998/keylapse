package io.github.brianm998.keylapse.app.state

import io.github.brianm998.keylapse.core.ControlKey
import io.github.brianm998.keylapse.core.DeflickerLayer
import io.github.brianm998.keylapse.core.InterpolationKind
import io.github.brianm998.keylapse.core.SettingValue
import io.github.brianm998.keylapse.core.SettingsLayers
import io.github.brianm998.keylapse.core.resolveAll
import io.github.brianm998.keylapse.core.valueAt
import io.github.brianm998.keylapse.engine.ControlSpec
import io.github.brianm998.keylapse.engine.SharedControl
import io.github.brianm998.keylapse.project.EngineRef
import io.github.brianm998.keylapse.project.FrameRecord
import io.github.brianm998.keylapse.project.Project
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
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

    /**
     * Waking a collector calls its dispatcher, and Compose's test dispatcher takes a lock of its own there, which it
     * also holds while the review timer calls [AppState.reviewTick]. Each case forces that interleaving: one thread
     * holds the other lock and ticks only once the change has woken a collector, which wants the same lock.
     */
    @Test
    fun `no change wakes a collector while the state is locked`() {
        fun deadlocks(watched: (AppState) -> Flow<*>, change: (AppState) -> Unit, before: (AppState) -> Unit = {}): Boolean {
            val scope = CoroutineScope(Job() + Dispatchers.Unconfined)
            val app = AppState(scope, autosaveDelayMillis = 60_000, saveFile = { _, _ -> })
            app.open(file, newProject())
            before(app)
            val other = Any()
            val otherHeld = CountDownLatch(1)
            val woken = CountDownLatch(1)
            scope.launch { watched(app).drop(1).collect { woken.countDown(); synchronized(other) {} } }
            val timer = thread(isDaemon = true) {
                synchronized(other) {
                    otherHeld.countDown()
                    woken.await(5, TimeUnit.SECONDS)
                    app.reviewTick()
                }
            }
            val changer = thread(isDaemon = true) { otherHeld.await(); change(app) }
            changer.join(5_000)
            timer.join(5_000)
            val stuck = changer.isAlive || timer.isAlive
            if (!stuck) {
                assertEquals(0, woken.count, "the change did not reach the collector")
                scope.cancel()
            }
            return stuck
        }

        val edit: (AppState) -> Unit = { it.execute(EditCommand.AddKeyframe(exposure, 5, num(1.0))) }
        val cases = mapOf(
            "sequence" to { deadlocks({ it.sequence }, edit) },
            "history" to { deadlocks({ it.history }, edit) },
            "save status" to { deadlocks({ it.saveStatus }, edit) },
            "current frame" to { deadlocks({ it.currentFrame }, { it.chooseFrame(2) }) },
            "selection" to { deadlocks({ it.selection }, { it.setSelection(setOf(2, 3)) }) },
            "playback" to { deadlocks({ it.playback }, { it.setPlayback(PlaybackState.PLAYING) }) },
            "frame filter" to { deadlocks({ it.frameFilter }, { it.setFrameFilter(FrameFilter.KEYFRAMES) }) },
            "boost" to { deadlocks({ it.boost }, { it.closeSequence() }, before = { it.setBoost(true) }) },
            "deflicker controls" to { deadlocks({ it.deflicker.controls }, { it.deflicker.window(7) }) },
        )
        assertEquals(emptyList(), cases.filterValues { it() }.keys.toList(), "changes that deadlocked")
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

    private fun withKeys(vararg frames: Int): Project {
        val r = Rig(TestScope())
        for (f in frames) r.state.execute(EditCommand.AddKeyframe(exposure, f, num(1.0)))
        return r.project
    }

    @Test
    fun `a sequence with keyframes opens in the keypoint view from any view`() = runTest {
        for (before in listOf(ViewMode.FRAME, ViewMode.GRID, ViewMode.COMPARE)) {
            val r = Rig(this)
            r.state.setViewMode(before)
            r.state.open(file, withKeys(1, 40))
            assertEquals(ViewMode.GRID, r.state.viewMode.value, "from $before")
            assertEquals(FrameFilter.KEYFRAMES, r.state.frameFilter.value)
            assertEquals(1, r.state.currentFrame.value)
            assertEquals(emptySet(), r.state.selection.value.frames)
        }
    }

    @Test
    fun `the current frame is the first keyframe when frame 1 has none`() = runTest {
        val r = Rig(this)
        r.state.open(file, withKeys(40, 90))
        assertEquals(40, r.state.currentFrame.value)
        r.state.selectFrame(90, extend = true, toggle = false)
        assertEquals(setOf(40, 90), r.state.selection.value.frames)
    }

    @Test
    fun `without keyframes the filter is All and the view is unchanged, also after a keyed sequence`() = runTest {
        val r = Rig(this)
        r.state.setViewMode(ViewMode.COMPARE)
        r.state.open(file, newProject())
        assertEquals(FrameFilter.ALL, r.state.frameFilter.value)
        assertEquals(ViewMode.COMPARE, r.state.viewMode.value)
        r.state.open(file, withKeys(5))
        assertEquals(ViewMode.GRID, r.state.viewMode.value)
        r.state.setViewMode(ViewMode.FRAME)
        r.state.open(file, newProject())
        assertEquals(FrameFilter.ALL, r.state.frameFilter.value)
        assertEquals(ViewMode.FRAME, r.state.viewMode.value)
    }

    @Test
    fun `keyframes on another engine only do not count`() = runTest {
        val r = Rig(this)
        r.state.execute(EditCommand.AddKeyframe(exposure, 10, num(1.0)))
        r.state.execute(EditCommand.ChangeEngine(EngineRef("adobe", "1")))
        val p = r.project
        r.state.open(file, newProject())
        r.state.open(file, p)
        assertEquals(FrameFilter.ALL, r.state.frameFilter.value)
        assertEquals(ViewMode.FRAME, r.state.viewMode.value)
    }

    @Test
    fun `opening with the frame window popped out keeps it out and shows the keypoint view`() = runTest {
        val r = Rig(this)
        r.state.openFrameWindow()
        r.state.open(file, withKeys(10))
        assertTrue(r.state.frameDetached.value)
        assertEquals(ViewMode.GRID, r.state.viewMode.value)
        assertEquals(FrameFilter.KEYFRAMES, r.state.frameFilter.value)
    }

    @Test
    fun `adding a keyframe by hand and switching engine leave the view and filter`() = runTest {
        val r = Rig(this)
        r.state.execute(EditCommand.AddKeyframe(exposure, 10, num(1.0)))
        r.state.execute(EditCommand.ChangeEngine(EngineRef("adobe", "1")))
        assertEquals(ViewMode.FRAME, r.state.viewMode.value)
        assertEquals(FrameFilter.ALL, r.state.frameFilter.value)
        r.state.undo()
        assertEquals(ViewMode.FRAME, r.state.viewMode.value)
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

    // Two engines with the same shared controls on different scales, and one engine-specific slider on the old one.
    private val oldSpecs = listOf(
        ControlSpec("E", SharedControl.EXPOSURE, "Exposure", -5.0, 5.0, 0.0, 0.01, InterpolationKind.LINEAR),
        ControlSpec("T", SharedControl.TEMPERATURE, "Temperature", 1500.0, 60000.0, 5500.0, 10.0, InterpolationKind.MIRED),
        ControlSpec("G", SharedControl.TINT, "Tint", 0.02, 10.0, 1.0, 0.01, InterpolationKind.LINEAR),
        ControlSpec("V", null, "Vibrance", -100.0, 100.0, 0.0, 1.0, InterpolationKind.LINEAR),
    )
    private val newSpecs = listOf(
        ControlSpec("Exposure2012", SharedControl.EXPOSURE, "Exposure", -2.0, 2.0, 0.0, 0.01, InterpolationKind.LINEAR),
        ControlSpec("Temperature", SharedControl.TEMPERATURE, "Temperature", 2000.0, 50000.0, 5500.0, 50.0, InterpolationKind.MIRED),
        ControlSpec("Tint", SharedControl.TINT, "Tint", -150.0, 150.0, 0.0, 1.0, InterpolationKind.LINEAR),
    )
    private val adobe = EngineRef("adobe", "1")
    private val vibrance = ControlKey("vibrance", InterpolationKind.LINEAR, SettingValue.Numeric(0.0))
    private val recreate get() = EditCommand.RecreateKeyframes(adobe, oldSpecs, newSpecs)
    private fun frames(p: Project, engine: String): Map<String, List<Int>> =
        p.recordOf(engine).keyframes.byControl.mapValues { (_, k) -> k.frames.map { it.frame } }

    @Test
    fun `recreate keys the same frames, limits values, takes the default tint and leaves the old engine alone`() = runTest {
        val r = Rig(this)
        r.state.execute(EditCommand.AddKeyframe(exposure, 10, num(4.0)))
        r.state.execute(EditCommand.AddKeyframe(exposure, 30, num(-4.0)))
        r.state.execute(EditCommand.AddKeyframe(ControlKey("temperature", InterpolationKind.MIRED, num(5500.0)), 20, num(55000.0)))
        r.state.execute(EditCommand.AddKeyframe(vibrance, 50, num(30.0))) // only an engine-specific slider
        r.state.execute(EditCommand.ChangeBaseValue(ControlKey("temperature", InterpolationKind.MIRED, num(5500.0)), num(6000.0)))
        val oldKeys = r.project.keyframes
        assertEquals(EditResult.Applied, r.state.execute(recreate))
        val p = r.project
        assertEquals("adobe", p.engine.id)
        assertEquals(listOf(10, 20, 30, 50), keyframeFrames(p.keyframes))
        assertEquals(frames(p, "rt").values.flatten().toSet(), frames(p, "adobe").values.flatten().toSet())
        assertEquals(setOf("exposure", "temperature", "tint"), p.keyframes.byControl.keys)
        // Exposure: the old curve, limited to the new range (±2); at frame 20 it is the curve's midpoint, 0.
        assertEquals(2.0, numAt(p, "exposure", 10))
        assertEquals(0.0, numAt(p, "exposure", 20), 1e-9)
        assertEquals(-2.0, numAt(p, "exposure", 30))
        assertEquals(-2.0, numAt(p, "exposure", 50))
        // Temperature: the old curve (one keyframe at 55000, so flat) limited to 50000.
        assertEquals(List(4) { 50000.0 }, listOf(10, 20, 30, 50).map { numAt(p, "temperature", it) })
        // Tint is the new default, never the old value (1.0).
        assertEquals(List(4) { 0.0 }, listOf(10, 20, 30, 50).map { numAt(p, "tint", it) })
        assertSame(oldKeys, p.recordOf("rt").keyframes)
    }

    @Test
    fun `recreate uses the base value where the old engine has no curve and goes both ways`() = runTest {
        val r = Rig(this)
        r.state.execute(EditCommand.AddKeyframe(exposure, 5, num(1.0)))
        r.state.execute(EditCommand.ChangeBaseValue(ControlKey("temperature", InterpolationKind.MIRED, num(5500.0)), num(6500.0)))
        r.state.execute(recreate)
        assertEquals(6500.0, numAt(r.project, "temperature", 5))
        // The other way: tint takes the target's own default (1.0), not the 40 it had.
        r.state.execute(EditCommand.ChangeKeyframe("tint", 5, num(40.0)))
        val back = r.state.execute(EditCommand.RecreateKeyframes(EngineRef("rt", "5.9"), newSpecs, oldSpecs))
        // rt has keyframes from before; the new set replaces them, made from adobe's.
        assertEquals(EditResult.Applied, back)
        assertEquals(1.0, numAt(r.project, "tint", 5))
        assertEquals(6500.0, numAt(r.project, "temperature", 5))
    }

    @Test
    fun `recreate is one undo step, redo restores it and undo shows the old engine`() = runTest {
        val r = Rig(this)
        r.state.execute(EditCommand.AddKeyframe(exposure, 10, num(1.0)))
        val before = r.state.history.value!!.entries.size
        r.state.execute(recreate)
        assertEquals(before + 1, r.state.history.value!!.entries.size)
        assertEquals("Re-create keyframes for adobe", r.state.history.value!!.entries.last().name)
        val after = r.project
        r.state.undo()
        assertEquals("rt", r.project.engine.id)
        assertEquals(listOf(10), r.keyframeFrames())
        assertEquals(emptyMap(), frames(r.project, "adobe"))
        r.state.redo()
        assertEquals("adobe", r.project.engine.id)
        assertEquals(after.keyframes.byControl.keys, r.project.keyframes.byControl.keys)
        assertEquals(listOf(10), keyframeFrames(r.project.keyframes))
    }

    @Test
    fun `a plain switch is saved but is no history step and keeps redo`() = runTest {
        val r = Rig(this)
        r.state.execute(EditCommand.AddKeyframe(exposure, 10, num(1.0)))
        r.state.execute(EditCommand.AddKeyframe(exposure, 20, num(1.0)))
        r.state.undo()
        assertTrue(r.state.history.value!!.canRedo)
        assertTrue(r.state.switchEngine(adobe))
        assertEquals("adobe", r.project.engine.id)
        assertEquals(3, r.state.history.value!!.labels.size)
        assertTrue(r.state.history.value!!.canRedo)
        assertEquals(false, r.state.switchEngine(adobe))
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals("adobe", r.saves.last().engine.id)
    }

    @Test
    fun `an edit made on the other engine applies to it, and undoing it shows that engine`() = runTest {
        val r = Rig(this)
        r.state.execute(EditCommand.AddKeyframe(exposure, 10, num(1.0)))
        r.state.switchEngine(adobe) // set up elsewhere: the snapshot of the history still says rt
        r.state.execute(EditCommand.AddKeyframe(exposure, 7, num(0.5)))
        assertEquals("adobe", r.project.engine.id)
        assertEquals(listOf(7), r.keyframeFrames())
        assertEquals(listOf(10), frames(r.project, "rt")["exposure"])
        r.state.switchEngine(EngineRef("rt", "5.9"))
        r.state.undo()
        // The step edited adobe, so adobe is shown, without the keyframe.
        assertEquals("adobe", r.project.engine.id)
        assertNull(r.keyframeFrames())
        assertEquals(listOf(10), frames(r.project, "rt")["exposure"])
        r.state.redo()
        assertEquals("adobe", r.project.engine.id)
        assertEquals(listOf(7), r.keyframeFrames())
    }

    @Test
    fun `edits on different engines within the merge window stay two steps`() = runTest {
        val r = Rig(this)
        r.state.execute(EditCommand.ChangeBaseValue(exposure, num(1.0)))
        r.state.switchEngine(adobe)
        r.state.execute(EditCommand.ChangeBaseValue(exposure, num(2.0)))
        assertEquals(2, r.state.history.value!!.entries.size)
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

    // ---- copy settings to the next keyframe ----

    private fun valueOf(r: Rig, id: String, frame: Int): Double? =
        (r.project.keyframes.byControl[id]?.valueAt(frame) as? SettingValue.Numeric)?.value

    private fun copyRig(scope: TestScope): Rig {
        val r = Rig(scope)
        val temp = ControlKey("temperature", InterpolationKind.LINEAR, SettingValue.Numeric(0.0))
        val tint = ControlKey("tint", InterpolationKind.LINEAR, SettingValue.Numeric(0.0))
        for ((c, v) in listOf(exposure to (1.0 to 2.0), temp to (10.0 to 20.0), tint to (3.0 to 4.0))) {
            r.state.execute(EditCommand.AddKeyframe(c, 1, num(v.first)))
            r.state.execute(EditCommand.AddKeyframe(c, 50, num(v.second)))
        }
        return r
    }

    @Test
    fun `copy settings gives the next keyframe the current values and jumps`() = runTest {
        val r = copyRig(this)
        val unkeyed = ControlKey("contrast", InterpolationKind.LINEAR, SettingValue.Numeric(0.0))
        r.state.execute(EditCommand.AddKeyframe(ControlKey("solo", InterpolationKind.LINEAR, SettingValue.Numeric(0.0)), 1, num(7.0)))
        r.state.execute(EditCommand.AddKeyframe(exposure, 80, num(9.0)))
        r.state.setCurrentFrame(1)
        r.state.execute(EditCommand.ChangeKeyframe("exposure", 1, num(5.0)))
        val offsets = r.project.deflicker
        assertTrue(r.state.copySettingsToNextKeyframe())
        assertEquals(50, r.state.currentFrame.value)
        assertEquals(5.0, valueOf(r, "exposure", 50))
        assertEquals(10.0, valueOf(r, "temperature", 50))
        assertEquals(3.0, valueOf(r, "tint", 50))
        assertEquals(7.0, valueOf(r, "solo", 50))
        assertEquals(9.0, valueOf(r, "exposure", 80))
        assertNull(r.project.keyframes.byControl[unkeyed.id])
        assertEquals(offsets, r.project.deflicker)
        // Changing the source afterwards leaves the target alone.
        r.state.execute(EditCommand.ChangeKeyframe("solo", 1, num(0.0)))
        assertEquals(7.0, valueOf(r, "solo", 50))
    }

    @Test
    fun `copy settings from between keyframes copies interpolated values`() = runTest {
        val r = copyRig(this)
        r.state.setCurrentFrame(25)
        val expected = valueOf(r, "exposure", 25)
        assertTrue(r.state.copySettingsToNextKeyframe())
        assertEquals(50, r.state.currentFrame.value)
        assertEquals(expected, valueOf(r, "exposure", 50))
    }

    @Test
    fun `copy settings is one undo step per copy and none when it matches`() = runTest {
        val r = copyRig(this)
        r.state.execute(EditCommand.AddKeyframe(exposure, 80, num(9.0)))
        val steps = r.state.history.value!!.labels.size
        r.state.setCurrentFrame(1)
        r.state.copySettingsToNextKeyframe()
        r.state.copySettingsToNextKeyframe()
        assertEquals(steps + 2, r.state.history.value!!.labels.size)
        assertEquals(80, r.state.currentFrame.value)
        r.state.undo()
        assertEquals(1.0, valueOf(r, "exposure", 50))
        assertEquals(9.0, valueOf(r, "exposure", 80))
        r.state.redo()
        assertEquals(1.0, valueOf(r, "exposure", 80))
        // Already matching: no step, but still jumps.
        r.state.setCurrentFrame(50)
        val n = r.state.history.value!!.labels.size
        assertTrue(r.state.copySettingsToNextKeyframe())
        assertEquals(n, r.state.history.value!!.labels.size)
        assertEquals(80, r.state.currentFrame.value)
    }

    @Test
    fun `copy settings does nothing without a later keyframe or a sequence`() = runTest {
        val r = copyRig(this)
        r.state.setCurrentFrame(50)
        val before = r.project
        assertEquals(false, r.state.copySettingsToNextKeyframe())
        assertSame(before, r.project)
        assertEquals(50, r.state.currentFrame.value)
        r.state.closeSequence()
        assertEquals(false, r.state.copySettingsToNextKeyframe())
    }

    @Test
    fun `copy settings leaves the other engine's keyframes unchanged`() = runTest {
        val r = twoEngines(this)
        r.state.setCurrentFrame(10)
        r.state.execute(EditCommand.ChangeKeyframe("exposure", 10, num(2.5)))
        val adobe = r.project.recordOf("adobe").keyframes
        assertTrue(r.state.copySettingsToNextKeyframe())
        assertEquals(adobe, r.project.recordOf("adobe").keyframes)
        assertEquals(2.5, valueOf(r, "exposure", 50))
    }

    // ---- keyframe frames stay the same in every set-up engine ----

    /** rt has exposure keyframes at 10 (1.0) and 50 (3.0); adobe was re-created from it; rt is active. */
    private fun twoEngines(scope: TestScope): Rig {
        val r = Rig(scope)
        r.state.execute(EditCommand.AddKeyframe(exposure, 10, num(1.0)))
        r.state.execute(EditCommand.AddKeyframe(exposure, 50, num(3.0)))
        r.state.execute(recreate)
        r.state.switchEngine(EngineRef("rt", "5.9"))
        return r
    }

    private fun sameFrames(p: Project) {
        val sets = p.engines.filter { it.value.isSetUp }.values.map { keyframeFrames(it.keyframes) }
        assertTrue(sets.distinct().size <= 1, "keyframe frames differ: $sets")
    }

    private fun adobeExposure(p: Project, frame: Int): Double =
        ((p.recordOf("adobe").keyframes.byControl["exposure"]!!.valueAt(frame)) as SettingValue.Numeric).value

    /** Runs [edit], checks [check] on the result, then undo restores the old engines and redo the new ones. */
    private fun Rig.edit(edit: () -> Unit, check: (Project) -> Unit) {
        val before = project.keyframesByEngine
        edit()
        sameFrames(project)
        check(project)
        val after = project.keyframesByEngine
        state.undo()
        assertEquals(before, project.keyframesByEngine)
        state.redo()
        assertEquals(after, project.keyframesByEngine)
    }

    @Test
    fun `an added frame appears in the other engine with its old curve value`() = runTest {
        val r = twoEngines(this)
        val old = adobeExposure(r.project, 30)
        r.edit({ r.state.execute(EditCommand.AddKeyframe(exposure, 30, num(-4.0))) }) { p ->
            assertEquals(listOf(10, 30, 50), frames(p, "adobe")["exposure"])
            assertEquals(listOf(10, 30, 50), frames(p, "adobe")["tint"])
            assertEquals(old, adobeExposure(p, 30), 1e-9)
        }
    }

    @Test
    fun `changing a value and keying a second slider on a keyed frame leave the other engine alone`() = runTest {
        val r = twoEngines(this)
        val adobeBefore = r.project.recordOf("adobe")
        r.edit({ r.state.execute(EditCommand.ChangeKeyframe("exposure", 10, num(2.0))) }) {
            assertEquals(adobeBefore.keyframes, it.recordOf("adobe").keyframes)
        }
        r.edit({ r.state.execute(EditCommand.AddKeyframe(tint, 10, num(2.0))) }) {
            assertEquals(adobeBefore.keyframes, it.recordOf("adobe").keyframes)
        }
    }

    @Test
    fun `move carries the other engine's keyframes, or adds and removes frames`() = runTest {
        val r = twoEngines(this)
        val v = adobeExposure(r.project, 10)
        r.edit({ r.state.execute(EditCommand.MoveKeyframe("exposure", 10, 20)) }) { p ->
            assertEquals(listOf(20, 50), frames(p, "adobe")["exposure"])
            assertEquals(v, adobeExposure(p, 20), 1e-9)
        }
        // Frame 50 stays a keyframe frame through tint on rt, so moving exposure away only adds a frame.
        r.state.execute(EditCommand.AddKeyframe(tint, 50, num(1.0)))
        r.edit({ r.state.execute(EditCommand.MoveKeyframe("exposure", 50, 60)) }) { p ->
            assertEquals(listOf(20, 50, 60), frames(p, "adobe")["exposure"])
        }
        // The target frame is already keyed on another slider: only the emptied frame goes.
        r.state.execute(EditCommand.AddKeyframe(tint, 70, num(1.0)))
        r.edit({ r.state.execute(EditCommand.MoveKeyframe("exposure", 60, 70)) }) { p ->
            assertEquals(listOf(20, 50, 70), frames(p, "adobe")["exposure"])
        }
    }

    @Test
    fun `delete removes the frame in the other engine and says so`() = runTest {
        val r = twoEngines(this)
        r.edit({ r.state.execute(EditCommand.DeleteKeyframe("exposure", 10)) }) { p ->
            assertEquals(listOf(50), frames(p, "adobe")["exposure"])
            assertEquals(listOf(50), frames(p, "adobe")["tint"])
            assertEquals("Delete exposure keyframe at frame 10 (also in other engines)", r.state.history.value!!.entries.last().name)
        }
        // A delete that leaves the frame keyed by another slider touches nothing.
        r.state.execute(EditCommand.AddKeyframe(tint, 50, num(1.0)))
        val adobe = r.project.recordOf("adobe")
        r.state.execute(EditCommand.DeleteKeyframe("exposure", 50))
        assertEquals(adobe.keyframes, r.project.recordOf("adobe").keyframes)
        // Deleting the last frame leaves no engine set up; undo brings both back.
        r.state.execute(EditCommand.DeleteKeyframe("tint", 50))
        assertTrue(r.project.engines.none { it.value.isSetUp })
        r.state.undo()
        assertEquals(listOf(50), frames(r.project, "adobe")["exposure"])
    }

    @Test
    fun `suggested add and replace keep other engines on the same frames`() = runTest {
        val r = twoEngines(this)
        r.edit({
            r.state.execute(EditCommand.ApplySuggestedKeyframes(listOf(exposure), listOf(30, 50), EditCommand.SuggestMode.ADD))
        }) { assertEquals(listOf(10, 30, 50), frames(it, "adobe")["exposure"]) }
        val v = adobeExposure(r.project, 40)
        r.edit({
            r.state.execute(EditCommand.ApplySuggestedKeyframes(listOf(exposure), listOf(40, 80), EditCommand.SuggestMode.REPLACE))
        }) { p ->
            assertEquals(listOf(40, 80), frames(p, "adobe")["exposure"])
            assertEquals(v, adobeExposure(p, 40), 1e-9)
        }
    }

    @Test
    fun `one engine set up means nothing extra, and a slider drag stays one step`() = runTest {
        val r = Rig(this)
        r.state.execute(EditCommand.AddKeyframe(exposure, 10, num(1.0)))
        assertEquals(setOf("rt"), r.project.engines.filter { it.value.isSetUp }.keys)
        val n = r.state.history.value!!.entries.size
        r.state.beginGesture()
        for (i in 1..5) r.state.execute(EditCommand.ChangeKeyframe("exposure", 10, num(i.toDouble())))
        r.state.endGesture()
        assertEquals(n + 1, r.state.history.value!!.entries.size)
    }

    @Test
    fun `random edits always end with the same keyframe frames in every set-up engine`() = runTest {
        val r = twoEngines(this)
        val rnd = java.util.Random(4678)
        val controls = listOf(exposure, tint, temperature)
        repeat(400) {
            val c = controls[rnd.nextInt(3)]
            val f = 1 + rnd.nextInt(12)
            val cmd = when (rnd.nextInt(6)) {
                0, 1 -> EditCommand.AddKeyframe(c, f, num(rnd.nextInt(3) + 1.0).let { if (c.id == "temperature") num(5000.0) else it })
                2 -> EditCommand.MoveKeyframe(c.id, f, 1 + rnd.nextInt(12))
                3 -> EditCommand.DeleteKeyframe(c.id, f)
                4 -> EditCommand.ChangeKeyframe(c.id, f, num(1.0).let { if (c.id == "temperature") num(6000.0) else it })
                else -> EditCommand.ApplySuggestedKeyframes(
                    listOf(c), listOf(f, 1 + rnd.nextInt(12)),
                    if (rnd.nextBoolean()) EditCommand.SuggestMode.ADD else EditCommand.SuggestMode.REPLACE,
                )
            }
            r.state.execute(cmd)
            r.clock.millis += 10_000
            sameFrames(r.project)
            if (rnd.nextInt(10) == 0) { r.state.undo(); sameFrames(r.project) }
            if (rnd.nextInt(10) == 0) { r.state.redo(); sameFrames(r.project) }
        }
    }

    // ---- frames that are not reviewed yet ----

    private fun unreviewed(r: Rig, engine: String) = r.project.unreviewedOf(engine)

    /** rt keyed at 10 and 50, adobe re-created and active: adobe has both frames marked. */
    private fun recreated(scope: TestScope): Rig = twoEngines(scope).also { it.state.switchEngine(adobe) }

    @Test
    fun `a project that never switched engine has no marks`() = runTest {
        val r = Rig(this)
        r.state.execute(EditCommand.AddKeyframe(exposure, 10, num(1.0)))
        r.state.execute(EditCommand.MoveKeyframe("exposure", 10, 12))
        assertEquals(emptySet(), r.project.unreviewed)
        assertEquals(emptySet(), unreviewed(r, "rt"))
        r.state.chooseFrame(12)
        r.clock.millis += 5_000
        assertEquals(false, r.state.reviewTick())
    }

    @Test
    fun `recreate marks every frame of the new engine only`() = runTest {
        val r = twoEngines(this)
        assertEquals(setOf(10, 50), unreviewed(r, "adobe"))
        assertEquals(emptySet(), unreviewed(r, "rt"))
        assertEquals(emptySet(), r.project.unreviewed) // rt is active
    }

    @Test
    fun `staying on a frame for a second with playback stopped reviews it, a quick pass or playback does not`() = runTest {
        val r = recreated(this)
        val s = r.state
        s.chooseFrame(10)
        r.clock.millis += 999
        assertEquals(false, s.reviewTick())
        s.chooseFrame(20) // a quick pass restarts the wait
        r.clock.millis += 2
        s.chooseFrame(10)
        r.clock.millis += 999
        assertEquals(false, s.reviewTick())
        assertEquals(setOf(10, 50), r.project.unreviewed)
        // Scrubbing with the current frame moving counts as a pass too.
        s.setCurrentFrame(50)
        r.clock.millis += 500
        s.setCurrentFrame(10)
        r.clock.millis += 999
        assertEquals(false, s.reviewTick())
        // Playing over a frame never reviews it, however long it takes, and stopping restarts the wait.
        s.setPlayback(PlaybackState.PLAYING)
        r.clock.millis += 5_000
        assertEquals(false, s.reviewTick())
        s.setPlayback(PlaybackState.STOPPED)
        r.clock.millis += 999
        assertEquals(false, s.reviewTick())
        r.clock.millis += 1
        assertEquals(true, s.reviewTick())
        assertEquals(setOf(50), r.project.unreviewed)
        assertEquals(false, s.reviewTick()) // nothing more to mark on frame 10
    }

    @Test
    fun `a frame that was current before an engine switch is not reviewed at once`() = runTest {
        val r = twoEngines(this)
        r.state.chooseFrame(10)
        r.clock.millis += 10_000
        r.state.switchEngine(adobe)
        assertEquals(false, r.state.reviewTick())
        r.clock.millis += 1_000
        assertEquals(true, r.state.reviewTick())
    }

    @Test
    fun `editing a frame reviews it and mark all reviewed clears the rest, with no undo step`() = runTest {
        val r = recreated(this)
        val steps = r.state.history.value!!.entries.size
        r.state.execute(EditCommand.ChangeKeyframe("exposure", 10, num(0.5)))
        assertEquals(setOf(50), r.project.unreviewed)
        assertEquals(steps + 1, r.state.history.value!!.entries.size)
        assertEquals(true, r.state.markAllReviewed())
        assertEquals(emptySet(), r.project.unreviewed)
        assertEquals(false, r.state.markAllReviewed())
        assertEquals(steps + 1, r.state.history.value!!.entries.size)
        // Frames the user added on the active engine are never marked.
        r.state.execute(EditCommand.AddKeyframe(exposure, 30, num(0.1)))
        assertEquals(emptySet(), r.project.unreviewed)
    }

    @Test
    fun `reviewing one engine leaves the other engine's marks alone`() = runTest {
        val r = recreated(this)
        r.state.execute(EditCommand.RecreateKeyframes(EngineRef("rt", "5.9"), newSpecs, oldSpecs))
        assertEquals(setOf(10, 50), unreviewed(r, "rt"))
        r.state.switchEngine(adobe)
        assertEquals(setOf(10, 50), unreviewed(r, "adobe"))
        r.state.markAllReviewed()
        assertEquals(emptySet(), unreviewed(r, "adobe"))
        assertEquals(setOf(10, 50), unreviewed(r, "rt"))
        r.state.execute(EditCommand.ChangeKeyframe("exposure", 10, num(0.5)))
        assertEquals(setOf(10, 50), unreviewed(r, "rt"))
    }

    @Test
    fun `marks follow a moved frame and go with a deleted one`() = runTest {
        val r = recreated(this)
        r.state.markReviewed(setOf(50))
        // The frame is moved slider by slider; the mark follows once no slider is keyed on the old frame.
        r.state.execute(EditCommand.MoveKeyframe("exposure", 10, 20))
        assertEquals(setOf(10), r.project.unreviewed)
        r.state.execute(EditCommand.MoveKeyframe("temperature", 10, 20))
        r.state.execute(EditCommand.MoveKeyframe("tint", 10, 20))
        assertEquals(setOf(20), r.project.unreviewed)
        r.clock.millis += 5_000
        for (id in listOf("exposure", "temperature", "tint")) r.state.execute(EditCommand.DeleteKeyframe(id, 20))
        assertEquals(emptySet(), r.project.unreviewed)
        assertEquals(emptySet(), unreviewed(r, "rt"))
        assertEquals(listOf(50), keyframeFrames(r.project.keyframes))
    }

    @Test
    fun `moving and deleting on the engine being edited carries the marks of the other one`() = runTest {
        val r = twoEngines(this) // rt active, adobe marked at 10 and 50
        r.state.execute(EditCommand.MoveKeyframe("exposure", 10, 20))
        assertEquals(setOf(20, 50), unreviewed(r, "adobe"))
        r.state.execute(EditCommand.DeleteKeyframe("exposure", 50))
        assertEquals(setOf(20), unreviewed(r, "adobe"))
        assertEquals(emptySet(), unreviewed(r, "rt"))
    }

    @Test
    fun `a frame added by matching is marked in the engine that was not edited`() = runTest {
        val r = twoEngines(this)
        r.state.switchEngine(adobe)
        r.state.markAllReviewed()
        r.state.switchEngine(EngineRef("rt", "5.9"))
        r.state.execute(EditCommand.AddKeyframe(exposure, 30, num(2.0)))
        assertEquals(setOf(30), unreviewed(r, "adobe"))
        assertEquals(emptySet(), unreviewed(r, "rt"))
        // Changing a value on rt reviews nothing on adobe and marks nothing there.
        r.state.execute(EditCommand.ChangeKeyframe("exposure", 10, num(2.5)))
        assertEquals(setOf(30), unreviewed(r, "adobe"))
    }

    @Test
    fun `undoing recreate removes the marks, redo brings them back, and reviewing survives other undos`() = runTest {
        val r = Rig(this)
        r.state.execute(EditCommand.AddKeyframe(exposure, 10, num(1.0)))
        r.clock.millis += 5_000
        r.state.execute(recreate)
        assertEquals(setOf(10), unreviewed(r, "adobe"))
        r.state.undo()
        assertEquals(emptySet(), unreviewed(r, "adobe"))
        r.state.redo()
        assertEquals(setOf(10), r.project.unreviewed)
        // Review frame 10, add frame 30 on adobe (rt follows), then undo that edit: 10 stays reviewed.
        r.state.markAllReviewed()
        r.clock.millis += 5_000
        r.state.execute(EditCommand.AddKeyframe(exposure, 30, num(1.0)))
        r.state.undo()
        assertEquals(emptySet(), r.project.unreviewed)
        r.state.redo()
        assertEquals(emptySet(), r.project.unreviewed)
    }

    @Test
    fun `marks are saved and reloaded`() = runTest {
        val r = recreated(this)
        r.state.markReviewed(setOf(10))
        val back = io.github.brianm998.keylapse.project.ProjectFile.decode(
            io.github.brianm998.keylapse.project.ProjectFile.encode(r.project),
        )
        assertEquals(setOf(50), back.unreviewed)
        assertEquals(emptySet(), back.unreviewedOf("rt"))
        r.state.save()
        assertEquals(setOf(50), r.saves.last().unreviewed)
    }

    @Test
    fun `popping out keeps frame and selection, shows Grid, and closing restores Frame from Grid and Compare`() = runTest {
        val app = Rig(this).state
        app.chooseFrame(8)
        app.selectFrame(10, extend = true, toggle = false)
        val selected = app.selection.value
        val frame = app.currentFrame.value
        app.openFrameWindow()
        assertTrue(app.frameDetached.value)
        assertEquals(ViewMode.GRID, app.viewMode.value)
        assertEquals(frame, app.currentFrame.value)
        assertEquals(selected, app.selection.value)
        app.setViewMode(ViewMode.COMPARE)
        app.closeFrameWindow()
        assertEquals(false, app.frameDetached.value)
        assertEquals(ViewMode.FRAME, app.viewMode.value)
        assertEquals(selected, app.selection.value)
        app.openFrameWindow()
        app.closeFrameWindow()
        assertEquals(ViewMode.FRAME, app.viewMode.value)
    }

    @Test
    fun `asking for Frame while detached leaves the view alone and raises the window`() = runTest {
        val app = Rig(this).state
        app.openFrameWindow()
        val before = app.frameRaise.value
        app.setViewMode(ViewMode.FRAME)
        assertEquals(ViewMode.GRID, app.viewMode.value)
        assertEquals(before + 1, app.frameRaise.value)
        app.setViewMode(ViewMode.COMPARE)
        assertEquals(ViewMode.COMPARE, app.viewMode.value)
        app.closeFrameWindow()
        app.setViewMode(ViewMode.GRID)
        app.setViewMode(ViewMode.FRAME)
        assertEquals(ViewMode.FRAME, app.viewMode.value)
    }

    @Test
    fun `no observer sees not Frame and not detached while the window opens or closes`() = runTest {
        val app = Rig(this).state
        val seen = mutableListOf<Pair<ViewMode, Boolean>>()
        val job = launch(kotlinx.coroutines.test.UnconfinedTestDispatcher(testScheduler)) {
            kotlinx.coroutines.flow.combine(app.viewMode, app.frameDetached) { m, d -> m to d }.collect { seen += it }
        }
        app.openFrameWindow()
        app.closeFrameWindow()
        job.cancel()
        assertTrue(seen.none { (m, d) -> m != ViewMode.FRAME && !d }, "$seen")
    }

    @Test
    fun `closing the sequence docks, opening another does not, and nothing pops out without a sequence`() = runTest {
        val r = Rig(this)
        val app = r.state
        app.openFrameWindow()
        app.open(file, newProject())
        assertTrue(app.frameDetached.value)
        app.closeSequence()
        assertEquals(false, app.frameDetached.value)
        assertEquals(ViewMode.FRAME, app.viewMode.value)
        app.openFrameWindow()
        assertEquals(false, app.frameDetached.value)
    }
}
