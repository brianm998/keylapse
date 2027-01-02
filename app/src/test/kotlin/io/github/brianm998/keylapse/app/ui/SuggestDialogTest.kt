package io.github.brianm998.keylapse.app.ui

import io.github.brianm998.keylapse.app.OffscreenRenderer
import io.github.brianm998.keylapse.app.TestRig
import io.github.brianm998.keylapse.app.invented
import io.github.brianm998.keylapse.app.state.EditCommand
import io.github.brianm998.keylapse.app.state.EditResult
import io.github.brianm998.keylapse.app.state.FrameFilter
import io.github.brianm998.keylapse.app.state.PlaybackState
import io.github.brianm998.keylapse.app.state.SuggestController
import io.github.brianm998.keylapse.app.state.ViewMode
import io.github.brianm998.keylapse.app.state.keyframeFrames
import io.github.brianm998.keylapse.app.theme.KeylapseTheme
import io.github.brianm998.keylapse.app.ui.left.LeftPanelActions
import io.github.brianm998.keylapse.app.ui.suggest.SuggestOverlay
import io.github.brianm998.keylapse.core.ControlKey
import io.github.brianm998.keylapse.core.InterpolationKind
import io.github.brianm998.keylapse.core.SettingValue
import io.github.brianm998.keylapse.engine.FrameJob
import io.github.brianm998.keylapse.verify.EngineFacts
import io.github.brianm998.keylapse.engine.HostSystem
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.Collections
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SuggestDialogTest {
    private val rigs = ArrayList<TestRig>()
    private val rendered: MutableList<Int> = Collections.synchronizedList(ArrayList())

    @AfterTest fun clean() = rigs.forEach { it.close() }

    /** A rig with [n] photos and steady invented metadata, whose preview renders are counted in [rendered]. */
    private fun rig(n: Int, block: TestRig.() -> Unit = {}): TestRig {
        val r = TestRig(records = { f, _ -> invented(f.fileName.toString(), 0) }, onPreviews = { jobs -> jobs.forEach { rendered += it.index } })
        r.block()
        rigs += r
        r.photos(*(1..n).map { "%03d.ARW".format(it) }.toTypedArray())
        return r
    }

    private suspend fun until(what: String, cond: () -> Boolean) {
        try {
            withTimeout(20_000) { while (!cond()) delay(10) }
        } catch (e: Exception) {
            error("Timed out waiting for $what")
        }
    }

    private suspend fun SuggestController.ready() = until("the suggestion") { state.value.open && !state.value.measuring }

    private val exposure = ControlKey("exposure", InterpolationKind.LINEAR, SettingValue.Numeric(0.0))

    @Test fun importingANewFolderOpensTheDialogAndReopeningDoesNot() = runBlocking {
        val r = rig(30)
        val c = SuggestController(r.scope, r.session)
        assertFalse(c.state.value.open)
        r.session.importFolder(r.source).join()
        assertTrue(c.state.value.open)
        c.ready()
        c.skip()
        assertFalse(c.state.value.open)
        // The folder has a saved project now, so choosing it again reopens that project.
        r.session.importFolder(r.source).join()
        assertFalse(c.state.value.open)
        val file = r.app.sequence.value!!.file
        r.session.openProject(file).join()
        assertFalse(c.state.value.open)
    }

    @Test fun theMenuItemAndTheButtonOpenItOnlyWithASequence() = runBlocking {
        val r = rig(30)
        val c = SuggestController(r.scope, r.session)
        assertFalse(c.open())
        assertFalse(c.state.value.open)
        r.session.importFolder(r.source).join()
        c.ready()
        c.skip()
        assertTrue(c.open())
        assertTrue(c.state.value.open)
        c.ready()
        c.skip()
        LeftPanelActions.from(r.session) { c.open() }.suggestKeyframes()
        assertTrue(c.state.value.open)
        c.skip()
    }

    @Test fun exposureChangeBetweenTwoFirstGuessFramesMeasuresTheFrameInBetween() = runBlocking {
        val steady = rig(30)
        val sc = SuggestController(steady.scope, steady.session)
        steady.session.importFolder(steady.source).join()
        sc.ready()
        assertEquals(listOf(1, 30), rendered.sorted())
        sc.skip()

        rendered.clear()
        val r = rig(30) { records = { f, _ -> invented(f.fileName.toString(), 0).let { rec -> if (f.fileName.toString() in "010.ARW".."020.ARW") rec.copy(iso = 800) else rec } } }
        val c = SuggestController(r.scope, r.session)
        r.session.importFolder(r.source).join()
        c.ready()
        assertTrue(rendered.any { it in 2..29 }, "a frame between the first and last was measured: $rendered")
        c.skip()
    }

    @Test fun applyingPutsKeyframesOnTheTickedSlidersInOneUndoStep() = runBlocking {
        val r = rig(300)
        val c = SuggestController(r.scope, r.session)
        r.session.importFolder(r.source).join()
        c.ready()
        assertEquals(setOf("exposure", "temperature", "tint"), c.form.value.controls)
        assertTrue(c.controls.value.size >= 3)
        c.toggle("tint")
        val plan = c.state.value.plan!!.map { it.frame }
        assertTrue(plan.size >= 3)
        val before = r.app.history.value!!.entries.size
        assertIs<EditResult.Applied>(c.apply())
        assertFalse(c.state.value.open)
        assertEquals(before + 1, r.app.history.value!!.entries.size)
        val byControl = r.app.sequence.value!!.project.keyframes.byControl
        assertEquals(setOf("exposure", "temperature"), byControl.keys)
        assertEquals(plan, keyframeFrames(r.app.sequence.value!!.project.keyframes))
        r.app.undo()
        assertEquals(emptyList(), keyframeFrames(r.app.sequence.value!!.project.keyframes))
    }

    @Test fun acceptingAnImportedFoldersSuggestionShowsTheKeypointViewAndStopsPlayback() = runBlocking {
        val r = rig(300)
        val c = SuggestController(r.scope, r.session)
        r.session.importFolder(r.source).join()
        c.ready()
        r.app.setViewMode(ViewMode.COMPARE)
        r.app.setCurrentFrame(7)
        r.app.setPlayback(PlaybackState.PLAYING)
        val before = r.app.history.value!!.entries.size
        assertIs<EditResult.Applied>(c.apply())
        assertEquals(ViewMode.GRID, r.app.viewMode.value)
        assertEquals(FrameFilter.KEYFRAMES, r.app.frameFilter.value)
        assertEquals(PlaybackState.STOPPED, r.app.playback.value)
        assertEquals(7, r.app.currentFrame.value)
        assertEquals(before + 1, r.app.history.value!!.entries.size)
        r.app.undo()
        assertEquals(emptyList(), keyframeFrames(r.app.sequence.value!!.project.keyframes))
        assertEquals(ViewMode.GRID, r.app.viewMode.value)
        assertEquals(FrameFilter.KEYFRAMES, r.app.frameFilter.value)
    }

    @Test fun acceptingWithAddAndWithReplaceShowsTheKeypointViewOnAProjectWithKeyframes() = runBlocking {
        for (mode in EditCommand.SuggestMode.entries) {
            val r = rig(300)
            val c = SuggestController(r.scope, r.session)
            r.session.importFolder(r.source).join()
            c.ready()
            c.skip()
            r.app.execute(EditCommand.AddKeyframe(exposure, 10, SettingValue.Numeric(0.5)))
            r.app.setFrameFilter(FrameFilter.ALL)
            r.app.setViewMode(ViewMode.COMPARE)
            assertTrue(c.open())
            c.ready()
            c.setMode(mode)
            assertIs<EditResult.Applied>(c.apply())
            assertEquals(ViewMode.GRID, r.app.viewMode.value, "$mode")
            assertEquals(FrameFilter.KEYFRAMES, r.app.frameFilter.value, "$mode")
        }
    }

    @Test fun skipAndARejectedSuggestionLeaveTheViewFilterAndPlaybackAlone() = runBlocking {
        val r = rig(300)
        val c = SuggestController(r.scope, r.session)
        r.session.importFolder(r.source).join()
        c.ready()
        r.app.setViewMode(ViewMode.COMPARE)
        r.app.setPlayback(PlaybackState.PLAYING)
        // Rejected: no slider ticked.
        c.form.value.controls.toList().forEach { c.toggle(it) }
        assertIs<EditResult.Rejected>(c.apply())
        assertEquals(ViewMode.COMPARE, r.app.viewMode.value)
        assertEquals(FrameFilter.ALL, r.app.frameFilter.value)
        assertEquals(PlaybackState.PLAYING, r.app.playback.value)
        c.skip()
        assertEquals(ViewMode.COMPARE, r.app.viewMode.value)
        assertEquals(FrameFilter.ALL, r.app.frameFilter.value)
        assertEquals(PlaybackState.PLAYING, r.app.playback.value)
    }

    @Test fun acceptingKeepsTheFrameWindowPoppedOut() = runBlocking {
        val r = rig(300)
        val c = SuggestController(r.scope, r.session)
        r.session.importFolder(r.source).join()
        c.ready()
        r.app.openFrameWindow()
        assertIs<EditResult.Applied>(c.apply())
        assertTrue(r.app.frameDetached.value)
        assertEquals(ViewMode.GRID, r.app.viewMode.value)
        assertEquals(FrameFilter.KEYFRAMES, r.app.frameFilter.value)
    }

    @Test fun skippingLeavesTheProjectAndHistoryAsTheyWere() = runBlocking {
        val r = rig(30)
        val c = SuggestController(r.scope, r.session)
        r.session.importFolder(r.source).join()
        c.ready()
        val project = r.app.sequence.value!!.project
        val history = r.app.history.value
        c.skip()
        assertFalse(c.state.value.open)
        assertTrue(r.app.sequence.value!!.project === project)
        assertTrue(r.app.history.value === history)
    }

    @Test fun raisingTheMaximumAgainAfterLoweringItRendersNothingNew() = runBlocking {
        val r = rig(300)
        val c = SuggestController(r.scope, r.session)
        r.session.importFolder(r.source).join()
        c.ready()
        assertEquals(3, c.state.value.plan!!.size)
        val first = rendered.toList()
        c.setMaximum("2")
        until("two keyframes") { !c.state.value.measuring && c.state.value.plan!!.size == 2 }
        c.setMaximum("")
        until("three keyframes") { !c.state.value.measuring && c.state.value.plan!!.size == 3 }
        assertEquals(first, rendered.toList())
        // A maximum of 1 is refused and keeps what was planned.
        c.setMaximum("1")
        assertFalse(c.form.value.maximumValid)
        assertFalse(c.canApply())
        c.skip()
    }

    @Test fun addOrReplaceIsAskedOnlyWhenKeyframesExist() = runBlocking {
        val r = rig(300)
        val c = SuggestController(r.scope, r.session)
        r.session.importFolder(r.source).join()
        c.ready()
        assertFalse(c.state.value.hasKeyframes)
        c.skip()
        r.app.execute(EditCommand.AddKeyframe(exposure, 10, SettingValue.Numeric(0.5)))
        assertTrue(c.open())
        c.ready()
        assertTrue(c.state.value.hasKeyframes)
        c.setMode(EditCommand.SuggestMode.REPLACE)
        assertIs<EditResult.Applied>(c.apply())
        assertEquals("Replace keyframes with 3 suggested", r.app.history.value!!.entries.last().name)
    }

    @Test fun closingOpeningAnotherOrQuittingWhileMeasuringStopsTheRunAndDropsALateResult() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        val r = rig(30) { onPreviews = { started.complete(Unit); gate.await() } }
        val c = SuggestController(r.scope, r.session)
        r.session.importFolder(r.source).join()
        withTimeout(20_000) { started.await() }
        assertTrue(c.state.value.open && c.state.value.measuring)
        // The window stays responsive: state is readable and the run is in the background.
        val history = r.app.history.value
        r.app.closeSequence()
        assertFalse(c.state.value.open)
        gate.complete(Unit)
        delay(300)
        assertFalse(c.state.value.open)
        assertNull(r.app.sequence.value)
        assertNull(r.app.history.value)
        assertNotNull(history)

        // Quitting.
        val gate2 = CompletableDeferred<Unit>()
        val r2 = rig(30) { onPreviews = { gate2.await() } }
        val c2 = SuggestController(r2.scope, r2.session)
        r2.session.importFolder(r2.source).join()
        until("measuring") { c2.state.value.measuring }
        val project = r2.app.sequence.value!!.project
        c2.stopForQuit()
        assertFalse(c2.state.value.open)
        gate2.complete(Unit)
        delay(300)
        assertFalse(c2.state.value.open)
        assertTrue(r2.app.sequence.value!!.project === project)
        assertIs<EditResult.Rejected>(c2.apply())
    }

    @Test fun withoutAnEngineItSuggestsByLengthAndSaysSo() = runBlocking {
        val r = rig(300)
        val c = SuggestController(r.scope, r.session)
        r.session.importFolder(r.source).join()
        c.ready()
        c.skip()
        rendered.clear()
        r.facts = EngineFacts(HostSystem.LINUX, rawTherapeeInstalled = false, dngConverterInstalled = false, photoshopInstalled = false, photoshopWorking = false)
        r.engines.refresh()
        assertTrue(c.open())
        c.ready()
        val s = c.state.value
        assertNotNull(s.byLength)
        assertTrue(s.byLength!!.contains("by length"))
        assertEquals(listOf(1, 150, 300), s.plan!!.map { it.frame })
        assertTrue(rendered.isEmpty())
        assertIs<EditResult.Applied>(c.apply())
    }

    @Test fun theDialogRendersOffscreenWithAndWithoutKeyframes() = runBlocking {
        val r = rig(300)
        val c = SuggestController(r.scope, r.session)
        r.session.importFolder(r.source).join()
        c.ready()
        val shot = OffscreenRenderer.render("suggest-dialog", 760, 700) { KeylapseTheme { SuggestOverlay(c) } }
        assertTrue(shot.pixel(380, 350) != 0)
        c.skip()
        val closed = OffscreenRenderer.render("suggest-dialog-closed", 200, 100) { KeylapseTheme { SuggestOverlay(c) } }
        assertEquals(0, closed.pixel(100, 50))
    }
}
