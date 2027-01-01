package io.github.brianm998.keylapse.app.ui

import androidx.compose.ui.graphics.toArgb
import io.github.brianm998.keylapse.app.OffscreenRenderer
import io.github.brianm998.keylapse.app.TestRig
import io.github.brianm998.keylapse.app.ToolProblem
import io.github.brianm998.keylapse.app.state.EditCommand
import io.github.brianm998.keylapse.app.state.RecentProjects
import io.github.brianm998.keylapse.app.theme.KeylapseColors
import io.github.brianm998.keylapse.app.ui.left.LeftPanelActions
import io.github.brianm998.keylapse.app.ui.left.LeftPanelModel
import io.github.brianm998.keylapse.app.state.StepKind
import io.github.brianm998.keylapse.app.theme.KeylapseTheme
import io.github.brianm998.keylapse.app.thumbs.EngineProgress
import io.github.brianm998.keylapse.app.ui.left.StepsFeed
import io.github.brianm998.keylapse.app.ui.left.LeftPanel
import io.github.brianm998.keylapse.app.ui.left.openStep
import io.github.brianm998.keylapse.app.ui.left.reveal
import io.github.brianm998.keylapse.app.ui.shell.Area
import io.github.brianm998.keylapse.app.ui.shell.Group
import io.github.brianm998.keylapse.app.ui.shell.PanelLayout
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import kotlin.test.assertFalse
import io.github.brianm998.keylapse.app.ui.shell.ShellContext
import io.github.brianm998.keylapse.app.ui.shell.Workspace
import io.github.brianm998.keylapse.app.ui.start.DropAction
import io.github.brianm998.keylapse.app.ui.start.FolderChooser
import io.github.brianm998.keylapse.core.ControlKey
import io.github.brianm998.keylapse.core.InterpolationKind
import io.github.brianm998.keylapse.core.SettingValue
import io.github.brianm998.keylapse.engine.ControlSpec
import io.github.brianm998.keylapse.engine.SharedControl
import io.github.brianm998.keylapse.project.EngineRef
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
class LeftPanelTest {
    private val rigs = ArrayList<TestRig>()

    @AfterTest fun clean() = rigs.forEach { it.close() }

    private fun opened(): TestRig = runBlocking {
        val r = TestRig()
        rigs += r
        r.photos("a.ARW", "b.ARW", "c.ARW", "d.ARW")
        r.session.importFolder(r.source).join()
        r
    }

    private fun model(r: TestRig) = LeftPanelModel.build(
        r.app.sequence.value, r.session.details.value, r.session.sourceReport.value,
        r.engines.status.value, r.app.history.value, r.app.currentFrame.value,
    )

    private val exposure = ControlKey("exposure", InterpolationKind.LINEAR, SettingValue.Numeric(0.0))

    @Test fun showsSequenceDetailsEngineKeyframesHistoryAndMetadata() {
        val r = opened()
        r.app.execute(EditCommand.AddKeyframe(exposure, 2, SettingValue.Numeric(1.0)))
        r.app.execute(EditCommand.AddKeyframe(exposure, 4, SettingValue.Numeric(-1.0)))
        r.app.chooseFrame(2)
        val m = model(r)
        val rows = m.sequence.toMap()
        assertEquals("4", rows["Frames"])
        assertEquals("Acme Cam One", rows["Camera"])
        assertEquals("6000x4000", rows["Size"])
        assertEquals("2024-05-01 20:00:00", rows["First frame"])
        assertEquals("60 s", rows["Interval"])
        assertEquals("rawtherapee", m.engine.installed!!.id)
        assertEquals(listOf(2, 4), m.keyframes.map { it.frame })
        assertEquals(listOf(true, false), m.keyframes.map { it.isCurrent })
        assertEquals(listOf("Open", "Add exposure keyframe at frame 2", "Add exposure keyframe at frame 4"), m.history.map { it.label })
        assertTrue(m.history.last().isCurrent)
        assertEquals(listOf("File", "Captured", "ISO", "Shutter", "Aperture"), m.metadata.map { it.first })
        val meta = m.metadata.toMap()
        assertEquals("b.ARW", meta["File"])
        assertEquals("1/100 s", meta["Shutter"])
        assertEquals("f/2.8", meta["Aperture"])
        assertEquals("200", meta["ISO"])
    }

    @Test fun theKeyframeListMarksFramesToReviewWithACountAndClearsThemWithTheAction() {
        val r = opened()
        r.app.execute(EditCommand.AddKeyframe(exposure, 2, SettingValue.Numeric(1.0)))
        r.app.execute(EditCommand.AddKeyframe(exposure, 4, SettingValue.Numeric(-1.0)))
        // A project that never switched engine shows no marks and no count.
        assertNull(model(r).reviewSummary)
        assertEquals(listOf(false, false), model(r).keyframes.map { it.unreviewed })
        val spec = { id: String -> ControlSpec(id, SharedControl.EXPOSURE, "Exposure", -2.0, 2.0, 0.0, 0.01, InterpolationKind.LINEAR) }
        r.app.execute(EditCommand.RecreateKeyframes(EngineRef("adobe", "1"), listOf(spec("exposure")), listOf(spec("exposure"))))
        assertEquals("2 of 2 to review", model(r).reviewSummary)
        r.app.execute(EditCommand.ChangeKeyframe("exposure", 2, SettingValue.Numeric(0.5)))
        assertEquals("1 of 2 to review", model(r).reviewSummary)
        assertEquals(listOf(false, true), model(r).keyframes.map { it.unreviewed })
        LeftPanelActions.from(r.session).markAllReviewed()
        assertNull(model(r).reviewSummary)
    }

    @Test fun clickingAKeyframeGoesToItsFrameAndClickingHistoryGoesToThatState() {
        val r = opened()
        r.app.execute(EditCommand.AddKeyframe(exposure, 2, SettingValue.Numeric(1.0)))
        r.app.execute(EditCommand.AddKeyframe(exposure, 4, SettingValue.Numeric(-1.0)))
        val actions = LeftPanelActions.from(r.session)
        actions.chooseFrame(model(r).keyframes.last().frame)
        assertEquals(4, r.app.currentFrame.value)
        assertEquals(setOf(4), r.app.selection.value.frames)
        actions.jumpToHistory(1)
        assertEquals(1, r.app.history.value!!.position)
        assertEquals(listOf(2), model(r).keyframes.map { it.frame })
        assertEquals(listOf(false, false, true), model(r).history.map { it.isUndone })
    }

    @Test fun theMetadataFollowsTheCurrentFrame() {
        val r = opened()
        r.app.chooseFrame(3)
        assertEquals("c.ARW", model(r).metadata.toMap()["File"])
    }

    @Test fun anEmptyModelSaysNothingIsOpen() {
        val r = TestRig().also { rigs += it }
        val m = model(r)
        assertEquals(false, m.hasSequence)
        assertTrue(m.keyframes.isEmpty() && m.history.isEmpty() && m.metadata.isEmpty())
    }

    @Test fun thePanelRendersOffscreenWithAnOpenSequenceAndItsGroups() {
        val r = opened()
        val chooser = FolderChooser { error("a test must never open a folder dialog") }
        val empty = OffscreenRenderer.render("left-empty", 1000, 700) { Workspace(layout = PanelLayout()) }
        val shell = ShellContext(r.session, chooser, r.wiring.toolProblems)
        val full = OffscreenRenderer.render("left-open", 1000, 700) { Workspace(shell = shell) }
        assertTrue(Files.size(full.file) > 0)
        // The group headings and rows draw something over the plain panel colour that the empty panel leaves.
        val differing = (60 until 600 step 3).count { y -> (8 until 240 step 3).any { x -> full.pixel(x, y) != KeylapseColors.Panel.toArgb() } }
        val emptyDiffering = (60 until 600 step 3).count { y -> (8 until 240 step 3).any { x -> empty.pixel(x, y) != KeylapseColors.Panel.toArgb() } }
        assertNotEquals(emptyDiffering, differing)
    }

    @Test fun theStartScreenRendersOffscreenWithMissingToolsExplained() {
        val r = TestRig().also { rigs += it }
        val shell = ShellContext(r.session, FolderChooser { null }, listOf(ToolProblem("ExifTool", "ExifTool was not found.", "brew install exiftool")))
        val result = OffscreenRenderer.render("start-screen", 1000, 700) { Workspace(shell = shell) }
        assertTrue(Files.size(result.file) > 0)
        // The middle of the window is the canvas colour with text over it.
        val text = (60 until 400).sumOf { y -> (260 until 760).count { x -> result.pixel(x, y) != KeylapseColors.Canvas.toArgb() } }
        assertTrue(text > 200, "the start screen should draw its text and button, drew $text pixels")
    }

    @Test fun dropsAreTurnedIntoActionsAndNeverNeedTheWindow() {
        // Absolute includes a drive letter on Windows.
        val folder = Path.of("/photos/night").toAbsolutePath()
        assertEquals(DropAction.ImportFolder(folder), DropAction.of(listOf(folder)) { true })
        val project = Path.of("/work/x/sequence.keylapse.json")
        assertEquals(DropAction.OpenProject(project), DropAction.of(listOf(project)) { false })
        assertEquals(DropAction.ImportFolder(folder), DropAction.of(listOf(folder.resolve("a.ARW"))) { false })
        assertTrue(DropAction.of(listOf(folder, folder)) { true } is DropAction.Refuse)
        assertTrue(DropAction.of(emptyList()) { true } is DropAction.Refuse)
        // A card, its DCIM folder (any case) and a folder inside it go to the card import.
        val card = Path.of("/Volumes/EOS")
        assertEquals(DropAction.ImportCard(card), DropAction.of(listOf(card), { true }) { true })
        val dcim = Path.of("/copy/dcim")
        assertEquals(DropAction.ImportCard(dcim), DropAction.of(listOf(dcim), { false }) { true })
        val inside = Path.of("/copy/DCIM/100CANON")
        assertEquals(DropAction.ImportCard(inside), DropAction.of(listOf(inside), { false }) { true })
        assertEquals(DropAction.ImportFolder(folder), DropAction.of(listOf(folder), { false }) { true })
    }

    @Test fun recentProjectsKeepTheNewestFirstOnceAndSkipGoneFiles() {
        val dir = kotlin.io.path.createTempDirectory("keylapse-recent")
        try {
            val a = Files.writeString(dir.resolve("a.json"), "{}")
            val b = Files.writeString(dir.resolve("b.json"), "{}")
            val recents = RecentProjects(dir.resolve("recent.txt"), limit = 2)
            recents.add(a, "A")
            recents.add(b, "B")
            assertEquals(listOf(a, b), recents.add(a, "A").map { it.file })
            recents.add(b, "B")
            assertEquals(listOf("B", "A"), RecentProjects(dir.resolve("recent.txt")).list().map { it.label })
            Files.delete(a)
            assertEquals(listOf("B"), recents.list().map { it.label })
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    // ---- the Steps group ----

    @Test fun theStepsGroupDrawsOnlyWithASequenceAndFollowsTheFeed() {
        val r = opened()
        r.app.execute(EditCommand.AddKeyframe(exposure, 2, SettingValue.Numeric(1.0)))
        val progress = kotlinx.coroutines.flow.MutableStateFlow(mapOf("rawtherapee" to EngineProgress(1, 3, 0)))
        val feed = StepsFeed(progress = progress)
        fun draw(name: String, model: LeftPanelModel?, steps: StepsFeed?, layout: PanelLayout = PanelLayout()) =
            OffscreenRenderer.render(name, 300, 700) { KeylapseTheme { LeftPanel(280.dp, layout, {}, model, LeftPanelActions(), steps = steps) } }
        fun differs(a: OffscreenRenderer.Result, b: OffscreenRenderer.Result) =
            (0 until 400 step 2).any { y -> (0 until 280 step 2).any { x -> a.pixel(x, y) != b.pixel(x, y) } }
        val without = draw("steps-none", model(r), null)
        val with = draw("steps-shown", model(r), feed)
        val folded = draw("steps-folded", model(r), feed, PanelLayout().toggle(Group.Steps))
        assertTrue(differs(with, without), "the group should draw its heading and four rows")
        assertTrue(differs(with, folded), "a folded group draws only its heading")
        assertTrue(differs(folded, without), "a folded group still has its heading")
        assertFalse(differs(draw("steps-no-sequence", null, feed), draw("steps-no-sequence-without", null, null)), "no sequence, no Steps group")
    }

    @Test fun clickingAStepDoesWhatItSaysAndOpensWhatIsClosed() {
        val calls = ArrayList<String>()
        val actions = LeftPanelActions(showFrameView = { calls += "frame" }, openExport = { calls += "export" })
        val closed = PanelLayout().toggle(Group.Keyframes).toggle(Group.Deflicker).toggle(Area.RIGHT)
        var layout = closed
        fun click(kind: StepKind) = openStep(kind, layout, { layout = it }, actions)

        click(StepKind.Keyframes)
        assertFalse(Group.Keyframes in layout.collapsed)
        assertTrue(Group.Deflicker in layout.collapsed && Area.RIGHT in layout.hidden)
        click(StepKind.Deflicker)
        assertFalse(Group.Deflicker in layout.collapsed)
        assertFalse(Area.RIGHT in layout.hidden)
        assertEquals(emptyList(), calls)
        click(StepKind.Preview)
        click(StepKind.Export)
        assertEquals(listOf("frame", "export"), calls)
        // Steps are never gates: a click on a later step does not need an earlier one.
        val fresh = PanelLayout()
        assertEquals(fresh, fresh.reveal(StepKind.Export))
        assertEquals(fresh, fresh.reveal(StepKind.Preview))
    }

    @Test fun aClickOnTheRowsOfTheGroupReachesTheActions() {
        val r = opened()
        val calls = ArrayList<String>()
        val actions = LeftPanelActions(showFrameView = { calls += "frame" }, openExport = { calls += "export" })
        var layout by mutableStateOf(PanelLayout().toggle(Group.Keyframes).toggle(Group.Deflicker).toggle(Area.RIGHT))
        val model = model(r)
        val scene = ImageComposeScene(300, 700, Density(1f)) {
            KeylapseTheme { LeftPanel(280.dp, layout, { layout = it }, model, actions, steps = StepsFeed()) }
        }
        try {
            scene.render().close()
            // The four rows lie under the heading at the top, one every 30 pixels.
            for (y in listOf(66, 96, 126, 156)) {
                scene.sendPointerEvent(PointerEventType.Press, Offset(60f, y.toFloat()))
                scene.sendPointerEvent(PointerEventType.Release, Offset(60f, y.toFloat()))
                scene.render().close()
            }
        } finally {
            scene.close()
        }
        assertTrue("frame" in calls && "export" in calls, "Preview and Export rows should be clickable, got $calls")
        assertFalse(Group.Keyframes in layout.collapsed)
        assertFalse(Group.Deflicker in layout.collapsed)
        assertFalse(Area.RIGHT in layout.hidden)
    }
}
