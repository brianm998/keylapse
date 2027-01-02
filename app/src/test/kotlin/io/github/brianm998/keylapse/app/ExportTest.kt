package io.github.brianm998.keylapse.app

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import io.github.brianm998.keylapse.app.state.Diagnostics
import io.github.brianm998.keylapse.app.state.EditCommand
import io.github.brianm998.keylapse.app.state.EngineResult
import io.github.brianm998.keylapse.app.state.BitDepth
import io.github.brianm998.keylapse.app.state.ExportController
import io.github.brianm998.keylapse.app.state.ExportRun
import io.github.brianm998.keylapse.app.state.StageCount
import io.github.brianm998.keylapse.app.theme.KeylapseTheme
import io.github.brianm998.keylapse.app.state.StageTimer
import io.github.brianm998.keylapse.app.ui.export.ExportOverlay
import io.github.brianm998.keylapse.app.ui.export.ExportStrip
import io.github.brianm998.keylapse.app.ui.export.ExportPreset
import io.github.brianm998.keylapse.app.ui.export.WidthChoice
import io.github.brianm998.keylapse.core.ControlKey
import io.github.brianm998.keylapse.core.DeflickerLayer
import io.github.brianm998.keylapse.core.deflicker.DeflickerAnalysis
import io.github.brianm998.keylapse.core.deflicker.DeflickerState
import io.github.brianm998.keylapse.core.deflicker.Smoothing
import io.github.brianm998.keylapse.core.InterpolationKind
import io.github.brianm998.keylapse.core.SettingValue
import io.github.brianm998.keylapse.engine.Detection
import io.github.brianm998.keylapse.engine.FakeEngine
import io.github.brianm998.keylapse.engine.FinalsMaker
import io.github.brianm998.keylapse.render.RenderStage
import io.github.brianm998.keylapse.engine.HostSystem
import io.github.brianm998.keylapse.engine.PhotoFormat
import io.github.brianm998.keylapse.render.SaveMode
import io.github.brianm998.keylapse.verify.EngineFacts
import io.github.brianm998.keylapse.verify.EngineKind
import io.github.brianm998.keylapse.verify.FinalsProgram
import io.github.brianm998.keylapse.video.FrameRate
import io.github.brianm998.keylapse.video.VideoSize
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import io.github.brianm998.keylapse.verify.VerificationStore
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ExportTest {
    private val rigs = ArrayList<TestRig>()
    private fun rig(block: TestRig.() -> Unit = {}) = TestRig().apply(block).also { rigs += it }

    @AfterTest fun clean() = rigs.forEach { it.close() }

    private fun TestRig.names(n: Int) = (1..n).map { "%02d.ARW".format(it) }.toTypedArray()

    /** A rig with [n] photos imported and an export controller whose folder is made ready. */
    private suspend fun opened(n: Int = 30, block: TestRig.() -> Unit = {}): Pair<TestRig, ExportController> {
        val r = rig { photos(*names(n)); block() }
        r.session.importFolder(r.source).join()
        return r to controllerFor(r)
    }

    private fun controllerFor(r: TestRig, home: Path = r.root.resolve("home")): ExportController {
        Files.createDirectories(r.root.resolve("out"))
        return ExportController(r.scope, r.session, kotlinx.coroutines.Dispatchers.IO, home = home).also {
            it.open()
            it.update { f -> f.copy(folder = r.root.resolve("out").toString(), fileName = "clip.mov") }
        }
    }

    private suspend fun until(what: String, cond: () -> Boolean) {
        try {
            withTimeout(60_000) { while (!cond()) delay(10) }
        } catch (e: Exception) {
            error("Timed out waiting for $what")
        }
    }

    @Test fun aPortraitPhotoKeepsItsShapeAndIsNeverEnlarged() = runBlocking {
        val (_, c) = opened { records = { f, i -> invented(f.fileName.toString(), i, width = 1600, height = 2400) } }
        c.update { it.copy(preset = ExportPreset.EDITING, width = WidthChoice.Original) }
        assertEquals(VideoSize(1600, 2400), c.summary.value.size)
        // 1920 is less than the long side but more than the width, so it would enlarge the photo.
        c.update { it.copy(preset = ExportPreset.SHARING, width = WidthChoice.PresetDefault) }
        assertEquals(VideoSize(1600, 2400), c.summary.value.size)
    }

    @Test fun choicesAreByPurposeWithAnEstimatedSizeAndTheLengthOfTheVideo() = runBlocking {
        val (_, c) = opened()
        c.update { it.copy(rate = FrameRate(25)) }
        val s = c.summary.value
        assertEquals(30, s.frames)
        assertEquals("30 frames at 25 fps = 1.2 seconds", s.lengthText)
        val sizes = ExportPreset.entries.map { p -> c.update { it.copy(preset = p) }; c.summary.value.estimatedBytes }
        assertTrue(sizes.all { it > 0 })
        assertTrue(sizes[0] < sizes[1] && sizes[1] < sizes[2], "sharing < editing < highest quality: $sizes")
        // Codec words are only in the technical details.
        assertTrue(ExportPreset.entries.none { it.title.contains("ProRes", true) || it.purpose.contains("HEVC", true) || it.purpose.contains("ProRes", true) })
        assertTrue(ExportPreset.SHARING.technical.contains("HEVC"))
        // Sharing is 1920 wide, never larger than the photo; editing keeps the photo size.
        c.update { it.copy(preset = ExportPreset.SHARING) }
        assertEquals(1920, c.summary.value.size!!.width)
        c.update { it.copy(preset = ExportPreset.EDITING, width = WidthChoice.Fixed(1280)) }
        assertEquals(1280, c.summary.value.size!!.width)
        c.update { it.copy(width = WidthChoice.Original) }
        assertEquals(6000, c.summary.value.size!!.width)
        // The range changes the length.
        c.update { it.copy(first = 5, last = 14, rate = FrameRate(24)) }
        assertEquals(10, c.summary.value.frames)
        c.update { it.copy(first = 0) }
        assertFalse(c.summary.value.canStart)
        c.update { it.copy(first = 5, last = 99) }
        assertTrue(c.summary.value.problems.any { it.contains("frame range") })
    }

    @Test fun theFinalBitDepthIsStatedBeforeStarting() = runBlocking {
        val (r, c) = opened(3)
        // Not checked: said, and not called 16-bit.
        c.recompute()
        assertTrue(c.summary.value.bitDepthText.contains("not checked", true))
        assertNotNull(c.summary.value.bitDepthWarning)
        assertTrue(c.summary.value.canStart)
        r.session.runEngineCheck()!!.join()
        r.engines.refresh()
        c.recompute()
        assertTrue(c.summary.value.bitDepthText.startsWith("Final bit depth: 16-bit"))
        assertNull(c.summary.value.bitDepthWarning)

        val eight = rig {
            photos("a.ARW")
            facts = EngineFacts(HostSystem.MACOS, rawTherapeeInstalled = false, dngConverterInstalled = true, photoshopInstalled = false, photoshopWorking = false)
        }
        eight.session.importFolder(eight.source).join()
        val e = controllerFor(eight)
        assertTrue(e.summary.value.bitDepthText.contains("8-bit final"))
        assertTrue(e.summary.value.bitDepthWarning!!.contains("8-bit"))
        assertNull(e.summary.value.finalsNotice, "the 8-bit route does not use Photoshop")
    }

    @Test fun aSeparateFinalsProgramIsCheckedOnItsOwnAndLeavesTheProjectsEngineAlone() = runBlocking {
        val (r, c) = opened(3)
        val engine = r.app.sequence.value!!.project.engine
        r.finalsMaker = FinalsMaker("other-finals", Detection.Installed("16.1", Path.of("other")))
        c.start()!!.join()
        assertIs<ExportRun.Finished>(c.run.value)
        val store = VerificationStore(r.wiring.verificationFolder)
        assertTrue(store.isVerified16Bit("other-finals", "16.1"))
        assertNull(store.lookup(engine.id, engine.version), "the engine's own finals were not checked")
        assertEquals(engine, r.app.sequence.value!!.project.engine)
        assertNull(r.engines.refresh().versionChange, "it is not an engine update")
    }

    @Test fun photoshopIsAnnouncedBeforeItStarts() = runBlocking {
        val r = rig {
            photos("a.ARW")
            facts = EngineFacts(HostSystem.MACOS, rawTherapeeInstalled = false, dngConverterInstalled = true, photoshopInstalled = true, photoshopWorking = true)
        }
        r.session.importFolder(r.source).join()
        val c = controllerFor(r)
        assertTrue(c.summary.value.finalsNotice!!.contains("open Photoshop"))
        assertTrue(c.summary.value.canStart || c.summary.value.problems.isNotEmpty())
    }

    @Test fun theSourceFolderAnExistingFileAndALackOfSpaceAreRefusedBeforeStarting() = runBlocking {
        val (r, c) = opened(3)
        c.update { it.copy(folder = r.source.toString()) }
        assertTrue(c.summary.value.problems.any { it.contains("photo folder") })
        assertFalse(c.summary.value.canStart)
        assertNull(c.start(), "nothing starts")
        assertIs<ExportRun.Idle>(c.run.value)
        // A folder inside the source folder is refused too.
        val inside = Files.createDirectories(r.source.resolve("sub"))
        c.update { it.copy(folder = inside.toString()) }
        assertTrue(c.summary.value.problems.any { it.contains("photo folder") })
        Files.delete(inside)

        val out = r.root.resolve("out")
        Files.writeString(out.resolve("taken.mov"), "x")
        c.update { it.copy(folder = out.toString(), fileName = "taken.mov") }
        assertTrue(c.summary.value.problems.any { it.contains("already exists") })

        c.update { it.copy(fileName = "fresh.mov") }
        assertTrue(c.summary.value.canStart, c.summary.value.problems.toString())
        r.freeBytes = 1_000
        c.recompute()
        assertTrue(c.summary.value.problems.any { it.contains("disk space") })
        assertFalse(c.summary.value.canStart)
    }

    @Test fun anExportRunsToTheEndAndWritesTheVideoAndNeverTouchesTheSourceFolder() = runBlocking {
        val (r, c) = opened(30)
        val before = r.sourceSnapshot()
        c.start()!!.join()
        val done = assertIs<ExportRun.Finished>(c.run.value)
        assertEquals(30, done.frames)
        assertTrue(Files.isRegularFile(done.file!!) && Files.size(done.file!!) > 0)
        assertEquals(r.root.resolve("out").toRealPath().resolve("clip.mov"), done.file)
        assertEquals(before, r.sourceSnapshot())
        // The 16-bit check ran first, and it is now stated.
        assertTrue(r.engines.status.value.bitDepth!!.text == "16-bit")
        // Nothing is left to continue.
        c.checkForResume()
        assertNull(c.resumeOffer.value)
        assertTrue(c.diagnostics().contains("Export started"))
    }

    @Test fun progressCountsFramesAndCanBeCancelledWhileTheSequenceStaysUsable() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val (r, c) = opened(30) {
            var calls = 0
            encoder.beforeEncode = { if (++calls == 2) { gate.complete(Unit); awaitCancellation() } }
        }
        val job = c.start()!!
        gate.await()
        until("the second chunk") { (c.run.value as? ExportRun.Running)?.done == 25 }
        val running = c.run.value as ExportRun.Running
        assertEquals(30, running.total)
        assertTrue(c.isRunning)
        // The sequence can be looked at meanwhile.
        r.app.chooseFrame(7)
        assertEquals(7, r.app.currentFrame.value)
        // Quitting asks first.
        assertFalse(c.requestQuit())
        assertTrue(c.quitAsk.value)
        c.stayOpen()
        c.cancel()
        job.join()
        until("the cancel to show") { c.run.value is ExportRun.Cancelled }
        val cancelled = assertIs<ExportRun.Cancelled>(c.run.value)
        assertTrue(cancelled.canContinue, "the finished chunk is kept")
        assertFalse(Files.exists(r.root.resolve("out").resolve("clip.mov")))
        assertTrue(c.requestQuit(), "nothing runs, so quitting is not asked about")
    }

    @Test fun afterQuittingTheAppOffersToContinueFromTheLastFinishedChunk() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val first = HashSet<Int>()
        val (r, c) = opened(30) {
            var calls = 0
            encoder.beforeEncode = { if (++calls == 2) { gate.complete(Unit); awaitCancellation() } }
            onJobs = { jobs -> if (jobs.first().index > 0) synchronized(first) { first += jobs.map { it.index } } }
        }
        val job = c.start()!!
        gate.await()
        c.stopForQuit()
        job.join()
        assertTrue(first.containsAll((1..25).toList()))

        // The app is opened again: a new controller finds the stopped export.
        first.clear()
        r.encoder.beforeEncode = {}
        val again = controllerFor(r)
        again.checkForResume()
        val offer = assertNotNull(again.resumeOffer.value)
        assertEquals(1, offer.chunks)
        assertEquals(25, offer.frames)
        assertEquals(30, offer.total)
        again.resume()!!.join()
        val done = assertIs<ExportRun.Finished>(again.run.value)
        assertEquals(30, done.frames)
        assertTrue(first.none { it <= 25 }, "the finished chunk is not rendered again: $first")
        assertTrue(first.containsAll((26..30).toList()))
    }

    @Test fun leavingAStoppedExportRemovesItAndStopsOfferingIt() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val (r, c) = opened(30) {
            var calls = 0
            encoder.beforeEncode = { if (++calls == 2) { gate.complete(Unit); awaitCancellation() } }
        }
        val job = c.start()!!
        gate.await()
        c.cancel()
        job.join()
        val again = controllerFor(r)
        again.checkForResume()
        assertNotNull(again.resumeOffer.value)
        again.discardStopped()
        assertNull(again.resumeOffer.value)
        again.checkForResume()
        assertNull(again.resumeOffer.value)
    }

    private val bothEngines = EngineFacts(HostSystem.MACOS, rawTherapeeInstalled = true, dngConverterInstalled = true, photoshopInstalled = false, photoshopWorking = false)

    @Test fun defaultNamesHoldTheEngineIdAndFollowAChangeOfEngineUntilEdited() = runBlocking {
        val r = rig { photos(*names(3)); facts = bothEngines }
        r.session.importFolder(r.source).join()
        val c = ExportController(r.scope, r.session, kotlinx.coroutines.Dispatchers.IO, home = r.root.resolve("home"))
        c.open()
        val base = r.source.fileName.toString()
        assertEquals("$base-rawtherapee.mov", c.form.value.fileName)
        assertEquals("$base-rawtherapee photos", c.form.value.photosName)
        // The refresh that follows the project may publish the new engine just after choose returns; the names follow it.
        r.engines.choose(EngineKind.ADOBE)
        until("the names follow the switch to Adobe") { c.form.value.photosName == "$base-adobe photos" }
        c.open()
        assertEquals("$base-adobe.mov", c.form.value.fileName)
        assertEquals("$base-adobe photos", c.form.value.photosName)
        c.update { it.copy(fileName = "mine.mov") }
        r.engines.choose(EngineKind.RAWTHERAPEE)
        until("the unedited name follows the switch back") { c.form.value.photosName == "$base-rawtherapee photos" }
        c.open()
        assertEquals("mine.mov", c.form.value.fileName)
        assertEquals("$base-rawtherapee photos", c.form.value.photosName)
    }

    /** A list of engines that holds up [thread] the first time it looks in it, which is in the middle of a recompute. */
    private class HoldingList(private val items: List<String>) : AbstractList<String>() {
        @Volatile var thread: Thread? = null
        val reached = CountDownLatch(1)
        val release = CountDownLatch(1)
        override val size get() = items.size
        override fun get(index: Int) = items[index]
        override fun contains(element: String): Boolean {
            if (Thread.currentThread() === thread && reached.count > 0) {
                reached.countDown()
                release.await()
            }
            return element in items
        }
    }

    /**
     * Holds one recompute after it has read the form, switches the engine to Adobe and runs [other] on another thread.
     * The held one goes on once [other] has finished or is waiting for a lock, so the order is the same every time.
     */
    private suspend fun whileARecomputeIsHeld(other: (ExportController) -> Unit): Pair<String, ExportController> {
        val (r, c) = twoEngines(3)
        val base = r.source.fileName.toString()
        val held = HoldingList(listOf(rt))
        c.update { it.copy(engines = held, fileName = "") }
        c.open()
        until("the default names of RawTherapee") { c.form.value.let { it.fileName == "$base-rawtherapee.mov" && it.photosName == "$base-rawtherapee photos" } }
        // With the dialog closed only the engine's status starts a recompute, after the status has its new value.
        c.close()
        val first = thread(start = false, isDaemon = true) { c.recompute() }
        held.thread = first
        try {
            first.start()
            until("the recompute to be held") { held.reached.count == 0L }
            val switch = r.scope.launch(kotlinx.coroutines.Dispatchers.IO) { r.engines.choose(EngineKind.ADOBE) }
            until("the switch to Adobe") { r.engines.status.value.installed?.id == adobe }
            val second = thread(isDaemon = true) { other(c) }
            until("the other thread to finish or wait") { second.state == Thread.State.TERMINATED || second.state == Thread.State.BLOCKED }
            held.release.countDown()
            until("both threads to finish") { !first.isAlive && !second.isAlive }
            withTimeout(60_000) { switch.join() }
        } finally {
            held.release.countDown()
        }
        c.recompute()
        return base to c
    }

    @Test fun recomputesOnTwoThreadsDoNotLeaveTheNamesOnTheOldEngine() = runBlocking {
        val (base, c) = whileARecomputeIsHeld { it.recompute() }
        assertEquals("$base-adobe.mov", c.form.value.fileName)
        assertEquals("$base-adobe photos", c.form.value.photosName)
    }

    @Test fun anEditMadeDuringARecomputeIsKept() = runBlocking {
        val (base, c) = whileARecomputeIsHeld { it.update { f -> f.copy(fileName = "mine.mov", first = 2) } }
        assertEquals(2, c.form.value.first)
        assertEquals("mine.mov", c.form.value.fileName)
        assertEquals("$base-adobe photos", c.form.value.photosName)
        assertEquals(2, c.summary.value.firstFrame)
    }

    @Test fun aStoppedExportOfOneEngineSurvivesACompleteExportOfTheOtherAndContinues() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val seen = HashSet<Int>()
        val (r, c) = opened(30) {
            facts = bothEngines
            var calls = 0
            encoder.beforeEncode = { if (++calls == 2) { gate.complete(Unit); awaitCancellation() } }
            onJobs = { jobs -> if (jobs.first().index > 0) synchronized(seen) { seen += jobs.map { it.index } } }
        }
        val stopped = c.start()!!
        gate.await()
        c.stopForQuit()
        stopped.join()
        r.encoder.beforeEncode = {}

        // A complete export with the other engine.
        assertEquals(io.github.brianm998.keylapse.app.state.SwitchOutcome.Switched, r.engines.choose(EngineKind.ADOBE))
        val other = controllerFor(r)
        other.update { it.copy(fileName = "adobe.mov") }
        other.start()!!.join()
        assertIs<ExportRun.Finished>(other.run.value)

        // The stopped export is still offered, with its engine named, and is not touched by the other.
        val again = controllerFor(r)
        again.checkForResume()
        val offer = assertNotNull(again.resumeOffers.value.singleOrNull())
        assertEquals("rawtherapee", offer.engine)
        assertTrue(offer.text.contains("RawTherapee"))
        assertEquals(1, offer.chunks)

        // Continuing it needs its engine; with the other one active it refuses and changes nothing.
        again.resume(offer)!!.join()
        assertIs<ExportRun.Failed>(again.run.value)
        again.checkForResume()
        assertEquals(1, again.resumeOffers.value.size)

        r.engines.choose(EngineKind.RAWTHERAPEE)
        seen.clear()
        again.checkForResume()
        again.resume(again.resumeOffers.value.single())!!.join()
        assertIs<ExportRun.Finished>(again.run.value)
        assertTrue(seen.none { it <= 25 }, "the finished chunk is not rendered again: $seen")
    }

    @Test fun discardingOneEnginesStoppedExportLeavesTheOther() = runBlocking {
        val (r, c) = opened(30) { facts = bothEngines }
        var calls = 0
        r.encoder.beforeEncode = { if (++calls % 2 == 0) awaitCancellation() }
        for (kind in listOf(EngineKind.RAWTHERAPEE, EngineKind.ADOBE)) {
            r.engines.choose(kind)
            calls = 0
            val job = controllerFor(r).also { it.update { f -> f.copy(fileName = "${kind.id}.mov") } }.start()!!
            until("a chunk") { calls >= 2 }
            job.cancel()
            job.join()
        }
        val again = controllerFor(r)
        again.checkForResume()
        assertEquals(listOf("adobe", "rawtherapee"), again.resumeOffers.value.map { it.engine })
        again.discardStopped(again.resumeOffers.value.first { it.engine == "adobe" })
        assertEquals(listOf("rawtherapee"), again.resumeOffers.value.map { it.engine })
        val third = controllerFor(r)
        third.checkForResume()
        assertEquals(listOf("rawtherapee"), third.resumeOffers.value.map { it.engine })
    }

    @Test fun missingFramesMakeAnIncompleteResultThatIsNeverSuccess() = runBlocking {
        val (r, c) = opened(30) { onEngine = { it.inject(7, FakeEngine.Fault.FAIL_ALWAYS); it.inject(28, FakeEngine.Fault.FAIL_ALWAYS) } }
        c.start()!!.join()
        val result = assertIs<ExportRun.Incomplete>(c.run.value)
        assertEquals(listOf(7, 28), result.missing.map { it.index })
        assertEquals(30, result.total)
        assertFalse(Files.exists(r.root.resolve("out").resolve("clip.mov")), "nothing is written to the destination")
        assertTrue(c.diagnostics().contains("Missing frame 7"))
        c.checkForResume()
        assertNull(c.resumeOffer.value, "an incomplete export is not offered as something to continue")
    }

    @Test fun editsMadeDuringAnExportDoNotChangeIt() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val seen = HashMap<Int, SettingValue?>()
        val (r, c) = opened(30) {
            var calls = 0
            encoder.beforeEncode = { if (++calls == 1) { gate.complete(Unit) } }
            onJobs = { jobs -> if (jobs.first().index > 0) synchronized(seen) { jobs.forEach { seen[it.index] = it.settings[FakeEngine.EXPOSURE_KEY] } } }
        }
        val job = c.start()!!
        gate.await()
        r.app.execute(EditCommand.ChangeBaseValue(ControlKey("exposure", InterpolationKind.LINEAR, SettingValue.Numeric(0.0)), SettingValue.Numeric(3.0)))
        job.join()
        assertIs<ExportRun.Finished>(c.run.value)
        assertTrue(seen.values.all { (it as SettingValue.Numeric).value == 0.0 }, "the edit made later is not in the export: $seen")
    }

    @Test fun diagnosticsShortenTheHomeFolderAndCarryNoPhotoMetadata() {
        val home = "/Users/someone"
        val text = """
            Frame 3 $home/Pictures/raw/IMG_0003.ARW failed
            out|   Metadata:
            out|     Make            : Acme
            out|     encoder         : Lavf
            out| frame=  10 fps=2.0
            err| Model: Cam One
            ISO = 400
            -- done
        """.trimIndent()
        val cleaned = Diagnostics.clean(text, listOf(home))
        assertTrue(cleaned.contains("~/Pictures/raw/IMG_0003.ARW"))
        assertFalse(cleaned.contains("someone"))
        assertFalse(cleaned.contains("Acme") || cleaned.contains("Lavf") || cleaned.contains("Cam One") || cleaned.contains("400"))
        assertTrue(cleaned.contains("frame=  10") && cleaned.contains("-- done"))
    }

    private fun noPhotoshop() = EngineFacts(HostSystem.MACOS, rawTherapeeInstalled = false, dngConverterInstalled = true, photoshopInstalled = false, photoshopWorking = false)

    @Test fun choosingAFormatChangesTheSpaceTheDepthTextAndTheFilesAsked() = runBlocking {
        val asked = ArrayList<PhotoFormat>()
        val (r, c) = opened(3) { onFinals = { f -> synchronized(asked) { asked += f } } }
        val choices = c.summary.value.formatChoices
        assertEquals(PhotoFormat.entries, choices.map { it.format })
        assertTrue(choices.all { it.available })
        val space = choices.associate { it.format to it.spaceBytes!! }
        assertTrue(space.getValue(PhotoFormat.TIFF16) > space.getValue(PhotoFormat.TIFF8) && space.getValue(PhotoFormat.TIFF8) > space.getValue(PhotoFormat.JPEG), "$space")
        assertEquals(PhotoFormat.TIFF16, c.summary.value.photoFormat)
        val sixteenText = c.summary.value.bitDepthText

        c.choosePhotoFormat(PhotoFormat.TIFF8)
        assertEquals(PhotoFormat.TIFF8, c.summary.value.photoFormat)
        assertTrue(c.summary.value.bitDepthText.contains("8-bit final") && c.summary.value.bitDepthText != sixteenText)
        assertFalse(c.summary.value.bitDepthWarning!!.contains("Photoshop"), "someone who chose 8-bit is not told to install Photoshop")
        c.choosePhotoFormat(PhotoFormat.JPEG)
        assertTrue(c.summary.value.bitDepthText.contains("JPEG"))

        // The engine is asked for the chosen format only, once its check has been made.
        r.session.runEngineCheck()!!.join()
        r.engines.refresh()
        synchronized(asked) { asked.clear() }
        c.start()!!.join()
        assertEquals(3, assertIs<ExportRun.Finished>(c.run.value).frames)
        assertTrue(asked.isNotEmpty() && asked.all { it == PhotoFormat.JPEG }, "$asked")
    }

    @Test fun aFormatTheEngineCannotMakeIsDisabledWithItsReasonAndTheDefaultFollowsTheEngine() = runBlocking {
        val r = rig {
            photos("a.ARW", "b.ARW")
            facts = noPhotoshop()
            formats = { setOf(PhotoFormat.TIFF8, PhotoFormat.JPEG) }
        }
        r.session.importFolder(r.source).join()
        val c = controllerFor(r)
        val s = c.summary.value
        val sixteen = s.formatChoices.first { it.format == PhotoFormat.TIFF16 }
        assertFalse(sixteen.available)
        assertEquals("16-bit needs Photoshop", sixteen.unavailable)
        assertTrue(s.formatChoices.filter { it.format != PhotoFormat.TIFF16 }.all { it.available })
        assertEquals(PhotoFormat.TIFF8, s.photoFormat, "the default without a 16-bit route")
        assertNull(s.formatNotice)
        // With nothing chosen the engine's own 8-bit note, including Photoshop, still shows.
        assertTrue(s.bitDepthWarning!!.contains("Photoshop"))

        // A remembered 16-bit choice cannot be used: the default is used and it is said.
        c.update { it.copy(photoFormat = PhotoFormat.TIFF16) }
        assertEquals(PhotoFormat.TIFF8, c.summary.value.photoFormat)
        assertTrue(c.summary.value.formatNotice!!.contains("16-bit TIFF") && c.summary.value.formatNotice!!.contains("8-bit TIFF"))
        // Choosing JPEG works, and is not told to install Photoshop.
        c.choosePhotoFormat(PhotoFormat.JPEG)
        assertEquals(PhotoFormat.JPEG, c.summary.value.photoFormat)
        assertFalse(c.summary.value.bitDepthWarning!!.contains("Photoshop"))
        OffscreenRenderer.render("export-format-disabled", 700, 1100) { KeylapseTheme { ExportOverlay(c) } }
    }

    @Test fun theChoiceIsRememberedInTheProjectWithoutAnUndoStep() = runBlocking {
        val (r, c) = opened(3)
        assertNull(r.app.sequence.value!!.project.exportPhotoFormat)
        val steps = r.app.history.value!!.labels.size
        c.choosePhotoFormat(PhotoFormat.TIFF8)
        assertEquals("TIFF8", r.app.sequence.value!!.project.exportPhotoFormat)
        assertEquals(steps, r.app.history.value!!.labels.size, "not an edit")
        // An edit and its undo leave the remembered choice alone.
        r.app.execute(EditCommand.ChangeBaseValue(ControlKey("exposure", InterpolationKind.LINEAR, SettingValue.Numeric(0.0)), SettingValue.Numeric(0.5)))
        r.app.undo()
        assertEquals("TIFF8", r.app.sequence.value!!.project.exportPhotoFormat)
        // A fresh controller (the dialog opened again) starts from it.
        val again = ExportController(r.scope, r.session, kotlinx.coroutines.Dispatchers.IO, home = r.root.resolve("home"))
        again.open()
        assertEquals(PhotoFormat.TIFF8, again.form.value.photoFormat)
    }

    @Test fun aContinuedExportKeepsItsOwnFormat() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val asked = ArrayList<PhotoFormat>()
        val (r, c) = opened(30) {
            var calls = 0
            encoder.beforeEncode = { if (++calls == 2) { gate.complete(Unit); awaitCancellation() } }
            onFinals = { f -> synchronized(asked) { asked += f } }
        }
        r.session.runEngineCheck()!!.join()
        r.engines.refresh()
        synchronized(asked) { asked.clear() }
        c.choosePhotoFormat(PhotoFormat.JPEG)
        val job = c.start()!!
        gate.await()
        c.stopForQuit()
        job.join()
        r.encoder.beforeEncode = {}
        val again = controllerFor(r)
        again.choosePhotoFormat(PhotoFormat.TIFF8) // the dialog now shows another one
        again.checkForResume()
        assertEquals(PhotoFormat.JPEG, assertNotNull(again.resumeOffer.value).form.photoFormat)
        again.resume()!!.join()
        assertIs<ExportRun.Finished>(again.run.value, again.diagnostics())
        assertTrue(asked.all { it == PhotoFormat.JPEG }, "$asked")
        assertEquals(PhotoFormat.JPEG, again.form.value.photoFormat)
    }

    @Test fun theRunKnowsItsStagesAndDiagnosticsNameTheStageWhileJoiningOrCompressing() = runBlocking {
        for (compress in listOf(false, true)) {
            val gate = CompletableDeferred<Unit>()
            val (r, c) = opened(30) {
                if (compress) encoder.beforeTranscode = { gate.complete(Unit); awaitCancellation() }
                else encoder.beforeJoin = { gate.complete(Unit); awaitCancellation() }
            }
            val job = c.start()!!
            gate.await()
            val wanted = if (compress) RenderStage.COMPRESS else RenderStage.JOIN
            until("the $wanted stage") { (c.run.value as? ExportRun.Running)?.stage?.stage == wanted }
            val running = c.run.value as ExportRun.Running
            // Sharing makes an HEVC video: all four stages, the earlier ones full, the frame count unchanged.
            assertEquals(listOf(RenderStage.DEVELOP, RenderStage.ENCODE, RenderStage.JOIN, RenderStage.COMPRESS), running.stages.map { it.stage })
            assertEquals(StageCount(RenderStage.DEVELOP, 30, 30), running.stages[0])
            assertEquals(StageCount(RenderStage.ENCODE, 30, 30), running.stages[1])
            assertEquals(30, running.done)
            assertEquals(1f, running.fraction)
            // The dialog and the strip name the stage, never only "30 of 30".
            val line = ExportController.progressLine(running)
            assertEquals(if (compress) "compressing for sharing" else "joining and checking video", line)
            assertEquals(line, ExportController.headline(running))
            assertNull(running.stageFraction, "joining and compressing have no count")
            assertEquals(listOf(ExportRun.StageState.DONE, ExportRun.StageState.DONE) + (if (compress) listOf(ExportRun.StageState.DONE, ExportRun.StageState.WORKING) else listOf(ExportRun.StageState.WORKING, ExportRun.StageState.WAITING)),
                running.stages.map { running.stateOf(it) })
            OffscreenRenderer.render(if (compress) "export-compressing" else "export-joining", 700, 900) { KeylapseTheme { ExportOverlay(c) } }
            OffscreenRenderer.render(if (compress) "export-strip-compressing" else "export-strip-joining", 360, 60) { KeylapseTheme { ExportStrip(c) } }
            val text = c.diagnostics()
            assertTrue("stage ${wanted.name}" in text, text)
            c.cancel()
            job.join()
        }
    }

    @Test fun theDialogRendersOfflineForTheChoicesTheProgressAndTheQuitQuestion() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val (r, c) = opened(30) { encoder.beforeEncode = { if (gate.isCompleted.not()) { gate.complete(Unit); awaitCancellation() } } }
        val choices = OffscreenRenderer.render("export-choices", 700, 900) { KeylapseTheme { ExportOverlay(c) } }
        val closed = OffscreenRenderer.render("export-closed", 700, 900) { KeylapseTheme { androidx.compose.foundation.layout.Box(Modifier.fillMaxSize()) {} } }
        assertTrue(choices.pixel(350, 450) != closed.pixel(350, 450) || choices.pixel(100, 100) != closed.pixel(100, 100), "the dialog draws")
        // The photo format row: all three choices, one disabled with its reason, drawn without clipping.
        c.choosePhotoFormat(PhotoFormat.TIFF8)
        OffscreenRenderer.render("export-choices-format", 700, 1100) { KeylapseTheme { ExportOverlay(c) } }
        val job = c.start()!!
        gate.await()
        until("running") { c.run.value is ExportRun.Running }
        OffscreenRenderer.render("export-progress", 700, 900) { KeylapseTheme { ExportOverlay(c) } }
        c.requestQuit()
        OffscreenRenderer.render("export-quit", 700, 900) { KeylapseTheme { ExportOverlay(c) } }
        c.stayOpen()
        c.cancel()
        job.join()
    }

    // ---- saving the photos ----

    private fun ExportController.saving(r: TestRig, save: SaveMode, name: String = "shots") =
        update { it.copy(save = save, photosFolder = r.root.resolve("out").toString(), photosName = name) }

    private fun photoNames(folder: Path) = Files.list(folder).use { s -> s.map { it.fileName.toString() }.sorted().toList() }

    @Test fun photosAloneAreSavedInANewFolderWithNoVideoAndNoVideoChoices() = runBlocking {
        val (r, c) = opened(30) { encoder.beforeEncode = { error("no video is made when only photos are saved") } }
        val before = r.sourceSnapshot()
        c.update { it.copy(folder = "", fileName = "") }
        c.saving(r, SaveMode.PHOTOS)
        val s = c.summary.value
        assertNull(s.size, "no video size")
        assertTrue(s.canStart, s.problems.toString())
        val bytes = s.formatChoices.associate { it.format to it.photoBytes!! }
        assertEquals(bytes.getValue(PhotoFormat.TIFF16), 2 * bytes.getValue(PhotoFormat.TIFF8))
        assertTrue(bytes.getValue(PhotoFormat.JPEG) < bytes.getValue(PhotoFormat.TIFF8))
        c.start()!!.join()
        val done = assertIs<ExportRun.Finished>(c.run.value, c.diagnostics())
        assertNull(done.file)
        val folder = r.root.resolve("out").toRealPath().resolve("shots")
        assertEquals(folder, done.photos)
        assertEquals((1..30).map { "shots_%05d.tif".format(it) }, photoNames(folder))
        assertFalse(Files.exists(folder.resolveSibling("shots.unfinished")))
        assertEquals(before, r.sourceSnapshot())
    }

    @Test fun bothSaveTheVideoAndThePhotosInEveryFormat() = runBlocking {
        for (format in PhotoFormat.entries) {
            val (r, c) = opened(6)
            c.saving(r, SaveMode.BOTH, "shots")
            c.choosePhotoFormat(format)
            c.start()!!.join()
            val done = assertIs<ExportRun.Finished>(c.run.value, c.diagnostics())
            assertTrue(Files.size(done.file!!) > 0)
            assertEquals(6, photoNames(done.photos!!).size)
            assertTrue(photoNames(done.photos!!).all { it.endsWith("." + format.extension) }, "$format")
        }
    }

    @Test fun theVideoChoiceKeepsNoPhotos() = runBlocking {
        val (r, c) = opened(6)
        c.start()!!.join()
        assertIs<ExportRun.Finished>(c.run.value)
        assertEquals(listOf("clip.mov"), photoNames(r.root.resolve("out")))
    }

    @Test fun anExistingOrSourceInsidePhotoFolderIsRefusedBeforeStarting() = runBlocking {
        val (r, c) = opened(3)
        val out = r.root.resolve("out")
        Files.createDirectories(out.resolve("shots"))
        Files.writeString(out.resolve("shots").resolve("mine.txt"), "mine")
        c.saving(r, SaveMode.PHOTOS)
        assertTrue(c.summary.value.problems.any { "already exists" in it }, c.summary.value.problems.toString())
        assertNull(c.start())
        assertEquals(listOf("mine.txt"), photoNames(out.resolve("shots")))
        c.update { it.copy(photosFolder = r.source.toString(), photosName = "new") }
        assertTrue(c.summary.value.problems.any { "photo folder" in it })
        val link = r.root.resolve("link")
        val linked = try { Files.createSymbolicLink(link, r.source); true } catch (_: Exception) { false }
        if (linked) {
            c.update { it.copy(photosFolder = link.toString(), photosName = "new") }
            assertTrue(c.summary.value.problems.any { "photo folder" in it }, "through a link")
        }
        c.update { it.copy(photosFolder = "", photosName = "") }
        assertTrue(c.summary.value.problems.any { "Choose a new folder for the photos" in it })
        assertEquals(0L, Files.list(r.source).use { s -> s.filter { it.fileName.toString() == "new" }.count() })
    }

    @Test fun tooLittleSpaceForThePhotosIsSaidBeforeStarting() = runBlocking {
        val (r, c) = opened(30)
        c.saving(r, SaveMode.PHOTOS)
        assertTrue(c.summary.value.canStart, c.summary.value.problems.toString())
        r.freeBytes = 1_000
        c.recompute()
        assertTrue(c.summary.value.problems.any { "disk space" in it }, c.summary.value.problems.toString())
        assertFalse(c.summary.value.canStart)
    }

    @Test fun aFailedFrameLeavesAnIncompletePhotoSetUnderItsTemporaryName() = runBlocking {
        val (r, c) = opened(30) { onEngine = { it.inject(7, FakeEngine.Fault.FAIL_ALWAYS) } }
        c.saving(r, SaveMode.PHOTOS)
        c.start()!!.join()
        val result = assertIs<ExportRun.Incomplete>(c.run.value)
        assertEquals(listOf(7), result.missing.map { it.index })
        val out = r.root.resolve("out").toRealPath()
        assertEquals(out.resolve("shots.unfinished"), result.photos)
        assertEquals(29, photoNames(out.resolve("shots.unfinished")).size)
        assertFalse("shots_00007.tif" in photoNames(out.resolve("shots.unfinished")))
        assertFalse(Files.exists(out.resolve("shots")))
    }

    @Test fun aStoppedExportKeepsTheChoiceAndRedoesAChunkWhosePhotoWentMissing() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val (r, c) = opened(30) {
            var calls = 0
            encoder.beforeEncode = { if (++calls == 2) { gate.complete(Unit); awaitCancellation() } }
        }
        c.saving(r, SaveMode.BOTH)
        val job = c.start()!!
        gate.await()
        c.stopForQuit()
        job.join()
        val out = r.root.resolve("out").toRealPath()
        assertEquals(25, photoNames(out.resolve("shots.unfinished")).size)
        Files.delete(out.resolve("shots.unfinished").resolve("shots_00010.tif"))

        r.encoder.beforeEncode = {}
        val again = controllerFor(r)
        again.checkForResume()
        val offer = assertNotNull(again.resumeOffer.value)
        assertEquals(SaveMode.BOTH, offer.form.save)
        assertEquals("shots", offer.form.photosName)
        again.resume()!!.join()
        val done = assertIs<ExportRun.Finished>(again.run.value, again.diagnostics())
        assertEquals(out.resolve("shots"), done.photos)
        assertEquals((1..30).map { "shots_%05d.tif".format(it) }, photoNames(out.resolve("shots")))
        assertTrue(Files.size(done.file!!) > 0)
    }

    @Test fun theDialogOffersTheSaveChoiceAndDrawsOfflineForEachChoice() = runBlocking {
        val (r, c) = opened(30)
        for (save in SaveMode.entries) {
            c.saving(r, save)
            OffscreenRenderer.render("export-save-${save.cliName}", 700, 1200) { KeylapseTheme { ExportOverlay(c) } }
        }
    }

    // ---- several engines in one go ----

    private val exposure = ControlKey("exposure", InterpolationKind.LINEAR, SettingValue.Numeric(0.0))
    private val rt = "rawtherapee"
    private val adobe = "adobe"

    /** A sequence with two engines set up (RawTherapee active, one keyframe each, with different values) and both ticked. */
    private suspend fun twoEngines(n: Int = 30, block: TestRig.() -> Unit = {}): Pair<TestRig, ExportController> {
        val r = rig { photos(*names(n)); facts = bothEngines; block() }
        r.session.importFolder(r.source).join()
        r.app.execute(EditCommand.AddKeyframe(exposure, 2, SettingValue.Numeric(1.0)))
        r.engines.choose(EngineKind.ADOBE)
        assertEquals(io.github.brianm998.keylapse.app.state.SwitchOutcome.Switched, r.engines.confirmSwitch())
        r.app.execute(EditCommand.ChangeKeyframe("exposure", 2, SettingValue.Numeric(2.0)))
        r.engines.choose(EngineKind.RAWTHERAPEE)
        val c = controllerFor(r)
        c.toggleEngine(adobe)
        return r to c
    }

    // ---- finals made with Lightroom Classic ----

    private fun mac(photoshop: Boolean, lightroom: Boolean, rawTherapee: Boolean = false) = EngineFacts(
        HostSystem.MACOS, rawTherapeeInstalled = rawTherapee, dngConverterInstalled = true,
        photoshopInstalled = photoshop, photoshopWorking = photoshop, lightroomInstalled = lightroom,
    )

    private val lr = FinalsProgram.LIGHTROOM

    @Test fun theProgramForTheFinalsIsAskedOnlyWhenLightroomIsInstalledAndTheAdobeEngineExports() = runBlocking {
        for (photoshop in listOf(true, false)) for (lightroom in listOf(true, false)) {
            val (_, c) = opened(3) {
                facts = mac(photoshop, lightroom)
                // DNG Converter alone has no 16-bit format.
                formats = { if (it.isEightBitFinal) setOf(PhotoFormat.TIFF8, PhotoFormat.JPEG) else null }
            }
            val name = "export-finals-${if (photoshop) "ps" else "nops"}-${if (lightroom) "lr" else "nolr"}"
            val s = c.summary.value
            OffscreenRenderer.render(name, 700, 800, scrolledToEnd = true) { KeylapseTheme { ExportOverlay(c) } }
            if (!lightroom) {
                assertTrue(s.finalsChoices.isEmpty())
                if (!photoshop) assertTrue(s.bitDepthWarning!!.contains("Install Photoshop"))
                continue
            }
            assertEquals(listOf(if (photoshop) "Photoshop" else "DNG Converter", "Lightroom Classic (experimental)"), s.finalsChoices.map { it.title })
            assertEquals(listOf(true, false), s.finalsChoices.map { it.selected }, "Lightroom is never the default")
            assertEquals(if (photoshop) "Photoshop" else null, s.engines.single().opens)
            if (!photoshop) {
                assertTrue(s.bitDepthWarning!!.contains("Choose Lightroom Classic above"), s.bitDepthWarning)
                assertEquals("16-bit needs Photoshop or Lightroom Classic", s.formatChoices.first { it.format == PhotoFormat.TIFF16 }.unavailable)
            }
            c.chooseFinals(lr)
            val chosen = c.summary.value
            assertEquals("Lightroom", chosen.engines.single().opens)
            assertTrue(chosen.finalsNotice!!.contains("Quit Lightroom Classic"))
            assertTrue(chosen.bitDepthWarning!!.contains("Lightroom Classic 16.1 has not been checked"), chosen.bitDepthWarning)
            assertEquals(PhotoFormat.TIFF16, chosen.photoFormat)
            assertTrue(chosen.formatChoices.all { it.unavailable == null })
            assertTrue(chosen.canStart, chosen.problems.toString())
            OffscreenRenderer.render("$name-chosen", 700, 800, scrolledToEnd = true) { KeylapseTheme { ExportOverlay(c) } }
        }
        val (_, other) = opened(3) { facts = mac(photoshop = false, lightroom = true, rawTherapee = true) }
        assertTrue(other.summary.value.finalsChoices.isEmpty(), "RawTherapee makes its own finals")
    }

    @Test fun lightroomMakesTheFinalsInOneRunUnderItsOwnCheckAndIsNoEngineUpdate() = runBlocking {
        val (r, c) = opened(3) { facts = mac(photoshop = true, lightroom = true) }
        val engine = r.app.sequence.value!!.project.engine
        c.chooseFinals(lr)
        c.start()!!.join()
        assertIs<ExportRun.Finished>(c.run.value, "${c.run.value}")
        assertEquals(1, r.lightroom.runs.get(), "the check and the render are one run, so the catalog is reopened once")
        assertEquals(1, r.lightroom.ended.get())
        val store = VerificationStore(r.wiring.verificationFolder)
        assertTrue(store.isVerified16Bit("adobe-lightroom", "16.1"))
        assertNull(store.lookup(engine.id, engine.version), "Photoshop was not checked")
        assertEquals(engine, r.app.sequence.value!!.project.engine)
        for (choice in listOf(null, lr, null)) {
            c.chooseFinals(choice)
            val status = r.engines.refresh()
            assertNull(status.versionChange)
            assertEquals(BitDepth.NotChecked, status.bitDepth, "the Engine panel still shows Photoshop's own state")
            c.recompute()
            assertEquals(choice != null, c.summary.value.bitDepthText.startsWith("Final bit depth: 16-bit"), c.summary.value.bitDepthText)
        }
        // Lightroom is not used for an export with Photoshop.
        c.update { it.copy(fileName = "second.mov") }
        c.start()!!.join()
        assertIs<ExportRun.Finished>(c.run.value)
        assertEquals(1, r.lightroom.runs.get())
    }

    @Test fun theProgramIsRememberedInTheProjectAndIsNotAnUndoStep() = runBlocking {
        val (r, c) = opened(3) { facts = mac(photoshop = true, lightroom = true) }
        assertNull(r.app.sequence.value!!.project.exportFinals)
        r.app.execute(EditCommand.AddKeyframe(exposure, 2, SettingValue.Numeric(1.0)))
        c.chooseFinals(lr)
        r.app.undo()
        assertEquals("lightroom", r.app.sequence.value!!.project.exportFinals)
        val again = controllerFor(r)
        assertEquals(lr, again.form.value.finals)
        // Without Lightroom the engine's own program is used, and the dialog says so. The choice stays.
        r.facts = mac(photoshop = true, lightroom = false)
        r.engines.refresh()
        again.recompute()
        assertTrue(again.summary.value.finalsChoiceNotice!!.contains("so Photoshop makes the finals"))
        assertEquals("Photoshop", again.summary.value.engines.single().opens)
        again.start()!!.join()
        assertIs<ExportRun.Finished>(again.run.value, "${again.run.value}")
        assertEquals(0, r.lightroom.runs.get())
        assertEquals("lightroom", r.app.sequence.value!!.project.exportFinals)
    }

    /** An export with [finals] stopped after its first finished chunk. */
    private suspend fun stopped(finals: FinalsProgram?): TestRig {
        val gate = CompletableDeferred<Unit>()
        val (r, c) = opened(30) {
            facts = mac(photoshop = true, lightroom = true)
            var calls = 0
            encoder.beforeEncode = { if (++calls == 2) { gate.complete(Unit); awaitCancellation() } }
        }
        c.chooseFinals(finals)
        val job = c.start()!!
        gate.await()
        c.cancel()
        job.join()
        // The job can have ended just before the cancel shows, and then join does not wait for it.
        until("the cancel to show") { c.run.value is ExportRun.Cancelled }
        assertTrue(assertIs<ExportRun.Cancelled>(c.run.value).canContinue)
        assertTrue(c.programNotes.value.isEmpty(), "the note about stopping goes when it has stopped")
        r.encoder.beforeEncode = {}
        return r
    }

    @Test fun aStoppedExportGoesOnWithTheProgramItBeganWith() = runBlocking {
        for (began in listOf(lr, null)) {
            val r = stopped(began)
            val runs = r.lightroom.runs.get()
            val c = controllerFor(r)
            // The dialog now shows the other program; the stopped export keeps its own.
            c.chooseFinals(if (began == null) lr else null)
            c.checkForResume()
            val offer = assertNotNull(c.resumeOffer.value)
            assertEquals(began, offer.form.finals)
            assertEquals(began != null, "Lightroom Classic" in offer.text)
            c.resume(offer)!!.join()
            assertIs<ExportRun.Finished>(c.run.value, "${c.run.value}")
            assertTrue(c.diagnostics().contains("Continuing: 1 chunks"), c.diagnostics())
            assertEquals(runs + if (began != null) 1 else 0, r.lightroom.runs.get())
        }
    }

    @Test fun anExportStoppedWithOneProgramIsNeverContinuedWithTheOther() = runBlocking {
        for (began in listOf(lr, null)) {
            val r = stopped(began)
            val request = Files.walk(r.root.resolve("work")).use { s -> s.filter { it.fileName.toString() == "export-request-adobe.properties" }.toList().single() }
            val lines = Files.readAllLines(request)
            Files.write(request, if (began != null) lines.filter { !it.startsWith("finals=") } else lines + "finals=lightroom")
            val c = controllerFor(r)
            c.checkForResume()
            assertNull(c.resumeOffer.value, "the chunks were made by the other program")
        }
        // Lightroom was removed since: nothing is made by Photoshop instead, and what is finished stays.
        val r = stopped(lr)
        r.facts = mac(photoshop = true, lightroom = false)
        val c = controllerFor(r)
        c.checkForResume()
        c.resume()!!.join()
        assertTrue(assertIs<ExportRun.Failed>(c.run.value).reason.contains("cannot be used on this machine now"))
        r.facts = mac(photoshop = true, lightroom = true)
        c.checkForResume()
        // The failed result is still on screen; the export can be continued once Lightroom is back.
        assertNotNull(c.resumeOffer.value)
        c.resume()!!.join()
        assertIs<ExportRun.Finished>(c.run.value, "${c.run.value}")
    }

    @Test fun afterACrashTheUsersCatalogIsOfferedOnceAndWhatLightroomLeavesIsShown() = runBlocking {
        val theirs = Path.of("My Catalog.lrcat")
        val (r, c) = opened(3) { facts = mac(photoshop = true, lightroom = true); lightroom.leftCatalog = theirs }
        c.close()
        c.tidyLightroom()!!.join()
        assertEquals(theirs, c.catalogOffer.value)
        OffscreenRenderer.render("export-catalog-offer", 700, 500) { KeylapseTheme { ExportOverlay(c) } }
        c.answerCatalogOffer(true)!!.join()
        assertEquals(listOf(theirs), r.lightroom.opened.toList())
        assertNull(c.catalogOffer.value)
        c.tidyLightroom()!!.join()
        assertNull(c.answerCatalogOffer(false))
        assertEquals(1, r.lightroom.opened.size)

        c.tidyLightroom()!!.join()
        c.open()
        c.update { it.copy(folder = r.root.resolve("out").toString(), fileName = "clip.mov") }
        c.chooseFinals(lr)
        r.encoder.beforeEncode = { r.lightroom.messages.tell("Open your catalog yourself.") }
        c.start()!!.join()
        assertIs<ExportRun.Finished>(c.run.value, "${c.run.value}")
        assertNull(c.catalogOffer.value, "the export opened it")
        assertEquals(listOf("Open your catalog yourself."), c.programNotes.value)
        assertTrue("Open your catalog yourself." in c.diagnostics())
        OffscreenRenderer.render("export-finals-message", 700, 500) { KeylapseTheme { ExportOverlay(c) } }
        c.close()
        c.open()
        assertTrue(c.programNotes.value.isEmpty(), "it belonged to that export")
    }

    @Test fun withTwoEnginesOnlyAdobesFinalsComeFromLightroom() = runBlocking {
        val (r, c) = twoEngines(3) { facts = bothEngines.copy(lightroomInstalled = true) }
        c.chooseFinals(lr)
        assertEquals(mapOf(rt to null, adobe to "Lightroom"), c.summary.value.engines.associate { it.id to it.opens })
        OffscreenRenderer.render("export-finals-two-engines", 700, 800, scrolledToEnd = true) { KeylapseTheme { ExportOverlay(c) } }
        c.start()!!.join()
        assertTrue(assertIs<ExportRun.Results>(c.run.value).allFinished, "${c.run.value}")
        assertEquals(1, r.lightroom.runs.get())
        val store = VerificationStore(r.wiring.verificationFolder)
        assertTrue(store.isVerified16Bit("adobe-lightroom", "16.1") && store.isVerified16Bit(rt, r.version))
    }

    // ---- the deflicker warning ----

    private fun measured(state: DeflickerState = DeflickerState.CONVERGED) =
        EditCommand.ApplyDeflicker(DeflickerLayer(mapOf(1 to 0.1)), DeflickerAnalysis(mapOf(1 to 0.1), Smoothing.Fixed(5), null, state))

    private fun ExportController.warnings() = summary.value.deflickerWarnings

    @Test fun theWarningAppearsAfterAnEditFollowingARunAndGoesOnRunningClearingOrUndo() = runBlocking {
        val (r, c) = opened(5) { }
        r.app.execute(EditCommand.AddKeyframe(exposure, 2, SettingValue.Numeric(1.0)))
        c.recompute()
        assertEquals("Deflicker has not been run, so flicker in the photos stays in the video.", c.warnings().single().text, "deflicker was never run")
        r.app.execute(measured())
        c.recompute()
        assertEquals(emptyList(), c.warnings(), "up to date")
        // The dialog is open: the edit is seen without anyone asking.
        r.app.execute(EditCommand.ChangeKeyframe("exposure", 2, SettingValue.Numeric(2.0)))
        until("the warning") { c.warnings().isNotEmpty() }
        val w = c.warnings().single()
        assertEquals(rt, w.engineId)
        assertTrue(w.canRun)
        assertTrue(w.text.startsWith("Deflicker is out of date"), w.text)
        assertTrue(c.summary.value.canStart, "a warning never stops the start")
        assertTrue(c.summary.value.problems.isEmpty())
        OffscreenRenderer.render("export-deflicker-stale", 700, 1300) { KeylapseTheme { ExportOverlay(c) } }
        r.app.undo()
        until("the warning to go after undo") { c.warnings().isEmpty() }
        r.app.redo()
        until("the warning again") { c.warnings().isNotEmpty() }
        r.app.execute(EditCommand.ClearDeflicker)
        until("the warning to go after clear") { c.warnings().isEmpty() }
        r.app.execute(measured())
        r.app.execute(EditCommand.ChangeBaseValue(exposure, SettingValue.Numeric(0.5)))
        until("the warning after a base value edit") { c.warnings().isNotEmpty() }
        r.app.execute(measured(DeflickerState.BEST_EFFORT))
        until("no warning for a fresh best-effort result") { c.warnings().isEmpty() }
        // Start works with the warning showing.
        r.app.execute(EditCommand.ChangeKeyframe("exposure", 2, SettingValue.Numeric(3.0)))
        until("the warning before the start") { c.warnings().isNotEmpty() }
        c.start()!!.join()
        assertIs<ExportRun.Finished>(c.run.value, c.diagnostics())
    }

    @Test fun runDeflickerClosesTheDialogStartsARunAndKeepsTheChoices() = runBlocking {
        val (r, c) = opened(6)
        r.app.execute(EditCommand.AddKeyframe(exposure, 2, SettingValue.Numeric(1.0)))
        r.app.execute(measured())
        r.app.execute(EditCommand.ChangeKeyframe("exposure", 2, SettingValue.Numeric(2.0)))
        c.update { it.copy(fileName = "mine.mov", first = 2) }
        until("the warning") { c.warnings().isNotEmpty() }
        assertTrue(c.dialogOpen.value)
        val job = assertNotNull(c.runDeflicker())
        assertFalse(c.dialogOpen.value)
        job.join()
        assertNotNull(r.app.sequence.value!!.project.analysis, r.app.deflicker.controls.value.message)
        assertNotEquals(DeflickerState.STALE, r.app.sequence.value!!.project.analysis!!.state)
        c.open()
        assertEquals("mine.mov", c.form.value.fileName)
        assertEquals(2, c.form.value.first)
        assertEquals(emptyList(), c.warnings())
    }

    @Test fun withTwoEnginesOnlyTheOutOfDateOneIsNamedAndOnlyTheActiveOneHasAButton() = runBlocking {
        val (r, c) = twoEngines(5)
        // RawTherapee, the active one, has a fresh result. Adobe's own record gets a result and then an edit.
        r.app.execute(measured())
        r.engines.choose(EngineKind.ADOBE)
        r.engines.confirmSwitch()
        r.app.execute(measured())
        r.app.execute(EditCommand.ChangeKeyframe("exposure", 2, SettingValue.Numeric(2.5)))
        r.engines.choose(EngineKind.RAWTHERAPEE)
        r.engines.confirmSwitch()
        c.recompute()
        val w = c.warnings().single()
        assertEquals(adobe, w.engineId)
        assertFalse(w.canRun)
        assertTrue(w.text.startsWith("Adobe Photoshop") || w.text.contains("switch to"), w.text)
        assertTrue(c.summary.value.canStart, c.summary.value.problems.toString())
        // Now the active one goes out of date as well: it, and only it, has the button.
        r.app.execute(measured())
        r.app.execute(EditCommand.ChangeKeyframe("exposure", 2, SettingValue.Numeric(1.5)))
        c.recompute()
        assertEquals(listOf(rt to true, adobe to false), c.warnings().map { it.engineId to it.canRun })
        OffscreenRenderer.render("export-deflicker-two-engines", 700, 1500) { KeylapseTheme { ExportOverlay(c) } }
        // Unticked engines are not named.
        c.toggleEngine(adobe)
        assertEquals(listOf(rt), c.warnings().map { it.engineId })
    }

    // ---- the deflicker line ----

    private fun ExportController.line() = summary.value.engines.single().deflickerText

    private fun ExportController.warnedAboutDeflicker() = summary.value.deflickerWarnings

    @Test fun theDeflickerLineSaysWhatTheExportWillDoInEveryCase() = runBlocking {
        val (r, c) = opened(5) { }
        r.app.execute(EditCommand.AddKeyframe(exposure, 2, SettingValue.Numeric(1.0)))
        c.recompute()
        assertNull(c.line(), "the notice already says it")
        assertTrue(c.warnings().single().canRun)
        assertTrue(c.summary.value.canStart)
        // A one-frame range has nothing to correct: no notice.
        c.update { it.copy(first = 2, last = 2) }
        c.recompute()
        assertEquals(emptyList(), c.warnings())
        c.update { it.copy(first = 1, last = 0) }
        c.recompute()
        OffscreenRenderer.render("export-deflicker-never-run", 700, 1300) { KeylapseTheme { ExportOverlay(c) } }

        r.app.execute(measured())
        c.recompute()
        assertEquals("Deflicker: applied.", c.line())
        r.app.execute(measured(DeflickerState.BEST_EFFORT))
        c.recompute()
        assertEquals("Deflicker: applied. It did not fully converge, so the best correction is used.", c.line())

        assertEquals("Deflicker: applied.", ExportController.deflickerLineOf(true, null), "offsets without an analysis")
        assertEquals("Deflicker: applied, but measured before your last edits.", ExportController.deflickerLineOf(true, DeflickerAnalysis(mapOf(1 to 0.1), Smoothing.Fixed(5), null, DeflickerState.STALE)))

        r.app.execute(EditCommand.ApplyDeflicker(DeflickerLayer(), DeflickerAnalysis(mapOf(1 to 0.0), Smoothing.Fixed(5), null, DeflickerState.CONVERGED)))
        c.recompute()
        val none = c.line()!!
        assertTrue(none.contains("was run") && none.contains("no correction"), none)
        assertFalse(none.contains("not applied") || none.contains("not been run"), none)
        assertTrue(c.summary.value.canStart)
    }

    @Test fun anOutOfDateResultIsSaidOnceInTheChoicesAndTheLineKeepsTheFactInTheRunningView() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val (r, c) = opened(30) {
            var calls = 0
            encoder.beforeEncode = { if (++calls == 1) gate.complete(Unit) }
        }
        r.app.execute(EditCommand.AddKeyframe(exposure, 2, SettingValue.Numeric(1.0)))
        r.app.execute(measured())
        r.app.execute(EditCommand.ChangeKeyframe("exposure", 2, SettingValue.Numeric(2.0)))
        c.recompute()
        assertEquals(1, c.warnedAboutDeflicker().size)
        assertNull(c.line(), "the warning already says it")
        assertTrue(c.summary.value.canStart)
        val job = c.start()!!
        gate.await()
        val line = (c.run.value as ExportRun.Running).deflicker
        assertEquals("Deflicker: applied, but measured before your last edits.", line)
        assertTrue(c.diagnostics().contains(line!!))
        // Clearing deflicker and running it again meanwhile change nothing in the running view.
        r.app.execute(EditCommand.ClearDeflicker)
        assertEquals(line, (c.run.value as? ExportRun.Running)?.deflicker ?: line)
        job.join()
        assertIs<ExportRun.Finished>(c.run.value, c.diagnostics())
    }

    @Test fun clearingDeflickerDuringAnExportDoesNotChangeTheRunningLine() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val (r, c) = opened(30) {
            var calls = 0
            encoder.beforeEncode = { if (++calls == 1) { gate.complete(Unit); runBlocking { release.await() } } }
        }
        r.app.execute(measured())
        c.recompute()
        assertEquals("Deflicker: applied.", c.line())
        val job = c.start()!!
        gate.await()
        r.app.execute(EditCommand.ClearDeflicker)
        val running = c.run.value as ExportRun.Running
        assertEquals("Deflicker: applied.", running.deflicker)
        OffscreenRenderer.render("export-deflicker-running", 700, 900) { KeylapseTheme { ExportOverlay(c) } }
        release.complete(Unit)
        job.join()
        assertIs<ExportRun.Finished>(c.run.value, c.diagnostics())
    }

    @Test fun neverRunNoticeGoesAfterARunAndStartStillWorks() = runBlocking {
        val (r, c) = opened(5) { }
        c.recompute()
        assertEquals("Deflicker has not been run, so flicker in the photos stays in the video.", c.warnings().single().text)
        assertTrue(c.summary.value.canStart)
        c.start()!!.join()
        assertIs<ExportRun.Finished>(c.run.value, c.diagnostics())
        r.app.execute(measured())
        c.recompute()
        assertEquals(emptyList(), c.warnings())
    }

    @Test fun withTwoTickedEnginesEachShowsItsOwnDeflickerState() = runBlocking {
        val (r, c) = twoEngines(5)
        r.engines.choose(EngineKind.ADOBE)
        r.engines.confirmSwitch()
        r.app.execute(measured())
        r.engines.choose(EngineKind.RAWTHERAPEE)
        r.engines.confirmSwitch()
        c.recompute()
        assertEquals(
            listOf(rt to null, adobe to "Deflicker: applied."),
            c.summary.value.engines.map { it.id to it.deflickerText },
        )
        assertEquals(listOf(rt to true), c.warnings().map { it.engineId to it.canRun })
        assertTrue(c.warnings().single().text.startsWith("RawTherapee: Deflicker has not been run"), c.warnings().single().text)
        assertTrue(c.summary.value.canStart, c.summary.value.problems.toString())
        OffscreenRenderer.render("export-deflicker-two-engines-lines", 700, 1500) { KeylapseTheme { ExportOverlay(c) } }
        // The active engine goes out of date: its line gives way to the warning, Adobe's stays.
        r.app.execute(measured())
        r.app.execute(EditCommand.ChangeKeyframe("exposure", 2, SettingValue.Numeric(1.5)))
        c.recompute()
        assertEquals(listOf(rt to null, adobe to "Deflicker: applied."), c.summary.value.engines.map { it.id to it.deflickerText })
    }

    private fun ExportRun.results(): List<EngineResult> = assertIs<ExportRun.Results>(this).results

    private fun out(r: TestRig, name: String): Path = r.root.resolve("out").toRealPath().resolve(name)

    @Test fun theDialogListsSetUpEnginesOnlyWhenThereAreTwoAndTheActiveOneIsTicked() = runBlocking {
        val (_, one) = opened(3)
        assertEquals(emptyList(), one.summary.value.engineChoices)
        assertEquals(1, one.summary.value.engines.size)

        val (r, c) = twoEngines(3)
        val fresh = controllerFor(r)
        assertEquals(listOf(rt to true, adobe to false), fresh.summary.value.engineChoices.map { it.id to it.ticked })
        assertEquals(listOf(rt), fresh.summary.value.engines.map { it.id })
        assertEquals("clip.mov", fresh.summary.value.destination!!.fileName.toString(), "one ticked engine: the name is used as typed")
        // Ticking both: base name plus the engine id, one line for each with its depth and warnings.
        val s = c.summary.value
        assertEquals(listOf(rt to true, adobe to true), s.engineChoices.map { it.id to it.ticked })
        assertEquals(listOf("clip-rawtherapee.mov", "clip-adobe.mov"), s.engines.map { it.destination!!.fileName.toString() })
        assertTrue(s.engines.all { it.bitDepthText.isNotEmpty() && it.bitDepthWarning != null })
        assertTrue(s.canStart, s.problems.toString())
        assertEquals(2 * c.summary.value.engines.first().estimatedBytes, s.estimatedBytes)
        c.toggleEngine(rt)
        assertEquals(listOf(adobe), c.summary.value.engines.map { it.id })
        c.toggleEngine(adobe)
        assertFalse(c.summary.value.canStart)
        assertTrue(c.summary.value.problems.any { "Tick at least one engine" in it })
        OffscreenRenderer.render("export-two-engines", 700, 1400) { KeylapseTheme { ExportOverlay(c) } }
    }

    @Test fun oneStartMakesTwoSeparateOutputsEachFromItsOwnSettings() = runBlocking {
        val seen = HashMap<String, HashMap<Int, SettingValue?>>()
        val (r, c) = twoEngines(30) {
            onJobsBy = { id, jobs -> if (jobs.first().index > 0) synchronized(seen) { jobs.forEach { seen.getOrPut(id) { HashMap() }[it.index] = it.settings[FakeEngine.EXPOSURE_KEY] } } }
        }
        val before = r.sourceSnapshot()
        c.saving(r, SaveMode.BOTH, "shots")
        c.start()!!.join()
        val results = c.run.value.results()
        assertTrue(assertIs<ExportRun.Results>(c.run.value).allFinished, c.diagnostics())
        assertEquals(listOf(rt, adobe), results.map { it.engine })
        assertEquals(listOf(out(r, "clip-rawtherapee.mov"), out(r, "clip-adobe.mov")), results.map { it.file })
        assertEquals(listOf(out(r, "shots-rawtherapee"), out(r, "shots-adobe")), results.map { it.photos })
        results.forEach {
            assertTrue(Files.size(it.file!!) > 0)
            assertEquals((1..30).map { n -> "${it.photos!!.fileName}_%05d.tif".format(n) }, photoNames(it.photos!!))
        }
        assertEquals(setOf(1.0), seen.getValue(rt).values.map { (it as SettingValue.Numeric).value }.toSet())
        assertEquals(setOf(2.0), seen.getValue(adobe).values.map { (it as SettingValue.Numeric).value }.toSet())
        assertEquals(before, r.sourceSnapshot())
        c.checkForResume()
        assertTrue(c.resumeOffers.value.isEmpty())
        OffscreenRenderer.render("export-two-engines-done", 700, 900) { KeylapseTheme { ExportOverlay(c) } }
    }

    @Test fun oneEngineFailingDoesNotStopTheNextAndTheEndSaysSo() = runBlocking {
        var current = ""
        val (r, c) = twoEngines(30) {
            onJobsBy = { id, _ -> current = id }
            encoder.beforeEncode = { if (current == rt) error("the encoder broke") }
        }
        c.start()!!.join()
        val end = assertIs<ExportRun.Results>(c.run.value)
        assertFalse(end.allFinished)
        assertEquals(EngineResult.State.FAILED, end.results.first { it.engine == rt }.state)
        assertEquals(EngineResult.State.FINISHED, end.results.first { it.engine == adobe }.state)
        assertTrue(Files.size(out(r, "clip-adobe.mov")) > 0)
        assertFalse(Files.exists(out(r, "clip-rawtherapee.mov")))
        assertTrue(end.results.first().text.contains("failed"))
        OffscreenRenderer.render("export-two-engines-failed", 700, 900) { KeylapseTheme { ExportOverlay(c) } }
    }

    @Test fun anIncompleteEngineDoesNotStopTheNextAndIsNeverCalledFinished() = runBlocking {
        val (r, c) = twoEngines(30) { onEngine = { if (it.id == rt) it.inject(7, FakeEngine.Fault.FAIL_ALWAYS) } }
        c.start()!!.join()
        val end = assertIs<ExportRun.Results>(c.run.value)
        assertFalse(end.allFinished)
        val first = end.results.first { it.engine == rt }
        assertEquals(EngineResult.State.INCOMPLETE, first.state)
        assertEquals(listOf(7), first.missing.map { it.index })
        assertTrue(first.text.contains("INCOMPLETE"))
        assertEquals(EngineResult.State.FINISHED, end.results.first { it.engine == adobe }.state)
        assertFalse(Files.exists(out(r, "clip-rawtherapee.mov")), "nothing is written to the destination for the incomplete one")
        assertTrue(Files.size(out(r, "clip-adobe.mov")) > 0)
        OffscreenRenderer.render("export-two-engines-incomplete", 700, 900) { KeylapseTheme { ExportOverlay(c) } }
    }

    @Test fun cancelDuringTheFirstEngineStopsItAndTheRestAndContinueMakesBoth() = runBlocking {
        var current = ""
        val gate = CompletableDeferred<Unit>()
        var calls = 0
        val (r, c) = twoEngines(30) {
            onJobsBy = { id, _ -> current = id }
            encoder.beforeEncode = { if (current == rt && ++calls == 2) { gate.complete(Unit); awaitCancellation() } }
        }
        val job = c.start()!!
        gate.await()
        c.cancel()
        job.join()
        until("the cancel to show") { c.run.value is ExportRun.Cancelled }
        val cancelled = assertIs<ExportRun.Cancelled>(c.run.value)
        assertTrue(cancelled.canContinue)
        assertEquals(listOf(rt to EngineResult.State.CANCELLED, adobe to EngineResult.State.NOT_STARTED), cancelled.results.map { it.engine to it.state })
        assertFalse(Files.exists(out(r, "clip-rawtherapee.mov")) || Files.exists(out(r, "clip-adobe.mov")))
        OffscreenRenderer.render("export-two-engines-cancelled", 700, 900) { KeylapseTheme { ExportOverlay(c) } }

        r.encoder.beforeEncode = {}
        c.resume()!!.join()
        assertTrue(assertIs<ExportRun.Results>(c.run.value).allFinished, c.diagnostics())
        assertTrue(Files.size(out(r, "clip-rawtherapee.mov")) > 0 && Files.size(out(r, "clip-adobe.mov")) > 0)
    }

    @Test fun cancelDuringTheSecondEngineKeepsTheFirstAndContinuesWithTheSecond() = runBlocking {
        var current = ""
        val gate = CompletableDeferred<Unit>()
        val (r, c) = twoEngines(30) {
            onJobsBy = { id, _ -> current = id }
            encoder.beforeEncode = { if (current == adobe) { gate.complete(Unit); awaitCancellation() } }
        }
        val job = c.start()!!
        gate.await()
        c.cancel()
        job.join()
        until("the cancel to show") { c.run.value is ExportRun.Cancelled }
        val cancelled = assertIs<ExportRun.Cancelled>(c.run.value)
        assertEquals(listOf(rt to EngineResult.State.FINISHED, adobe to EngineResult.State.CANCELLED), cancelled.results.map { it.engine to it.state })
        assertTrue(Files.size(out(r, "clip-rawtherapee.mov")) > 0, "the first engine's result stays")
        assertFalse(Files.exists(out(r, "clip-adobe.mov")))

        r.encoder.beforeEncode = {}
        val made = ArrayList<String>()
        r.onJobsBy = { id, jobs -> if (jobs.first().index > 0) synchronized(made) { made += id } }
        c.resume()!!.join()
        val end = assertIs<ExportRun.Results>(c.run.value)
        assertTrue(end.allFinished, c.diagnostics())
        assertEquals(setOf(adobe), made.toSet(), "the finished engine is not made again")
    }

    @Test fun afterQuittingContinueFinishesTheStoppedEngineThenThoseNotStarted() = runBlocking {
        var current = ""
        val gate = CompletableDeferred<Unit>()
        var calls = 0
        val seen = ArrayList<Pair<String, Int>>()
        val (r, c) = twoEngines(30) {
            onJobsBy = { id, _ -> current = id }
            encoder.beforeEncode = { if (current == rt && ++calls == 2) { gate.complete(Unit); awaitCancellation() } }
        }
        c.choosePhotoFormat(PhotoFormat.TIFF8)
        val job = c.start()!!
        gate.await()
        c.stopForQuit()
        job.join()

        r.encoder.beforeEncode = {}
        r.onJobsBy = { id, jobs -> if (jobs.first().index > 0) synchronized(seen) { jobs.forEach { seen += id to it.index } } }
        val again = controllerFor(r)
        again.choosePhotoFormat(PhotoFormat.JPEG) // the dialog now shows something else
        again.checkForResume()
        val offer = assertNotNull(again.resumeOffers.value.singleOrNull())
        assertEquals(rt, offer.engine)
        assertEquals(listOf(rt, adobe), offer.form.engines)
        assertEquals(PhotoFormat.TIFF8, offer.form.photoFormat)
        assertTrue(offer.text.contains("2 engines"))
        again.resume(offer)!!.join()
        val end = assertIs<ExportRun.Results>(again.run.value, again.diagnostics())
        assertTrue(end.allFinished)
        assertTrue(seen.none { it.first == rt && it.second <= 25 }, "the finished chunk is not made again: $seen")
        assertTrue(seen.any { it.first == rt && it.second == 30 } && seen.any { it.first == adobe })
        assertTrue(Files.size(out(r, "clip-rawtherapee.mov")) > 0 && Files.size(out(r, "clip-adobe.mov")) > 0)
        again.checkForResume()
        assertTrue(again.resumeOffers.value.isEmpty())
    }

    @Test fun quittingDuringTheSecondEngineLeavesTheFinishedOneAndContinuesOnlyTheSecond() = runBlocking {
        var current = ""
        val gate = CompletableDeferred<Unit>()
        var calls = 0
        val (r, c) = twoEngines(30) {
            onJobsBy = { id, _ -> current = id }
            encoder.beforeEncode = { if (current == adobe && ++calls == 2) { gate.complete(Unit); awaitCancellation() } }
        }
        val job = c.start()!!
        gate.await()
        c.stopForQuit()
        job.join()
        val made = ArrayList<String>()
        r.encoder.beforeEncode = {}
        r.onJobsBy = { id, jobs -> if (jobs.first().index > 0) synchronized(made) { made += id } }
        val again = controllerFor(r)
        again.checkForResume()
        val offer = assertNotNull(again.resumeOffers.value.singleOrNull())
        assertEquals(adobe, offer.engine)
        again.resume(offer)!!.join()
        val end = assertIs<ExportRun.Results>(again.run.value, again.diagnostics())
        assertEquals(listOf(adobe), end.results.map { it.engine })
        assertEquals(2, end.expected)
        assertFalse(end.allFinished, "only the rest is listed, so it is not announced as everything")
        assertEquals(setOf(adobe), made.toSet())
        assertTrue(Files.size(out(r, "clip-rawtherapee.mov")) > 0 && Files.size(out(r, "clip-adobe.mov")) > 0)
    }

    @Test fun tooLittleSpaceForAllTheOutputsTogetherStopsTheStartButOneEngineFits() = runBlocking {
        val (r, c) = twoEngines(30)
        c.saving(r, SaveMode.PHOTOS)
        val choice = c.summary.value.formatChoices.first { it.format == PhotoFormat.TIFF16 }
        assertTrue(c.summary.value.canStart, c.summary.value.problems.toString())
        r.freeBytes = choice.spaceBytes!! + choice.photoBytes!! + 1_000
        c.recompute()
        assertTrue(c.summary.value.problems.any { "disk space" in it }, c.summary.value.problems.toString())
        assertFalse(c.summary.value.canStart)
        assertNull(c.start())
        assertIs<ExportRun.Idle>(c.run.value)
        c.toggleEngine(adobe)
        assertTrue(c.summary.value.canStart, c.summary.value.problems.toString())
    }

    @Test fun anEngineAtAnotherVersionStopsTheStartNamesItAndCanBeUnticked() = runBlocking {
        val r = rig { photos(*names(6)); facts = bothEngines }
        r.session.importFolder(r.source).join()
        r.app.execute(EditCommand.AddKeyframe(exposure, 2, SettingValue.Numeric(1.0)))
        r.version = "0.9"
        r.engines.choose(EngineKind.ADOBE)
        r.engines.confirmSwitch()
        r.version = "1.0"
        r.engines.choose(EngineKind.RAWTHERAPEE)
        val c = controllerFor(r)
        c.toggleEngine(adobe)
        val others = r.engines.statusOf(adobe)!!
        assertEquals("0.9", others.versionChange!!.locked.version)
        assertEquals("1.0", others.installed!!.version)
        assertNull(r.engines.status.value.versionChange, "the active engine is unchanged")
        val problem = c.summary.value.problems.single { "updated" in it }
        assertTrue(problem.contains("Adobe") && problem.contains("0.9") && problem.contains("1.0"), problem)
        assertFalse(c.summary.value.canStart)
        assertNull(c.start())
        c.toggleEngine(adobe)
        assertTrue(c.summary.value.canStart, c.summary.value.problems.toString())
        c.start()!!.join()
        assertIs<ExportRun.Finished>(c.run.value)
        assertEquals(rt, r.app.sequence.value!!.project.engine.id, "nothing was switched")
    }

    @Test fun aFormatOneEngineCannotMakeIsSaidBeforeStartingAndNamesIt() = runBlocking {
        val (_, c) = twoEngines(6) { formats = { if (it.engine == EngineKind.ADOBE) setOf(PhotoFormat.TIFF8, PhotoFormat.JPEG) else null } }
        c.choosePhotoFormat(PhotoFormat.TIFF16)
        val problem = c.summary.value.problems.single { "cannot make" in it }
        assertTrue(problem.startsWith("Adobe cannot make 16-bit TIFF"), problem)
        assertFalse(c.summary.value.canStart)
        assertFalse(c.summary.value.formatChoices.first { it.format == PhotoFormat.TIFF16 }.available)
        c.choosePhotoFormat(PhotoFormat.TIFF8)
        assertTrue(c.summary.value.canStart, c.summary.value.problems.toString())
    }

    @Test fun anExistingOutputOfOneEngineStopsTheStart() = runBlocking {
        val (r, c) = twoEngines(6)
        Files.writeString(r.root.resolve("out").resolve("clip-adobe.mov"), "x")
        c.recompute()
        assertTrue(c.summary.value.problems.any { "clip-adobe.mov already exists" in it }, c.summary.value.problems.toString())
        assertFalse(c.summary.value.canStart)
    }

    @Test fun editsAndEngineSwitchesDuringAnExportChangeNothingInIt() = runBlocking {
        val seen = HashMap<String, HashMap<Int, SettingValue?>>()
        val gate = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var hold = false
        val (r, c) = twoEngines(30) {
            onJobsBy = { id, jobs -> if (jobs.first().index > 0) synchronized(seen) { jobs.forEach { seen.getOrPut(id) { HashMap() }[it.index] = it.settings[FakeEngine.EXPOSURE_KEY] } } }
            encoder.beforeEncode = { if (hold) { hold = false; gate.complete(Unit); release.await() } }
        }
        // The same export without any edit, for comparison.
        c.start()!!.join()
        assertTrue(assertIs<ExportRun.Results>(c.run.value).allFinished)
        val baseline = synchronized(seen) { seen.mapValues { HashMap(it.value) } }
        synchronized(seen) { seen.clear() }

        c.dismissResult()
        c.update { it.copy(fileName = "again") }
        hold = true
        val job = c.start()!!
        gate.await()
        // While the first engine runs: an edit to it, a switch to the other engine, an edit to that one, a keyframe deleted.
        r.app.execute(EditCommand.ChangeBaseValue(exposure, SettingValue.Numeric(3.0)))
        r.engines.choose(EngineKind.ADOBE)
        r.app.execute(EditCommand.ChangeBaseValue(exposure, SettingValue.Numeric(-2.0)))
        r.app.execute(EditCommand.DeleteKeyframe("exposure", 2))
        release.complete(Unit)
        job.join()
        assertTrue(assertIs<ExportRun.Results>(c.run.value).allFinished, c.diagnostics())
        assertEquals(baseline, synchronized(seen) { seen.mapValues { HashMap(it.value) } })
        assertEquals(adobe, r.app.sequence.value!!.project.engine.id, "the switch itself stays")
    }

    @Test fun theProgressNamesTheEngineAndWhichOfHowMany() = runBlocking {
        var current = ""
        val gate = CompletableDeferred<Unit>()
        val (_, c) = twoEngines(30) {
            onJobsBy = { id, _ -> current = id }
            encoder.beforeEncode = { if (current == adobe) { gate.complete(Unit); awaitCancellation() } }
        }
        val job = c.start()!!
        gate.await()
        until("the second engine's progress") { (c.run.value as? ExportRun.Running)?.engine == adobe }
        val running = c.run.value as ExportRun.Running
        assertEquals(2, running.engineNumber)
        assertEquals(2, running.engineCount)
        assertTrue(ExportController.progressLine(running).startsWith("Adobe, engine 2 of 2: developing photos, "), ExportController.progressLine(running))
        assertEquals("Adobe, engine 2 of 2: developing photos", ExportController.headline(running))
        OffscreenRenderer.render("export-two-engines-progress", 700, 900) { KeylapseTheme { ExportOverlay(c) } }
        c.cancel()
        job.join()
    }

    private suspend fun stagesOf(save: SaveMode, preset: ExportPreset): List<RenderStage> {
        val (r, c) = opened(10)
        c.saving(r, save)
        c.update { it.copy(preset = preset) }
        val seen = java.util.Collections.synchronizedList(ArrayList<ExportRun.Running>())
        kotlinx.coroutines.coroutineScope {
            val watcher = launch(kotlinx.coroutines.Dispatchers.Unconfined) { c.run.collect { if (it is ExportRun.Running) seen += it } }
            c.start()!!.join()
            watcher.cancel()
        }
        assertIs<ExportRun.Finished>(c.run.value, c.diagnostics())
        val last = seen.last { it.stages.isNotEmpty() }
        return last.stages.map { it.stage }
    }

    @Test fun eachKindOfExportListsItsOwnStages() = runBlocking {
        val d = RenderStage.DEVELOP
        assertEquals(listOf(d, RenderStage.ENCODE, RenderStage.JOIN), stagesOf(SaveMode.VIDEO, ExportPreset.EDITING))
        assertEquals(listOf(d, RenderStage.SAVE_PHOTOS), stagesOf(SaveMode.PHOTOS, ExportPreset.EDITING))
        assertEquals(listOf(d, RenderStage.ENCODE, RenderStage.SAVE_PHOTOS, RenderStage.JOIN), stagesOf(SaveMode.BOTH, ExportPreset.EDITING))
        assertEquals(listOf(d, RenderStage.ENCODE, RenderStage.SAVE_PHOTOS, RenderStage.JOIN, RenderStage.COMPRESS), stagesOf(SaveMode.BOTH, ExportPreset.SHARING))
        assertEquals(listOf(d, RenderStage.ENCODE, RenderStage.JOIN, RenderStage.COMPRESS), stagesOf(SaveMode.VIDEO, ExportPreset.SHARING))
    }

    @Test fun developingShowsTheAlternatingStagesTogetherAndTheTimeOnTheDevelopRow() {
        val stages = listOf(
            StageCount(RenderStage.DEVELOP, 640, 1569), StageCount(RenderStage.ENCODE, 625, 1569),
            StageCount(RenderStage.SAVE_PHOTOS, 625, 1569), StageCount(RenderStage.JOIN, 0, null), StageCount(RenderStage.COMPRESS, 0, null),
        )
        val run = ExportRun.Running(640, 1569, emptyList(), 2520, null, false, stages = stages)
        assertEquals(
            listOf(ExportRun.StageState.WORKING, ExportRun.StageState.WORKING, ExportRun.StageState.WORKING, ExportRun.StageState.WAITING, ExportRun.StageState.WAITING),
            stages.map { run.stateOf(it) },
        )
        assertEquals("developing photos", ExportController.headline(run))
        assertEquals("developing photos, 640 of 1569", ExportController.progressLine(run))
        // After the last frame is developed the current stage is the next one that is not finished.
        val late = run.copy(stages = listOf(StageCount(RenderStage.DEVELOP, 1569, 1569), StageCount(RenderStage.ENCODE, 1500, 1569)) + stages.drop(2))
        assertEquals("encoding video, 1500 of 1569", ExportController.progressLine(late))
        val joining = run.copy(done = 1569, stages = stages.map { if (it.total != null) StageCount(it.stage, 1569, 1569) else it })
        assertEquals("joining and checking video", ExportController.progressLine(joining))
    }

    @Test fun theTimeLeftIsFromTheStagesOwnRateAndIgnoresFramesAnEarlierRunDid() {
        var now = 0L
        val t = StageTimer { now }
        // A continued export: the first count of the stage already holds 50 carried frames.
        t.seen(RenderStage.DEVELOP, 50)
        assertNull(t.secondsLeft(RenderStage.DEVELOP, 50, 100), "nothing done in this run yet")
        now = 10_000_000_000L
        // 10 frames in 10 s: 1 s each, 40 frames left. Counting the carried frames would say about 1.6 s.
        assertEquals(40L, t.secondsLeft(RenderStage.DEVELOP, 60, 100))
        assertNull(t.secondsLeft(RenderStage.ENCODE, 60, 100), "another stage has its own rate and none yet")
        t.seen(RenderStage.JOIN, 0)
        now += 5_000_000_000L
        assertNull(t.secondsLeft(RenderStage.JOIN, 0, null), "no time for a stage without a count")
        assertNull(t.secondsLeft(RenderStage.DEVELOP, 100, 100))
    }

    @Test fun developingIsDrawnWithRowsForEveryStage() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val (r, c) = opened(30) { encoder.beforeEncode = { if (gate.isCompleted.not()) { gate.complete(Unit); awaitCancellation() } } }
        c.saving(r, SaveMode.BOTH)
        val job = c.start()!!
        gate.await()
        until("the develop stage") { (c.run.value as? ExportRun.Running)?.stage?.stage == RenderStage.DEVELOP }
        val running = c.run.value as ExportRun.Running
        assertEquals("developing photos", ExportController.headline(running))
        OffscreenRenderer.render("export-developing", 700, 900) { KeylapseTheme { ExportOverlay(c) } }
        c.cancel()
        job.join()
    }

    // ---- opening the finished files ----

    @Test fun theEndViewOpensExactlyTheClickedPathsAndRevealsTheVideo() = runBlocking {
        val (r, c) = opened(10)
        c.saving(r, SaveMode.BOTH, "shots")
        c.start()!!.join()
        val done = assertIs<ExportRun.Finished>(c.run.value)
        assertNotNull(done.file)
        assertNotNull(done.photos)
        assertEquals("Show in Finder", c.revealLabel)
        c.openFile(done.file!!).join()
        c.openFile(done.photos!!).join()
        c.revealFile(done.file!!).join()
        assertEquals(listOf(done.file, done.photos), r.opener.opened.toList())
        assertEquals(listOf(done.file), r.opener.revealed.toList())
        assertTrue(c.openNotes.value.isEmpty())
        OffscreenRenderer.render("export-done-links", 700, 500) { KeylapseTheme { ExportOverlay(c) } }
    }

    @Test fun videoOnlyAndPhotosOnlyShowOnlyWhatWasMade() = runBlocking {
        val (r, c) = opened(5)
        c.start()!!.join()
        val video = assertIs<ExportRun.Finished>(c.run.value)
        assertNotNull(video.file)
        assertNull(video.photos)
        OffscreenRenderer.render("export-done-links-video", 700, 400) { KeylapseTheme { ExportOverlay(c) } }
        c.dismissResult()
        c.update { it.copy(folder = "", fileName = "") }
        c.saving(r, SaveMode.PHOTOS, "only")
        c.start()!!.join()
        val photos = assertIs<ExportRun.Finished>(c.run.value)
        assertNull(photos.file)
        assertNotNull(photos.photos)
        OffscreenRenderer.render("export-done-links-photos", 700, 400) { KeylapseTheme { ExportOverlay(c) } }
    }

    @Test fun twoEnginesEachFinishedOneHasItsOwnLinksAndOthersHaveNone() = runBlocking {
        val (r, c) = twoEngines(30) { onEngine = { if (it.id == rt) it.inject(7, FakeEngine.Fault.FAIL_ALWAYS) } }
        c.start()!!.join()
        val end = assertIs<ExportRun.Results>(c.run.value)
        assertEquals(listOf(false, true), end.results.map { it.hasLinks })
        val good = end.results.first { it.hasLinks }
        c.openFile(good.file!!).join()
        c.revealFile(good.file!!).join()
        assertEquals(listOf(out(r, "clip-adobe.mov")), r.opener.opened.toList())
        assertEquals(listOf(out(r, "clip-adobe.mov")), r.opener.revealed.toList())
        OffscreenRenderer.render("export-two-engines-links", 700, 700) { KeylapseTheme { ExportOverlay(c) } }
        val cancelled = EngineResult(rt, EngineResult.State.CANCELLED)
        val failed = EngineResult(rt, EngineResult.State.FAILED, reason = "x")
        assertFalse(cancelled.hasLinks || failed.hasLinks || EngineResult(rt, EngineResult.State.INCOMPLETE, file = Path.of("p")).hasLinks)
    }

    @Test fun aMissingFileAndAFailingOpenerEachSayWhyAndTheDialogStaysOpen() = runBlocking {
        val (r, c) = opened(5)
        c.start()!!.join()
        val file = assertIs<ExportRun.Finished>(c.run.value).file!!
        r.opener.problem = "This file is no longer there."
        c.openFile(file).join()
        assertEquals("This file is no longer there.", c.openNotes.value[file])
        r.opener.problem = "No program could open this file."
        c.revealFile(file).join()
        assertEquals("No program could open this file.", c.openNotes.value[file])
        assertTrue(c.dialogOpen.value)
        assertIs<ExportRun.Finished>(c.run.value)
        OffscreenRenderer.render("export-done-link-problem", 700, 400) { KeylapseTheme { ExportOverlay(c) } }
        r.opener.problem = null
        c.openFile(file).join()
        assertTrue(c.openNotes.value.isEmpty())
    }
}
