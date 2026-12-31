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
import io.github.brianm998.keylapse.app.ui.shell.PanelLayout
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
}
