package io.github.brianm998.keylapse.app

import androidx.compose.ui.graphics.toArgb
import io.github.brianm998.keylapse.app.state.EditCommand
import io.github.brianm998.keylapse.app.state.Settings
import io.github.brianm998.keylapse.app.state.TestDataController
import io.github.brianm998.keylapse.app.state.TestDataCopyController
import io.github.brianm998.keylapse.app.state.TestDataCopyState
import io.github.brianm998.keylapse.app.state.TestDataSummary
import io.github.brianm998.keylapse.app.state.TestDataUpload
import io.github.brianm998.keylapse.app.state.UploadMode
import io.github.brianm998.keylapse.app.state.UploadOutcome
import io.github.brianm998.keylapse.app.theme.KeylapseTheme
import io.github.brianm998.keylapse.app.ui.testdata.TestDataOverlay
import io.github.brianm998.keylapse.app.ui.testdata.testDataButtons
import io.github.brianm998.keylapse.core.ControlKey
import io.github.brianm998.keylapse.core.InterpolationKind
import io.github.brianm998.keylapse.core.SettingValue
import io.github.brianm998.keylapse.core.corpus.keypoints
import io.github.brianm998.keylapse.corpus.CorpusFile
import io.github.brianm998.keylapse.corpus.CorpusSequence
import io.github.brianm998.keylapse.corpus.CorpusStore
import io.github.brianm998.keylapse.corpus.github.GithubInterrupted
import io.github.brianm998.keylapse.corpus.github.PackPlanner
import io.github.brianm998.keylapse.platform.CloneMethod
import io.github.brianm998.keylapse.platform.DiskSpace
import io.github.brianm998.keylapse.platform.FileCloner
import io.github.brianm998.keylapse.project.RenderEntry
import io.github.brianm998.keylapse.project.RenderFingerprint
import io.github.brianm998.keylapse.project.RenderRecordStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TestDataCopyTest {
    private val rigs = ArrayList<TestRig>()

    @AfterTest fun clean() = rigs.forEach { it.close() }

    private val exposure = ControlKey("exposure", InterpolationKind.LINEAR, SettingValue.Numeric(0.0))
    private val frames = 12

    private class FakeDisk(var free: Long? = Long.MAX_VALUE) : DiskSpace {
        override fun freeBytes(path: Path): Long? = free
    }

    private class CopyingCloner(var onClone: (Int) -> Unit = {}) : FileCloner {
        var count = 0
        override fun clone(source: Path, target: Path): CloneMethod {
            Files.copy(source, target)
            count++
            onClone(count)
            return CloneMethod.COPIED
        }
    }

    private class FakeUpload(var configured: Boolean = true, var fail: Exception? = null) : TestDataUpload {
        var calls = 0
        var sent: CorpusSequence? = null
        override fun isConfigured() = configured
        override fun upload(
            sequence: CorpusSequence, files: List<Path>, staging: Path, capBytes: Long,
            isCancelled: () -> Boolean, progress: (String) -> Unit,
        ): UploadOutcome {
            calls++
            fail?.let { throw it }
            sent = sequence
            return UploadOutcome.Done(1, 0)
        }
    }

    private inner class Env(withEnds: Boolean = true, free: Long? = Long.MAX_VALUE, planner: PackPlanner = PackPlanner(), capUnit: Long = PackPlanner.GIB, var settings: Settings = Settings(debugBehaviours = true)) {
        val r = TestRig().apply { photos(*(1..frames).map { "%02d.ARW".format(it) }.toTypedArray()) }.also { rigs += it }
        val disk = FakeDisk(free)
        val cloner = CopyingCloner()
        val upload = FakeUpload()
        val corpus: Path = r.root.resolve("data").resolve("test-corpus")
        lateinit var controller: TestDataCopyController

        init {
            runBlocking {
                r.session.importFolder(r.source).join()
                if (withEnds) {
                    r.app.execute(EditCommand.AddKeyframe(exposure, 1, SettingValue.Numeric(0.0)))
                    r.app.execute(EditCommand.AddKeyframe(exposure, frames, SettingValue.Numeric(1.0)))
                } else {
                    r.app.execute(EditCommand.AddKeyframe(exposure, 5, SettingValue.Numeric(1.0)))
                    r.app.execute(EditCommand.AddKeyframe(exposure, 9, SettingValue.Numeric(-1.0)))
                }
            }
            record()
            controller = TestDataCopyController(
                r.scope, r.session, TestDataController(r.session) { true }, { settings }, r.root.resolve("data"),
                disk, cloner, upload, Dispatchers.Unconfined, planner, margin = 1000, capUnit = capUnit,
            )
        }

        val store get() = CorpusStore(corpus, disk, cloner, margin = 1000)

        fun record() {
            val p = r.app.sequence.value!!.project
            RenderRecordStore(r.session.renderRecordFile(p)).record(RenderEntry(p.engine.id, RenderFingerprint.of(p, p.engine.id), 1, frames, frames, true))
        }

        fun ready(): TestDataSummary {
            runBlocking { controller.open()!!.join() }
            return assertIs<TestDataCopyState.Ready>(controller.state.value).summary
        }

        fun proceed(): TestDataCopyState {
            runBlocking { controller.proceed()!!.join() }
            return controller.state.value
        }
    }

    private fun tree(root: Path): List<String> = Files.walk(root).use { s ->
        s.map { "$it ${if (Files.isRegularFile(it)) Files.size(it) else -1} ${Files.getLastModifiedTime(it).toMillis()}" }.sorted().toList()
    }

    private fun text(s: TestDataSummary) = s.sentences().joinToString("\n")

    @Test fun theConfirmationShowsEveryNumberAndHasExactlyTwoButtons() {
        val e = Env()
        val s = e.ready()
        assertEquals(frames, s.frames)
        assertEquals(6000 to 4000, s.width to s.height)
        assertEquals("seq-24mp-01", s.label)
        assertEquals(listOf("Proceed", "Cancel"), testDataButtons(e.controller.state.value))
        val engine = s.engines.single()
        assertEquals(setOf(1, frames), keypoints(e.r.app.sequence.value!!.project.keyframes, frames).toSet())
        assertEquals(2, engine.keypoints)
        assertTrue(engine.rendered)
        assertTrue(s.neededBytes > 0 && s.freeBytes == Long.MAX_VALUE && s.uploadBytes > 0)
        assertEquals(UploadMode.LOCAL_AND_UPLOAD, s.mode)
        assertTrue(s.canProceed)
        val t = text(s)
        assertTrue("(serial number, location, name)" in t && "private repository" in t, t)
        assertTrue("no remaining-space figure" in t, t)
        val shot = OffscreenRenderer.render("test-data-ready", 700, 700) { KeylapseTheme { TestDataOverlay(e.controller) } }
        assertTrue(Files.size(shot.file) > 0)
        assertEquals(0xAA, shot.pixel(5, 5) ushr 24, "the confirmation takes the window with a scrim")
    }

    @Test fun tooLittleLocalSpaceSaysSoAndDisablesProceed() {
        val e = Env(free = 500)
        val s = e.ready()
        assertFalse(s.canProceed)
        assertTrue(s.blocking.any { "not enough free space" in it }, s.blocking.toString())
        assertEquals(listOf("Proceed", "Cancel"), testDataButtons(e.controller.state.value))
        assertNull(e.controller.proceed(), "Proceed does nothing while blocked")
        assertEquals(0, e.cloner.count)
        OffscreenRenderer.render("test-data-blocked", 700, 700) { KeylapseTheme { TestDataOverlay(e.controller) } }
    }

    @Test fun aFileOverTheGithubLimitSavesLocallyOnlyAndSendsNothing() {
        val e = Env(planner = PackPlanner(maxAssetBytes = 100))
        val s = e.ready()
        assertEquals(UploadMode.LOCAL_ONLY, s.mode)
        assertTrue(s.canProceed)
        assertTrue("Proceed will save locally only" in text(s), text(s))
        assertFalse("no remaining-space figure" in text(s))
        assertEquals(listOf("Proceed", "Cancel"), testDataButtons(e.controller.state.value))
        OffscreenRenderer.render("test-data-local-only", 700, 700) { KeylapseTheme { TestDataOverlay(e.controller) } }
        val done = assertIs<TestDataCopyState.Done>(e.proceed())
        assertTrue(done.complete, done.message)
        assertEquals(0, e.upload.calls)
        assertNull(e.store.checkSequence(e.store.list().usable.single().id, deep = true))
    }

    @Test fun overTheOwnersCapSavesLocallyOnlyAndSendsNothing() {
        val e = Env(capUnit = 1, settings = Settings(debugBehaviours = true, sizeCapGb = 1))
        val s = e.ready()
        assertEquals(UploadMode.LOCAL_ONLY, s.mode)
        assertTrue("Proceed will save locally only" in text(s), text(s))
        assertTrue(e.proceed().let { it is TestDataCopyState.Done && it.complete })
        assertEquals(0, e.upload.calls)
    }

    @Test fun noGithubEnvSaysLocalOnlyAndAStoredSequenceSaysOnlySettingsAreUpdated() {
        val e = Env()
        e.upload.configured = false
        assertTrue("no github.env" in text(e.ready()))
        assertEquals(UploadMode.LOCAL_ONLY, e.ready().mode)
        assertTrue(e.proceed().let { it is TestDataCopyState.Done && it.complete })
        assertEquals(0, e.upload.calls)
        val copied = e.cloner.count
        assertEquals(frames, copied)

        val again = e.ready()
        assertTrue(again.alreadyStored)
        assertTrue("only its settings will be updated" in text(again), text(again))
        assertEquals(0L, again.neededBytes)
        assertTrue(e.proceed().let { it is TestDataCopyState.Done && it.complete })
        assertEquals(copied, e.cloner.count, "nothing is copied again")
        assertEquals(1, e.store.list().usable.size)
    }

    @Test fun proceedStoresVerifiesAndUploadsOnce() {
        val e = Env()
        e.ready()
        val done = assertIs<TestDataCopyState.Done>(e.proceed())
        assertTrue(done.complete, done.message)
        val stored = e.store.list(deep = true).usable.single()
        assertEquals(frames, stored.frames.size)
        assertEquals("seq-24mp-01", stored.label)
        assertEquals(1, e.upload.calls)
        assertEquals(stored.id, e.upload.sent!!.id)
        assertEquals(e.store.digest(stored), e.store.syncedDigest(stored.id), "corpus sync knows what GitHub holds")
        assertEquals(listOf("Close"), testDataButtons(done))
    }

    @Test fun anInterruptedUploadKeepsTheVerifiedLocalCopyAndSaysSo() {
        val e = Env()
        e.upload.fail = GithubInterrupted("The connection to GitHub stopped.")
        e.ready()
        val done = assertIs<TestDataCopyState.Done>(e.proceed())
        assertFalse(done.complete)
        assertTrue("upload did not finish" in done.message && "local copy is kept" in done.message, done.message)
        assertNull(e.store.checkSequence(e.store.list().usable.single().id, deep = true))
        assertNull(e.store.syncedDigest(e.store.list().usable.single().id), "an unfinished upload is not recorded as synced")
        OffscreenRenderer.render("test-data-upload-failed", 700, 500) { KeylapseTheme { TestDataOverlay(e.controller) } }
        // Continuing: the sequence is there, so only the upload is repeated.
        e.upload.fail = null
        e.ready()
        assertTrue(e.proceed().let { it is TestDataCopyState.Done && it.complete })
        assertEquals(frames, e.cloner.count)
        assertEquals(2, e.upload.calls)
    }

    @Test fun stoppingMidwayAndContinuingGivesOneCompleteVerifiedSequence() {
        val e = Env()
        e.cloner.onClone = { n -> if (n == 4) e.controller.cancel() }
        val full = e.ready().neededBytes
        val stopped = assertIs<TestDataCopyState.Done>(e.proceed())
        assertFalse(stopped.complete)
        assertTrue("Proceed again to continue" in stopped.message, stopped.message)
        assertTrue(e.store.list().usable.isEmpty(), "no half sequence is offered")
        assertEquals(0, e.upload.calls)

        e.cloner.onClone = {}
        val resumed = e.ready()
        assertTrue(resumed.neededBytes in 1 until full, "only the frames not yet copied are needed")
        val done = assertIs<TestDataCopyState.Done>(e.proceed())
        assertTrue(done.complete, done.message)
        val only = e.store.list().usable.single()
        assertEquals(frames, only.frames.size)
        assertNull(e.store.checkSequence(only.id, deep = true))
        assertEquals(frames, e.cloner.count, "the frames copied before the stop were reused")
        assertEquals(1, e.upload.calls)
    }

    @Test fun cancelInTheConfirmationWritesNothingAnywhere() {
        val e = Env()
        Files.createDirectories(e.corpus.parent)
        val before = tree(e.r.root)
        e.ready()
        e.controller.cancel()
        assertEquals(TestDataCopyState.Idle, e.controller.state.value)
        assertEquals(before, tree(e.r.root))
        assertFalse(Files.exists(e.corpus))
        assertEquals(0, e.cloner.count)
        assertEquals(0, e.upload.calls)
    }

    @Test fun editingWhileItRunsLeavesTheStoredSettingsAndQuittingAsksFirst() {
        val e = Env()
        var asked: Boolean? = null
        var running: Any? = null
        var shot: OffscreenRenderer.Result? = null
        e.cloner.onClone = { n ->
            if (n == 3) {
                running = e.controller.state.value
                kotlinx.coroutines.runBlocking { e.r.app.execute(EditCommand.AddKeyframe(exposure, 7, SettingValue.Numeric(0.5))) }
                shot = OffscreenRenderer.render("test-data-running", 700, 500) { KeylapseTheme { TestDataOverlay(e.controller) } }
                asked = e.controller.requestQuit()
                OffscreenRenderer.render("test-data-quit-question", 700, 500) { KeylapseTheme { TestDataOverlay(e.controller) } }
                e.controller.stayOpen()
            }
        }
        e.ready()
        val done = assertIs<TestDataCopyState.Done>(e.proceed())
        assertTrue(done.complete, done.message)
        assertIs<TestDataCopyState.Running>(running)
        assertEquals(false, asked, "quitting while it runs asks first")
        assertTrue(e.controller.requestQuit(), "nothing runs now, so quitting does not ask")
        val manifest = CorpusFile.load(e.store.manifestFile(e.store.list().usable.single().id))
        assertEquals(setOf(1, frames), keypoints(manifest.engines.single().keyframes, frames).toSet(), "the edit made during the copy is not in it")
        assertTrue(7 in keypoints(e.r.app.sequence.value!!.project.keyframes, frames), "the edit itself stands")
        assertEquals(0, shot!!.pixel(5, 5) ushr 24, "while it runs there is no scrim, so the window stays usable")
    }

    @Test fun anEngineWithoutKeyframesAtBothEndsBlocksProceedAndNamesIt() {
        val e = Env(withEnds = false)
        val s = e.ready()
        assertFalse(s.canProceed)
        assertTrue(s.blocking.any { "no keyframe at the first and last frame" in it }, s.blocking.toString())
        assertNull(e.controller.proceed())
    }
}
