package io.github.brianm998.keylapse.app

import io.github.brianm998.keylapse.app.state.BitDepth
import io.github.brianm998.keylapse.app.state.EditCommand
import io.github.brianm998.keylapse.app.state.EditResult
import io.github.brianm998.keylapse.app.state.ImportState
import io.github.brianm998.keylapse.app.state.IssueText
import io.github.brianm998.keylapse.app.state.SwitchOutcome
import io.github.brianm998.keylapse.app.state.OpenSequence
import io.github.brianm998.keylapse.core.ControlKey
import io.github.brianm998.keylapse.core.InterpolationKind
import io.github.brianm998.keylapse.core.SettingValue
import io.github.brianm998.keylapse.engine.FakeEngine
import io.github.brianm998.keylapse.engine.HostSystem
import io.github.brianm998.keylapse.metadata.ExifRecord
import io.github.brianm998.keylapse.metadata.IssueKind
import io.github.brianm998.keylapse.project.ProjectFile
import io.github.brianm998.keylapse.verify.EngineFacts
import io.github.brianm998.keylapse.verify.EngineKind
import io.github.brianm998.keylapse.app.thumbs.runPreviews
import io.github.brianm998.keylapse.app.thumbs.ThumbnailCache
import io.github.brianm998.keylapse.project.PreviewSettings
import io.github.brianm998.keylapse.render.preview.PreviewStatus
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SessionTest {
    private val rigs = ArrayList<TestRig>()
    private fun rig(block: TestRig.() -> Unit = {}) = TestRig().apply(block).also { rigs += it }

    /** A rig whose status writes finish on the calling thread, for tests that read, move or delete the status file. */
    private fun statusRig(block: TestRig.() -> Unit = {}) = TestRig(synchronousStatus = true).apply(block).also { rigs += it }
    @AfterTest fun clean() = rigs.forEach { it.close() }

    @Test fun importedSequenceRendersIntoTheWorkingCache() = runBlocking {
        val r = rig { photos("a.ARW", "b.ARW") }
        val before = r.sourceSnapshot()
        r.session.importFolder(r.source).join()
        val opened = assertNotNull(r.app.sequence.value)
        r.app.open(opened.file, opened.project.copy(preview = PreviewSettings(640, 480)))
        val sequence = assertNotNull(r.app.sequence.value)
        val ready = kotlinx.coroutines.CompletableDeferred<io.github.brianm998.keylapse.render.preview.PreviewQueue>()
        val worker = launch {
            r.session.runPreviews(sequence) { previews ->
                launch { ready.complete(previews.active.filterNotNull().first().normal) }
            }
        }
        try {
            withTimeout(60_000) {
                val queue = ready.await()
                val status = queue.status(2).first { it is PreviewStatus.Ready || it is PreviewStatus.Failed }
                val jpeg = assertIs<PreviewStatus.Ready>(status).file
                assertTrue(jpeg.startsWith(r.wiring.workBase))
                assertEquals(320, ThumbnailCache().load(jpeg)?.width)
            }
        } finally {
            worker.cancelAndJoin()
        }
        assertEquals(before, r.sourceSnapshot())
    }

    @Test fun importsAFolderAndOpensTheSequenceWithItsEngine() = runBlocking {
        val r = rig { photos("b.ARW", "a.ARW", "c.ARW") }
        val before = r.sourceSnapshot()
        r.session.importFolder(r.source).join()
        assertEquals(ImportState.Finished(3), r.session.importState.value)
        val seq = assertNotNull(r.app.sequence.value)
        assertEquals(3, seq.frameCount)
        assertEquals("rawtherapee", seq.project.engine.id)
        assertEquals("1.0", seq.project.engine.version)
        assertTrue(Files.isRegularFile(seq.file), "the project is saved in the projects folder")
        assertTrue(seq.file.startsWith(r.wiring.projectBase), "and not in the source folder or the cache")
        val saved = ProjectFile.load(seq.file)
        assertEquals(seq.project.frames, saved.frames)
        assertEquals(seq.project.engine, saved.engine)
        assertEquals(before, r.sourceSnapshot(), "the source folder is untouched")
        assertEquals(listOf(seq.file), r.session.recent.value.map { it.file })
    }

    @Test fun mixedCamerasSizesAndUnreadableFilesAreListedAndDoNotBlockTheRest() = runBlocking {
        val r = rig {
            photos("a.ARW", "b.ARW", "c.ARW", "d.ARW", "e.ARW")
            records = { f, i ->
                when (f.fileName.toString()) {
                    "b.ARW" -> invented("b.ARW", i, camera = "Two")
                    "c.ARW" -> invented("c.ARW", i, width = 4000, height = 3000)
                    "d.ARW" -> ExifRecord("d.ARW", error = "File format error")
                    else -> invented(f.fileName.toString(), i)
                }
            }
        }
        r.session.importFolder(r.source).join()
        assertEquals(4, r.app.sequence.value!!.frameCount, "the unreadable file is left out, the rest opens")
        val issues = r.session.details.value!!.issues
        assertEquals(setOf(IssueKind.UNREADABLE, IssueKind.MIXED_CAMERA, IssueKind.MIXED_SIZE), issues.map { it.kind }.toSet())
        val text = IssueText.explain(issues).joinToString("\n") { it.title + "\n" + it.lines.joinToString("\n") }
        assertTrue("1 file could not be read and is left out" in text, text)
        assertTrue("d.ARW: File format error" in text, text)
        assertTrue("different camera" in text && "different picture size" in text, text)
    }

    @Test fun progressIsReportedPerBatch() = runBlocking {
        val seen = ArrayList<ImportState>()
        lateinit var batched: TestRig
        batched = TestRig(batchSize = 2, onRead = { seen += batched.session.importState.value })
        rigs += batched
        batched.photos("a.ARW", "b.ARW", "c.ARW", "d.ARW", "e.ARW")
        batched.session.importFolder(batched.source).join()
        assertEquals(listOf(2, 2, 1), batched.reads)
        assertEquals(listOf(0, 2, 4), seen.map { (it as ImportState.Running).done })
        assertTrue(batched.session.importState.value is ImportState.Finished)
        assertEquals(1f, ImportState.Running("x", 5, 5).fraction)
        assertEquals(0.4f, ImportState.Running("x", 2, 5).fraction)
    }

    @Test fun cancellingStopsTheImportAndLeavesNothingOpen() = runBlocking {
        val r = rig { photos("a.ARW", "b.ARW") }
        r.onRead = { awaitCancellation() }
        val before = r.sourceSnapshot()
        val job = r.session.importFolder(r.source)
        assertTrue(r.session.importState.value is ImportState.Running)
        assertTrue(r.session.isBusy)
        r.session.cancel()
        job.join()
        assertEquals(ImportState.Cancelled, r.session.importState.value)
        assertNull(r.app.sequence.value)
        assertEquals(before, r.sourceSnapshot())
    }

    @Test fun anEmptyFolderAndAMissingEngineAreExplained() = runBlocking {
        val r = rig()
        r.session.importFolder(r.source).join()
        val empty = assertIs<ImportState.Failed>(r.session.importState.value)
        assertTrue("No raw photos were found" in empty.message, empty.message)
        r.photos("a.ARW")
        r.facts = EngineFacts(HostSystem.LINUX, rawTherapeeInstalled = false, dngConverterInstalled = false, photoshopInstalled = false, photoshopWorking = false)
        r.session.importFolder(r.source).join()
        val none = assertIs<ImportState.Failed>(r.session.importState.value)
        assertTrue("No engine is available" in none.message && "where to get them" in none.message, none.message)
        assertNull(r.app.sequence.value)
        assertEquals("RawTherapee", r.wiring.toolProblems.single().tool)
    }

    private fun TestRig.brighten(value: Double) =
        assertEquals(EditResult.Applied, app.execute(EditCommand.AddKeyframe(ControlKey(FakeEngine.EXPOSURE_KEY, InterpolationKind.LINEAR, SettingValue.Numeric(0.0)), 1, SettingValue.Numeric(value))))

    /** Layers have no equality of their own, so projects are compared as they are saved. */
    private fun assertSame(expected: OpenSequence, actual: OpenSequence?) {
        assertEquals(expected.file, assertNotNull(actual).file)
        assertEquals(ProjectFile.encode(expected.project), ProjectFile.encode(actual.project))
    }

    @Test fun openingTheSameFolderAgainRestoresTheEdits() = runBlocking {
        val r = rig { photos("a.ARW", "b.ARW") }
        r.session.importFolder(r.source).join()
        r.brighten(1.5)
        val edited = r.app.sequence.value!!
        r.app.closeSequence()
        r.photos("c.ARW")
        r.wiring.workBase.toFile().deleteRecursively()
        r.session.importFolder(r.source).join()
        assertEquals(ImportState.Finished(2), r.session.importState.value)
        assertSame(edited, r.app.sequence.value)
        assertSame(edited, OpenSequence(edited.file, ProjectFile.load(edited.file)))
        assertEquals(listOf("c.ARW"), r.session.sourceReport.value!!.added)
    }

    @Test fun openingTheOpenFolderAgainKeepsEditsNotYetSaved() = runBlocking {
        val r = rig { photos("a.ARW") }
        r.session.importFolder(r.source).join()
        r.brighten(1.5)
        val edited = r.app.sequence.value!!
        r.session.importFolder(r.source).join()
        assertSame(edited, r.app.sequence.value)
        assertSame(edited, OpenSequence(edited.file, ProjectFile.load(edited.file)))
    }

    @Test fun aProjectInTheCacheIsMovedOutWithItsEdits() = runBlocking {
        for (byFolder in listOf(true, false)) {
            val r = rig { photos("a.ARW") }
            r.session.importFolder(r.source).join()
            r.brighten(1.5)
            val edited = r.app.sequence.value!!
            r.app.closeSequence()
            val old = r.wiring.workBase.resolve(edited.file.parent.fileName).resolve(edited.file.fileName)
            Files.move(edited.file, old)
            (if (byFolder) r.session.importFolder(r.source) else r.session.openProject(old)).join()
            assertSame(edited, r.app.sequence.value)
            assertFalse(Files.exists(old))
            assertEquals(listOf(edited.file), r.session.recent.value.map { it.file })
        }
    }

    @Test fun aDamagedProjectIsReportedAndNotReplaced() = runBlocking {
        val r = rig { photos("a.ARW") }
        r.session.importFolder(r.source).join()
        val file = r.app.sequence.value!!.file
        r.app.closeSequence()
        Files.writeString(file, "{ damaged")
        r.session.importFolder(r.source).join()
        val failed = assertIs<ImportState.Failed>(r.session.importState.value)
        assertTrue(file.toString() in failed.message, failed.message)
        assertEquals("{ damaged", Files.readString(file))
    }

    @Test fun reopeningReportsChangedMissingAndNewFilesAndKeepsUnreadableOnesOut() = runBlocking {
        val r = rig { photos("a.ARW", "b.ARW", "c.ARW") }
        r.session.importFolder(r.source).join()
        val file = r.app.sequence.value!!.file
        r.app.closeSequence()
        // b is changed, c is gone, d is new, e is new but cannot be read.
        r.source.resolve("b.ARW").toFile().writeText("a longer file than before")
        Files.delete(r.source.resolve("c.ARW"))
        r.photos("d.ARW", "e.ARW")
        r.records = { f, i -> if (f.fileName.toString() == "e.ARW") ExifRecord("e.ARW", error = "broken") else invented(f.fileName.toString(), i) }
        r.session.openProject(file).join()
        val report = assertNotNull(r.session.sourceReport.value)
        assertEquals(listOf("c.ARW"), report.missing)
        assertEquals(listOf("b.ARW"), report.changed)
        assertEquals(listOf("d.ARW"), report.added)
        val text = report.sentences(null).joinToString("\n")
        assertTrue("no longer in the source folder: c.ARW" in text && "changed since the project was saved: b.ARW" in text, text)
        assertEquals(3, r.app.sequence.value!!.frameCount)
    }

    @Test fun reopeningASavedProjectWithKeyframesShowsTheKeypointView() = runBlocking {
        val r = rig { photos("a.ARW", "b.ARW", "c.ARW") }
        r.session.importFolder(r.source).join()
        val key = ControlKey(FakeEngine.EXPOSURE_KEY, InterpolationKind.LINEAR, SettingValue.Numeric(0.0))
        assertEquals(EditResult.Applied, r.app.execute(EditCommand.AddKeyframe(key, 2, SettingValue.Numeric(1.0))))
        val file = r.app.sequence.value!!.file
        r.app.save()
        r.app.closeSequence()
        r.app.setViewMode(io.github.brianm998.keylapse.app.state.ViewMode.COMPARE)
        r.session.openProject(file).join()
        assertEquals(io.github.brianm998.keylapse.app.state.ViewMode.GRID, r.app.viewMode.value)
        assertEquals(io.github.brianm998.keylapse.app.state.FrameFilter.KEYFRAMES, r.app.frameFilter.value)
        assertEquals(2, r.app.currentFrame.value)
    }

    @Test fun reopeningWithTheSourceFolderGoneSaysSo() = runBlocking {
        val r = rig { photos("a.ARW") }
        r.session.importFolder(r.source).join()
        val file = r.app.sequence.value!!.file
        r.app.closeSequence()
        r.source.toFile().deleteRecursively()
        r.session.openProject(file).join()
        assertTrue(r.session.sourceReport.value!!.folderMissing)
        assertTrue("is not there" in r.session.sourceReport.value!!.sentences("x").single())
        assertNotNull(r.app.sequence.value)
    }

    @Test fun anotherEngineVersionShowsTheWarningAndItsChoices() = runBlocking {
        val r = rig { photos("a.ARW", "b.ARW") }
        r.session.importFolder(r.source).join()
        val file = r.app.sequence.value!!.file
        r.app.closeSequence()
        r.version = "2.0"
        r.session.openProject(file).join()
        // Opening starts a refresh of its own; wait until it has looked at the project.
        kotlinx.coroutines.withTimeout(60_000) { while (r.engines.status.value.versionChange == null) kotlinx.coroutines.delay(10) }
        val change = assertNotNull(r.engines.status.value.versionChange)
        assertTrue("locked to rawtherapee 1.0" in change.warning && "2.0" in change.warning, change.warning)
        r.engines.acceptVersionChange()
        r.awaitVersionChange(false)
        assertNull(r.engines.status.value.versionChange)
        assertEquals("2.0", r.app.sequence.value!!.project.engine.version)
        // Declining closes the project.
        r.app.closeSequence()
        r.version = "1.0"
        r.session.openProject(file).join()
        r.awaitVersionChange(true)
        assertNotNull(r.engines.status.value.versionChange)
        r.engines.declineVersionChange()
        assertNull(r.app.sequence.value)
        r.awaitVersionChange(false)
        assertNull(r.engines.status.value.versionChange)
    }

    @Test fun sixteenBitIsShownOnlyAfterAStoredCheckPassed() = runBlocking {
        val r = rig { photos("a.ARW", "b.ARW") }
        r.session.importFolder(r.source).join()
        assertEquals(BitDepth.NotChecked, r.engines.status.value.bitDepth)
        assertEquals("not checked yet", r.engines.status.value.bitDepth!!.text)
        r.session.runEngineCheck()!!.join()
        r.engines.refresh()
        assertEquals(BitDepth.Verified16, r.engines.status.value.bitDepth)
        assertEquals("16-bit", r.engines.status.value.bitDepth!!.text)
        // Another version has no stored check, so it is not 16-bit.
        r.version = "1.1"
        assertEquals(BitDepth.NotChecked, r.engines.refresh().bitDepth)
    }

    @Test fun theEightBitRouteIsLabelledAndNeverSixteen() = runBlocking {
        val r = rig {
            photos("a.ARW")
            facts = EngineFacts(HostSystem.MACOS, rawTherapeeInstalled = false, dngConverterInstalled = true, photoshopInstalled = false, photoshopWorking = false)
        }
        r.session.importFolder(r.source).join()
        assertEquals("adobe", r.app.sequence.value!!.project.engine.id)
        assertEquals(BitDepth.EightBit, r.engines.status.value.bitDepth)
        assertEquals("8-bit final", r.engines.status.value.bitDepth!!.text)
    }

    @Test fun theEngineChoiceListsDefaultAndWhyOthersAreUnavailable() = runBlocking {
        val r = rig()
        val status = r.engines.refresh(followProject = false)
        val rt = status.rows.single { it.kind == EngineKind.RAWTHERAPEE }
        val adobe = status.rows.single { it.kind == EngineKind.ADOBE }
        assertTrue(rt.available && rt.isDefault && rt.selected)
        assertFalse(adobe.available)
        assertFalse(adobe.selected)
        assertTrue("not offered on linux" in adobe.note, adobe.note)
        r.facts = EngineFacts(HostSystem.MACOS, rawTherapeeInstalled = false, dngConverterInstalled = false, photoshopInstalled = false, photoshopWorking = false)
        val none = r.engines.refresh(followProject = false)
        assertTrue(none.rows.none { it.available })
        assertTrue("RawTherapee is not installed" in none.rows.single { it.kind == EngineKind.RAWTHERAPEE }.note)
        assertNotNull(none.problem)
    }

    @Test fun choosingAnotherEngineLocksTheOpenProjectToIt() = runBlocking {
        val r = rig {
            photos("a.ARW")
            facts = EngineFacts(HostSystem.MACOS, rawTherapeeInstalled = true, dngConverterInstalled = true, photoshopInstalled = false, photoshopWorking = false)
        }
        r.session.importFolder(r.source).join()
        assertEquals("rawtherapee", r.app.sequence.value!!.project.engine.id)
        r.engines.choose(EngineKind.ADOBE)
        assertEquals("adobe", r.app.sequence.value!!.project.engine.id)
        // The switch also starts a refresh of its own; when that one is newer, choose returns before the status is in.
        r.assertFollows()
        assertEquals(BitDepth.EightBit, r.engines.status.value.bitDepth)
        // Nothing to re-create, so it is a plain switch: saved, but not a history step.
        assertEquals(listOf("Open"), r.app.history.value!!.labels)
    }

    private val both = EngineFacts(HostSystem.MACOS, rawTherapeeInstalled = true, dngConverterInstalled = true, photoshopInstalled = false, photoshopWorking = false)

    private suspend fun TestRig.statusEngine(id: String) = withTimeout(60_000) {
        while (engines.status.value.installed?.id != id) kotlinx.coroutines.delay(5)
        engines.status.value.installed!!.id
    }

    // A second refresh runs on the engine controller's scope, so the status can arrive after join() returns.
    private suspend fun TestRig.awaitVersionChange(present: Boolean) = withTimeout(60_000) {
        while ((engines.status.value.versionChange != null) != present) kotlinx.coroutines.delay(5)
    }

    private suspend fun TestRig.assertFollows() {
        val id = app.sequence.value!!.project.engine.id
        assertEquals(id, statusEngine(id))
    }

    @Test fun undoingARecreateMovesTheStatusBack() = runBlocking {
        val r = rig { photos("a.ARW"); facts = both }
        r.session.importFolder(r.source).join()
        r.app.execute(EditCommand.AddKeyframe(ControlKey("exposure", InterpolationKind.LINEAR, SettingValue.Numeric(0.0)), 1, SettingValue.Numeric(1.0)))
        assertIs<SwitchOutcome.Asked>(r.engines.choose(EngineKind.ADOBE))
        assertEquals("rawtherapee", r.app.sequence.value!!.project.engine.id)
        r.engines.confirmSwitch()
        r.statusEngine("adobe")
        r.app.undo()
        assertEquals("rawtherapee", r.app.sequence.value!!.project.engine.id)
        r.assertFollows()
        r.app.redo()
        assertEquals("adobe", r.app.sequence.value!!.project.engine.id)
        r.assertFollows()
        r.app.jumpToHistory(1)
        assertEquals("rawtherapee", r.app.sequence.value!!.project.engine.id)
        r.assertFollows()
        r.app.jumpToHistory(2)
        r.assertFollows()
    }

    @Test fun reopeningFollowsTheProjectsEngineAsSaved() = runBlocking {
        val r = rig { photos("a.ARW"); facts = both }
        r.session.importFolder(r.source).join()
        r.engines.choose(EngineKind.ADOBE)
        val file = r.app.sequence.value!!.file
        r.app.save()
        r.app.closeSequence()
        r.session.openProject(file).join()
        assertEquals("adobe", r.app.sequence.value!!.project.engine.id)
        r.assertFollows()
    }

    @Test fun anImportAfterChoosingUsesTheChoice() = runBlocking {
        val r = rig { photos("a.ARW"); facts = both }
        r.engines.choose(EngineKind.ADOBE)
        r.session.importFolder(r.source).join()
        assertEquals("adobe", r.app.sequence.value!!.project.engine.id)
    }

    @Test fun anEngineThatIsNotInstalledIsReportedNotReplaced() = runBlocking {
        val r = rig { photos("a.ARW"); facts = both }
        r.session.importFolder(r.source).join()
        r.engines.choose(EngineKind.ADOBE)
        r.facts = EngineFacts(HostSystem.MACOS, rawTherapeeInstalled = true, dngConverterInstalled = false, photoshopInstalled = false, photoshopWorking = false)
        val status = r.engines.refresh()
        assertNull(status.installed)
        assertNotNull(status.problem)
    }

    @Test fun switchingQuicklyEndsWithStatusAndProjectTogether() = runBlocking {
        val r = rig { photos("a.ARW"); facts = both }
        r.session.importFolder(r.source).join()
        repeat(10) {
            r.engines.chooseInBackground(EngineKind.ADOBE)
            r.engines.chooseInBackground(EngineKind.RAWTHERAPEE)
        }
        kotlinx.coroutines.delay(500)
        r.assertFollows()
    }

    private suspend fun TestRig.closeAndRead(): String? {
        val file = app.sequence.value!!.file
        app.closeSequence()
        session.flushStatus()
        session.awaitStatusWrites()
        return session.status.value[io.github.brianm998.keylapse.app.state.SequenceStatusStore.key(file)]?.line()
    }

    private fun TestRig.record(complete: Boolean = true, edited: Boolean = false) {
        val p = app.sequence.value!!.project
        val id = p.engine.id
        val fp = io.github.brianm998.keylapse.project.RenderFingerprint.of(p, id) + if (edited) "x" else ""
        session.updateLive(app.sequence.value!!.file, null, io.github.brianm998.keylapse.project.RenderEntry(id, fp, 1, p.frames.size, p.frames.size, complete))
    }

    @Test fun theRecentListShowsTheLastKnownStatusAlsoAfterARestart() = runBlocking {
        val r = statusRig { photos("a.ARW", "b.ARW") }
        r.session.importFolder(r.source).join()
        r.brighten(1.5)
        r.session.updateLive(r.app.sequence.value!!.file, io.github.brianm998.keylapse.app.thumbs.EngineProgress(1, 1, 0), null)
        val line = r.closeAndRead()
        assertEquals("2 frames · 1 keyframe · Previews 1 of 2 · Not deflickered · Not exported", line)
        r.session.awaitStatusWrites()
        val restarted = io.github.brianm998.keylapse.app.state.Session(r.scope, r.wiring, r.app, r.engines)
        val file = r.root.resolve("sequence-status.json")
        val seen = "status file: " + (if (Files.exists(file)) Files.readString(file) else "no file") + "; recent: " + r.session.recent.value.map { it.file }
        assertEquals(1, restarted.status.value.size, seen)
        assertEquals(line, restarted.status.value.values.single().line(), seen)
    }

    @Test fun editingAfterAnExportSaysSo() = runBlocking {
        val r = statusRig { photos("a.ARW", "b.ARW") }
        r.session.importFolder(r.source).join()
        r.record()
        assertTrue(assertNotNull(r.session.status.value.values.single().line()).endsWith("Exported"))
        r.brighten(1.0)
        assertTrue(assertNotNull(r.closeAndRead()).endsWith("Edited since the last export"))
    }

    @Test fun aDamagedOrUnknownStatusFileIsNoStatusAndProjectsStillOpen() = runBlocking {
        val r = TestRig(synchronousStatus = true).apply { photos("a.ARW") }.also { rigs += it }
        val status = r.root.resolve("sequence-status.json")
        for (text in listOf("{ not json", """{"version":99,"entries":{"x":{"frames":1,"keyframes":0}}}""")) {
            Files.writeString(status, text)
            val s = io.github.brianm998.keylapse.app.state.Session(
                r.scope, r.wiring, r.app, r.engines, ioContext = kotlinx.coroutines.Dispatchers.Unconfined, statusDelayMillis = 0,
            )
            assertTrue(s.status.value.isEmpty())
            s.importFolder(r.source).join()
            assertEquals(ImportState.Finished(1), s.importState.value)
            r.app.closeSequence()
        }
        Files.delete(status)
        assertTrue(io.github.brianm998.keylapse.app.state.Session(r.scope, r.wiring, r.app, r.engines).status.value.isEmpty())
    }

    @Test fun anEntryWithoutASummaryShowsOnlyItsNameAndNothingIsWrittenToTheSource() = runBlocking {
        val r = statusRig { photos("a.ARW") }
        val before = r.sourceSnapshot()
        r.session.importFolder(r.source).join()
        val file = r.app.sequence.value!!.file
        r.session.flushStatus()
        r.app.closeSequence()
        r.session.awaitStatusWrites()
        Files.delete(r.root.resolve("sequence-status.json"))
        val fresh = io.github.brianm998.keylapse.app.state.Session(r.scope, r.wiring, r.app, r.engines)
        withTimeout(60_000) { while (fresh.recent.value.isEmpty()) kotlinx.coroutines.delay(5) }
        assertEquals(listOf(file), fresh.recent.value.map { it.file })
        assertTrue(fresh.status.value.isEmpty())
        assertEquals(before, r.sourceSnapshot())
        assertTrue(Files.list(file.parent).use { s -> s.toList().map { it.fileName.toString() } }.none { it.contains("status") })
    }

    @Test fun theStartScreenShowsTheStatusLineOffscreen() = runBlocking {
        val r = statusRig { photos("a.ARW", "b.ARW") }
        r.session.importFolder(r.source).join()
        r.brighten(1.0)
        r.closeAndRead()
        r.session.awaitStatusWrites()
        Files.move(r.root.resolve("sequence-status.json"), r.root.resolve("kept.json"))
        val bare = io.github.brianm998.keylapse.app.state.Session(r.scope, r.wiring, r.app, r.engines)
        Files.move(r.root.resolve("kept.json"), r.root.resolve("sequence-status.json"))
        val plain = OffscreenRenderer.render("start-screen-status-none", 700, 400) {
            io.github.brianm998.keylapse.app.ui.start.StartScreen(bare, io.github.brianm998.keylapse.app.ui.start.FolderChooser { null }, emptyList())
        }
        val shown = OffscreenRenderer.render("start-screen-status", 700, 400) {
            io.github.brianm998.keylapse.app.ui.start.StartScreen(r.session, io.github.brianm998.keylapse.app.ui.start.FolderChooser { null }, emptyList())
        }
        assertTrue(Files.size(shown.file) > 0 && Files.size(plain.file) > 0)
        assertNotEquals(Files.size(plain.file), Files.size(shown.file))
    }
}
