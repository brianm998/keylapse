package io.github.brianm998.keylapse.app.state

import io.github.brianm998.keylapse.app.thumbs.EngineProgress
import io.github.brianm998.keylapse.core.*
import io.github.brianm998.keylapse.core.deflicker.DeflickerAnalysis
import io.github.brianm998.keylapse.core.deflicker.DeflickerState
import io.github.brianm998.keylapse.core.deflicker.Smoothing
import io.github.brianm998.keylapse.project.*
import io.github.brianm998.keylapse.render.deflicker.DeflickerStage
import kotlinx.coroutines.*
import java.nio.file.Files
import kotlin.test.*

class SequenceStepsTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    /** Waits for the work to end: JUnit deletes the temporary folder next, and a render could still be writing there. */
    @AfterTest fun clean() = runBlocking { withTimeout(20_000) { scope.coroutineContext.job.cancelAndJoin() } }

    private val exposure = ControlKey("exposure", InterpolationKind.LINEAR, SettingValue.Numeric(0.0))
    private fun frames(n: Int = 6) = (1..n).map { FrameRecord("f$it.ARW", 10L, 20L) }
    private fun keyed(vararg at: Int) = KeyframeLayer(listOf(Keyframes(exposure, at.map { Keyframe(it, SettingValue.Numeric(0.5)) })))
    private fun project(record: EngineRecord = EngineRecord(), n: Int = 6, id: String = "a") =
        Project("/x", frames(n), EngineRef(id, "1"), engines = mapOf(id to record))

    private fun analysis(state: DeflickerState) = DeflickerAnalysis(mapOf(1 to 0.0), Smoothing.Fixed(5), null, state)
    private fun step(list: List<Step>, kind: StepKind) = list.single { it.kind == kind }
    private fun derive(
        p: Project, progress: EngineProgress? = EngineProgress(0, 0, 0), controls: DeflickerControls = DeflickerControls(),
        record: RenderEntry? = null, run: ExportRun = ExportRun.Idle, left: Long? = null,
    ) = SequenceSteps.derive(p, progress, controls, record, run, left)

    private fun entry(p: Project, first: Int = 1, last: Int = p.frames.size, complete: Boolean = true, fingerprint: String = RenderFingerprint.of(p, p.engine.id)) =
        RenderEntry(p.engine.id, fingerprint, first, last, p.frames.size, complete)

    private fun running(done: Int = 3, engine: String? = null) = ExportRun.Running(done, 6, emptyList(), null, null, false, engine)

    @Test fun listsTheFourStepsInOrder() {
        assertEquals(listOf(StepKind.Keyframes, StepKind.Preview, StepKind.Deflicker, StepKind.Export), derive(project()).map { it.kind })
    }

    @Test fun keyframesCountDistinctFramesAndThoseToReview() {
        val none = step(derive(project()), StepKind.Keyframes)
        assertEquals(StepState.NotStarted, none.state)
        val two = project(EngineRecord(keyframes = KeyframeLayer(listOf(
            Keyframes(exposure, listOf(Keyframe(1, SettingValue.Numeric(1.0)), Keyframe(4, SettingValue.Numeric(1.0)))),
            Keyframes(ControlKey("temperature", InterpolationKind.LINEAR, SettingValue.Numeric(5500.0)), listOf(Keyframe(4, SettingValue.Numeric(5000.0)))),
        ))))
        val set = step(derive(two), StepKind.Keyframes)
        assertEquals(StepState.Done, set.state)
        assertEquals("2 set", set.text)
        val review = project(EngineRecord(keyframes = keyed(1, 4), unreviewed = setOf(4)))
        assertEquals("2 set, 1 to review", step(derive(review), StepKind.Keyframes).text)
    }

    @Test fun previewStatesFollowTheProgress() {
        val p = project()
        fun preview(progress: EngineProgress?, left: Long? = null) = step(derive(p, progress, left = left), StepKind.Preview)
        assertEquals(StepState.Working, preview(null).state)
        val working = preview(EngineProgress(2, 4, 0))
        assertEquals(StepState.Working, working.state)
        assertEquals("2 of 6", working.text)
        assertEquals("2 of 6, about 6 min left", preview(EngineProgress(2, 4, 0), 360).text)
        assertEquals(StepState.Done, preview(EngineProgress(6, 0, 0)).state)
        val failed = preview(EngineProgress(3, 0, 2))
        assertEquals(StepState.NeedsAttention, failed.state)
        assertEquals("2 frames failed, 3 of 6 ready", failed.text)
        val gone = preview(EngineProgress(0, 0, 0, "rawtherapee is not installed"))
        assertEquals(StepState.NeedsAttention, gone.state)
        assertTrue("not installed" in gone.text)
    }

    @Test fun timeLeftIsRoundedToMinutesOrSaidAsUnderAMinute() {
        assertEquals("less than a minute left", SequenceSteps.timeLeft(20))
        assertEquals("about 1 min left", SequenceSteps.timeLeft(60))
        assertEquals("about 6 min left", SequenceSteps.timeLeft(350))
    }

    @Test fun deflickerStates() {
        fun deflicker(p: Project, controls: DeflickerControls = DeflickerControls()) = step(derive(p, controls = controls), StepKind.Deflicker)
        assertEquals(StepState.NotStarted, deflicker(project()).state)
        val running = deflicker(project(), DeflickerControls(progress = DeflickerProgress(pass = 2, stage = DeflickerStage.PASS)))
        assertEquals(StepState.Working, running.state)
        assertEquals("Pass 2 of at most 5", running.text)
        assertEquals("Measuring", deflicker(project(), DeflickerControls(progress = DeflickerProgress())).text)
        val converged = deflicker(project(EngineRecord(analysis = analysis(DeflickerState.CONVERGED))))
        assertEquals(StepState.Done to "Converged", converged.state to converged.text)
        val best = deflicker(project(EngineRecord(analysis = analysis(DeflickerState.BEST_EFFORT))))
        assertEquals(StepState.Done to "Best correction kept", best.state to best.text)
        val stale = deflicker(project(EngineRecord(analysis = analysis(DeflickerState.STALE))))
        assertEquals(StepState.NeedsAttention to "Out of date", stale.state to stale.text)
    }

    @Test fun exportStates() {
        val p = project(EngineRecord(keyframes = keyed(1)))
        fun export(record: RenderEntry?, run: ExportRun = ExportRun.Idle, project: Project = p) = step(derive(project, record = record, run = run), StepKind.Export)
        assertEquals(StepState.NotStarted to "Not exported", export(null).let { it.state to it.text })
        assertEquals(StepState.Done to "Exported", export(entry(p)).let { it.state to it.text })
        assertEquals(StepState.Done to "Only frames 2 to 4 exported", export(entry(p, 2, 4)).let { it.state to it.text })
        assertEquals(StepState.NeedsAttention to "Incomplete, frames 1 to 6", export(entry(p, complete = false)).let { it.state to it.text })
        assertEquals(StepState.NeedsAttention to "Edited since the last export", export(entry(p, fingerprint = "old")).let { it.state to it.text })
        assertEquals(StepState.Working to "3 of 6 frames", export(entry(p), running()).let { it.state to it.text })
        assertEquals(StepState.Working, export(null, ExportRun.Checking("check")).state)
        // A run of the other engine says nothing about this one.
        assertEquals(StepState.Done, export(entry(p), running(engine = "b")).state)
        assertEquals(StepState.Working, export(entry(p), running(engine = "a")).state)
    }

    @Test fun anEditAfterDeflickerAndExportChangesTheStepsAndUndoRestoresExport() {
        val source = Files.createTempDirectory("steps")
        val app = AppState(scope, saveFile = { _, _ -> })
        val start = project(EngineRecord(keyframes = keyed(1, 4)))
        app.open(source.resolve("project"), start)
        app.execute(EditCommand.ApplyDeflicker(DeflickerLayer(mapOf(1 to 0.1)), analysis(DeflickerState.CONVERGED)))
        val exported = entry(app.sequence.value!!.project)
        fun steps(progress: EngineProgress) = derive(app.sequence.value!!.project, progress, record = exported)

        val before = steps(EngineProgress(6, 0, 0))
        assertEquals(listOf(StepState.Done, StepState.Done, StepState.Done, StepState.Done), before.map { it.state })

        app.execute(EditCommand.AddKeyframe(exposure, 2, SettingValue.Numeric(1.0)))
        // The previews start again for the edited frames.
        val after = steps(EngineProgress(3, 3, 0))
        assertEquals(StepState.NeedsAttention, step(after, StepKind.Deflicker).state)
        assertEquals("Out of date", step(after, StepKind.Deflicker).text)
        assertEquals("Edited since the last export", step(after, StepKind.Export).text)
        assertEquals(StepState.Working, step(after, StepKind.Preview).state)

        app.undo()
        val undone = steps(EngineProgress(6, 0, 0))
        assertEquals("Exported", step(undone, StepKind.Export).text)
        assertEquals(StepState.Done, step(undone, StepKind.Export).state)
    }

    @Test fun eachEngineHasItsOwnSteps() {
        val two = Project(
            "/x", frames(), EngineRef("a", "1"),
            engines = mapOf(
                "a" to EngineRecord(keyframes = keyed(1)),
                "b" to EngineRecord(version = "2", keyframes = keyed(2, 3, 5), analysis = analysis(DeflickerState.BEST_EFFORT)),
            ),
        )
        val a = derive(two)
        val b = derive(checkNotNull(two.viewedThrough("b")))
        assertEquals("1 set", step(a, StepKind.Keyframes).text)
        assertEquals("3 set", step(b, StepKind.Keyframes).text)
        assertEquals(StepState.NotStarted, step(a, StepKind.Deflicker).state)
        assertEquals("Best correction kept", step(b, StepKind.Deflicker).text)
    }

    // ---- the estimate ----

    private fun estimate() = PreviewEstimate()

    @Test fun noEstimateWithTooLittleData() {
        val e = estimate()
        assertNull(e.secondsLeft(100, false))
        e.observe(0, 0, 100, false)
        e.observe(1000, 1, 99, false)
        e.observe(2000, 2, 98, false)
        // Two real renders over two seconds: not enough to say anything.
        assertNull(e.secondsLeft(98, false))
    }

    @Test fun estimatesFromTheRecentRate() {
        val e = estimate()
        e.observe(0, 0, 100, false)
        for (i in 1..10) e.observe(i * 1000L, i, 100 - i, false)
        // One frame a second, 90 left.
        assertEquals(90L, e.secondsLeft(90, false))
    }

    @Test fun aBurstOfCacheHitsDoesNotGiveASillyEstimate() {
        val e = estimate()
        e.observe(0, 0, 500, false)
        // 200 frames come from the cache within a few milliseconds.
        var ready = 0
        for (i in 1..20) { ready += 10; e.observe(i.toLong(), ready, 500 - ready, false) }
        assertNull(e.secondsLeft(300, false))
        // Real renders then arrive at one every two seconds.
        for (i in 1..8) { ready += 1; e.observe(20 + i * 2000L, ready, 500 - ready, false) }
        assertEquals(600L, e.secondsLeft(300, false))
    }

    @Test fun noEstimateWhileRenderingIsHeld() {
        val e = estimate()
        e.observe(0, 0, 100, false)
        for (i in 1..10) e.observe(i * 1000L, i, 100 - i, false)
        assertNotNull(e.secondsLeft(90, false))
        assertNull(e.secondsLeft(90, true))
        // Holding restarts the count: idle time does not slow it, and it takes a few renders to estimate again.
        e.observe(11_000, 10, 90, true)
        e.observe(60_000, 10, 90, false)
        e.observe(61_000, 11, 89, false)
        assertNull(e.secondsLeft(89, false))
    }

    @Test fun anEditThatDropsTheReadyCountStartsTheEstimateAgain() {
        val e = estimate()
        e.observe(0, 0, 100, false)
        for (i in 1..10) e.observe(i * 1000L, i, 100 - i, false)
        e.observe(11_000, 2, 98, false)
        assertNull(e.secondsLeft(98, false))
    }
}
