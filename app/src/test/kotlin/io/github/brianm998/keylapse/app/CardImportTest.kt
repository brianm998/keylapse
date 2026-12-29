package io.github.brianm998.keylapse.app

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import io.github.brianm998.keylapse.app.state.CardImportController
import io.github.brianm998.keylapse.app.state.CardImportStore
import io.github.brianm998.keylapse.app.state.CardOpen
import io.github.brianm998.keylapse.app.state.AppState
import io.github.brianm998.keylapse.app.state.EditCommand
import io.github.brianm998.keylapse.app.state.EngineController
import io.github.brianm998.keylapse.app.state.ImportState
import io.github.brianm998.keylapse.app.state.SaveStatus
import io.github.brianm998.keylapse.app.state.Session
import io.github.brianm998.keylapse.core.ControlKey
import io.github.brianm998.keylapse.core.InterpolationKind
import io.github.brianm998.keylapse.core.SettingValue
import io.github.brianm998.keylapse.project.ProjectFile
import io.github.brianm998.keylapse.app.state.CardRun
import io.github.brianm998.keylapse.app.state.CardScanState
import io.github.brianm998.keylapse.app.state.CardSearch
import io.github.brianm998.keylapse.app.state.ImportOptions
import io.github.brianm998.keylapse.app.theme.KeylapseTheme
import io.github.brianm998.keylapse.app.ui.cardimport.CardImportOverlay
import io.github.brianm998.keylapse.platform.DiskSpace
import io.github.brianm998.keylapse.transfer.CardCopy
import io.github.brianm998.keylapse.transfer.CopyHooks
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CardImportTest {
    private val rigs = ArrayList<TestRig>()
    private fun rig(block: TestRig.() -> Unit = {}) = TestRig().apply(block).also { rigs += it }

    private fun space(free: Long) = object : DiskSpace {
        override fun freeBytes(path: Path): Long? = free
    }

    @AfterTest fun clean() = rigs.forEach { it.close() }

    private fun TestRig.card(vararg names: String): Path {
        val dir = Files.createDirectories(root.resolve("card").resolve("DCIM").resolve("100TEST"))
        for (n in names) Files.writeString(dir.resolve(n), "raw $n")
        Files.writeString(root.resolve("card").resolve("NOTE.TXT"), "not a photo")
        return root.resolve("card")
    }

    private fun TestRig.destination(): Path = Files.createDirectories(root.resolve("dest"))

    private fun TestRig.options() = CardImportStore(root.resolve("data").resolve("import-options.json"))

    private fun TestRig.controller(
        copier: CardCopy? = null,
        store: CardImportStore = options(),
    ) = CardImportController(
        scope, wiring, store, copier = copier ?: CardCopy(space(Long.MAX_VALUE)),
    )

    private suspend fun until(what: String, cond: () -> Boolean) {
        try {
            withTimeout(20_000) { while (!cond()) delay(10) }
        } catch (e: Exception) {
            error("Timed out waiting for $what")
        }
    }

    private suspend fun CardImportController.scanned(card: Path) {
        setSource(card)
        until("the scan") { scan.value is CardScanState.Ready }
        recompute()
    }

    private fun TestRig.volume(name: String, withCard: Boolean): Path {
        val v = Files.createDirectories(root.resolve("vols").resolve(name))
        if (withCard) Files.createDirectories(v.resolve("dcim").resolve("100TEST")).also { Files.writeString(it.resolve("A.ARW"), "raw") }
        return v
    }

    @Test fun oneCardFoundWhenTheDialogOpensIsSelectedAndNoneIsSaid() = runBlocking {
        val r = rig()
        val card = r.volume("EOS", true)
        val other = r.volume("Backup", false)
        r.mountedVolumes = { listOf(card, other) }
        val c = r.controller()
        c.open()
        until("the card is the source") { c.form.value.source == card.toString() }
        assertEquals(CardSearch.Found(listOf(card)), c.cards.value)
        val none = rig().also { it.mountedVolumes = { listOf(other) } }.controller()
        none.open()
        until("the search") { none.cards.value is CardSearch.Found }
        assertEquals(CardSearch.Found(emptyList()), none.cards.value)
        assertEquals("", none.form.value.source)
    }

    @Test fun severalCardsAreNotChosenForTheUserAndALaterCardIsFoundByLookAgain() = runBlocking {
        val r = rig()
        val a = r.volume("A", true)
        val b = r.volume("B", true)
        r.mountedVolumes = { listOf(a, b) }
        val c = r.controller()
        c.open()
        until("two cards") { (c.cards.value as? CardSearch.Found)?.cards?.size == 2 }
        assertEquals("", c.form.value.source)
        val late = rig()
        val first = late.volume("X", false)
        late.mountedVolumes = { listOf(first) }
        val lc = late.controller()
        lc.open()
        until("none") { lc.cards.value == CardSearch.Found(emptyList()) }
        val inserted = late.volume("Y", true)
        late.mountedVolumes = { listOf(first, inserted) }
        lc.lookForCards()!!.join()
        assertEquals(inserted.toString(), lc.form.value.source)
    }

    @Test fun aSourceTheUserChoseIsNeverReplaced() = runBlocking {
        val r = rig()
        val chosen = r.card("A.ARW")
        val card = r.volume("EOS", true)
        r.mountedVolumes = { listOf(card) }
        val c = r.controller()
        c.setSource(chosen)
        c.open()
        until("the search") { c.cards.value is CardSearch.Found }
        assertEquals(chosen.toString(), c.form.value.source)
    }

    @Test fun aVolumeThatDoesNotAnswerDoesNotBlockOrHideTheOthers() = runBlocking {
        val r = rig()
        val card = r.volume("EOS", true)
        val stuck = r.volume("Stuck", true)
        val gate = CountDownLatch(1)
        r.mountedVolumes = { listOf(stuck, card) }
        val c = CardImportController(
            r.scope, r.wiring, r.options(), ioContext = Dispatchers.IO, volumeTimeoutMillis = 300,
            isCardVolume = { v -> if (v == stuck) { gate.await(); true } else io.github.brianm998.keylapse.platform.isCard(v) },
        )
        c.open()
        until("the card") { c.form.value.source == card.toString() }
        assertEquals(CardSearch.Found(listOf(card)), c.cards.value)
        gate.countDown()
    }

    @Test fun droppedCardOpensTheDialogWithItAndOffersOpeningWithoutCopyingOnlyWhenRawsAreInIt() = runBlocking {
        val r = rig()
        val card = r.card("A.ARW")
        val c = r.controller()
        c.openWith(card)
        assertTrue(c.dialogOpen.value)
        assertEquals(card.toString(), c.form.value.source)
        assertNull(c.openWithoutCopying.value)
        val folder = r.root.resolve("card").resolve("DCIM").resolve("100TEST")
        c.openWith(folder)
        assertEquals(folder.toString(), c.form.value.source)
        assertEquals(folder, c.openWithoutCopying.value)
    }

    private fun snapshot(root: Path): List<String> = Files.walk(root).use { s ->
        s.sorted().map {
            val data = if (Files.isRegularFile(it)) Files.readAllBytes(it).contentHashCode() else 0
            "${root.relativize(it)} ${Files.isDirectory(it)} ${if (Files.isRegularFile(it)) Files.size(it) else 0} ${Files.getLastModifiedTime(it).toMillis()} $data"
        }.toList()
    }

    private fun readyController(r: TestRig, name: String = "Harbour"): Pair<CardImportController, Path> {
        val card = r.card("A.ARW", "B.ARW", "C.ARW")
        val dest = r.destination()
        val c = r.controller()
        c.update { it.copy(destination = dest.toString(), sequenceName = name) }
        return c to card
    }

    @Test fun theSummaryShowsTheExactFolderAndAnExampleNameAndFollowsBothCheckboxes() = runBlocking {
        val r = rig()
        val (c, card) = readyController(r)
        c.scanned(card)
        val contents = (c.scan.value as CardScanState.Ready).contents
        assertEquals(3, contents.photos.size)
        assertEquals(1, contents.skipped)
        assertEquals(java.time.LocalDate.of(2024, 5, 1), contents.firstDate)
        val dest = r.root.resolve("dest")
        assertEquals(dest.resolve("2024-05-01_Harbour"), c.summary.value.folder)
        assertEquals("20240501-200000_A.ARW", c.summary.value.exampleName)
        assertTrue(c.summary.value.canStart, c.summary.value.problems.toString())
        c.update { it.copy(datePrefix = false) }
        assertEquals(dest.resolve("Harbour"), c.summary.value.folder)
        c.update { it.copy(renamePhotos = false) }
        assertEquals("A.ARW", c.summary.value.exampleName)
        c.update { it.copy(sequenceName = "My: Harbour") }
        assertEquals(dest.resolve("My_-Harbour"), c.summary.value.folder)
    }

    @Test fun importCopiesWithTheChosenNamesAndTheCardSnapshotIsIdentical() = runBlocking {
        val r = rig()
        val (c, card) = readyController(r)
        c.scanned(card)
        val before = snapshot(card)
        c.start()!!.join()
        val done = assertIs<CardRun.Finished>(c.run.value).outcome
        assertTrue(done.complete)
        assertEquals(3, done.copied)
        val folder = r.root.resolve("dest").resolve("2024-05-01_Harbour")
        assertEquals(
            listOf("20240501-200000_A.ARW", "20240501-200100_B.ARW", "20240501-200200_C.ARW"),
            Files.list(folder).use { s -> s.map { it.fileName.toString() }.sorted().toList() },
        )
        assertEquals(before, snapshot(card))
        // Importing again adds nothing and replaces nothing.
        c.dismissResult()
        assertTrue(c.summary.value.notes.any { it.contains("nothing there will be replaced") })
        c.start()!!.join()
        val again = assertIs<CardRun.Finished>(c.run.value).outcome
        assertEquals(0, again.copied)
        assertEquals(3, again.alreadyThere)
    }

    @Test fun withBothCheckboxesOffTheResultKeepsTheCardNames() = runBlocking {
        val r = rig()
        val (c, card) = readyController(r)
        c.update { it.copy(datePrefix = false, renamePhotos = false) }
        c.scanned(card)
        c.start()!!.join()
        assertTrue(assertIs<CardRun.Finished>(c.run.value).outcome.complete)
        assertEquals(
            listOf("A.ARW", "B.ARW", "C.ARW"),
            Files.list(r.root.resolve("dest").resolve("Harbour")).use { s -> s.map { it.fileName.toString() }.sorted().toList() },
        )
    }

    @Test fun eachProblemIsAPlainSentenceAndStopsTheImport() = runBlocking {
        val r = rig()
        val c = r.controller()
        assertTrue(c.summary.value.problems.any { it.contains("Choose the card") })
        assertNull(c.start())
        val card = r.card("A.ARW")
        c.scanned(card)
        val problems = c.summary.value.problems
        assertTrue(problems.any { it.contains("Choose the folder") }, problems.toString())
        assertTrue(problems.any { it.contains("name") }, problems.toString())
        assertFalse(c.summary.value.canStart)
        c.update { it.copy(destination = r.destination().toString(), sequenceName = "...") }
        assertTrue(c.summary.value.problems.any { it.contains("name") })
        c.update { it.copy(sequenceName = "Ok") }
        assertTrue(c.summary.value.canStart)
        // No space: the check reads free bytes through the controller's disk.
        val tight = CardImportController(r.scope, r.wiring, r.options(), copier = CardCopy(space(10L)))
        tight.update { it.copy(destination = r.destination().toString(), sequenceName = "Ok") }
        tight.scanned(card)
        assertTrue(tight.summary.value.problems.any { it.contains("Not enough space") }, tight.summary.value.problems.toString())
        assertNull(tight.start())
        // A folder with no raws.
        val empty = Files.createDirectories(r.root.resolve("empty"))
        c.scanned(empty)
        assertTrue(c.summary.value.problems.any { it.contains("no raw photos") })
        // A destination inside the card.
        c.scanned(card)
        c.update { it.copy(destination = card.resolve("DCIM").toString()) }
        assertFalse(c.summary.value.canStart)
    }

    @Test fun destinationAndCheckboxesSurviveARestartButNotTheNameOrSource() {
        val r = rig()
        val store = r.options()
        val first = r.controller(store = store)
        first.update { it.copy(destination = "/somewhere", sequenceName = "Secret", source = "/card", datePrefix = false, renamePhotos = false) }
        val second = r.controller(store = store)
        val f = second.form.value
        assertEquals("/somewhere", f.destination)
        assertFalse(f.datePrefix)
        assertFalse(f.renamePhotos)
        assertEquals("", f.sequenceName)
        assertEquals("", f.source)
        val text = Files.readString(r.root.resolve("data").resolve("import-options.json"))
        assertFalse(text.contains("Secret") || text.contains("/card"))
        // An unreadable file means defaults.
        Files.writeString(r.root.resolve("data").resolve("import-options.json"), "{ not json")
        assertEquals(ImportOptions(), store.load())
        assertEquals(ImportOptions(), CardImportStore(r.root.resolve("missing").resolve("x.json")).load())
    }

    @Test fun cancelStopsAScanAndChoosingAnotherSourceCancelsTheRunningScan() = runBlocking {
        val r = rig()
        val card = r.card("A.ARW", "B.ARW", "C.ARW")
        val entered = java.util.concurrent.atomic.AtomicInteger()
        r.onRead = { entered.incrementAndGet(); awaitCancellation() }
        val c = r.controller()
        c.setSource(card)
        until("the read") { entered.get() == 1 }
        c.cancel()
        assertEquals(CardScanState.Cancelled, c.scan.value)
        assertTrue(c.summary.value.problems.any { it.contains("cancelled") })
        r.onRead = {}
        c.scanned(card)
        // Another source replaces a scan in flight: only the second result is used.
        r.onRead = { entered.incrementAndGet(); awaitCancellation() }
        c.setSource(card)
        until("the second read") { entered.get() == 2 }
        r.onRead = {}
        val other = Files.createDirectories(r.root.resolve("other"))
        Files.writeString(other.resolve("Z.ARW"), "raw z")
        c.setSource(other)
        until("the second scan") { (c.scan.value as? CardScanState.Ready)?.contents?.root == other }
        delay(100)
        assertEquals(other, (c.scan.value as CardScanState.Ready).contents.root)
    }

    @Test fun cancelDuringTheCopyKeepsFinishedPhotosRemovesThePartAndNamesWhatWasNotCopied() = runBlocking {
        val r = rig()
        val card = r.card("A.ARW", "B.ARW", "C.ARW")
        val dest = r.destination()
        val opened = CountDownLatch(1)
        val release = CountDownLatch(1)
        val hooks = object : CopyHooks() {
            override fun openInput(path: Path): InputStream {
                if (path.fileName.toString() == "B.ARW") {
                    opened.countDown()
                    release.await(20, TimeUnit.SECONDS)
                }
                return super.openInput(path)
            }
        }
        val c = r.controller(copier = CardCopy(space(Long.MAX_VALUE), hooks = hooks))
        c.update { it.copy(destination = dest.toString(), sequenceName = "Cancelled") }
        c.scanned(card)
        val job = c.start()!!
        assertTrue(opened.await(20, TimeUnit.SECONDS))
        assertNotNull(c.refusal(), "another folder is refused while the copy runs")
        r.photos("a.ARW")
        r.session.openGuard = c::refusal
        r.session.importFolder(r.source).join()
        val refused = assertIs<io.github.brianm998.keylapse.app.state.ImportState.Failed>(r.session.importState.value)
        assertTrue(refused.message.contains("card import is running"))
        assertTrue(r.app.sequence.value == null)
        c.cancel()
        assertTrue((c.run.value as CardRun.Running).cancelling)
        release.countDown()
        job.join()
        val o = assertIs<CardRun.Finished>(c.run.value).outcome
        assertTrue(o.cancelled)
        assertFalse(o.complete)
        assertEquals(1, o.copied)
        assertEquals(2, o.notAttempted)
        val folder = dest.resolve("2024-05-01_Cancelled")
        Files.list(folder).use { s -> assertTrue(s.noneMatch { it.fileName.toString().endsWith(".keylapse-part") }) }
        assertNull(c.refusal())
    }

    private fun assertNotNull(v: Any?, message: String) = assertTrue(v != null, message)

    @Test fun quittingDuringACopyCancelsItAndWaitsForThePartFileToGo() = runBlocking {
        val r = rig()
        val card = r.card("A.ARW", "B.ARW")
        val dest = r.destination()
        val opened = CountDownLatch(1)
        val release = CountDownLatch(1)
        val hooks = object : CopyHooks() {
            override fun openInput(path: Path): InputStream {
                opened.countDown()
                release.await(20, TimeUnit.SECONDS)
                return super.openInput(path)
            }
        }
        val c = r.controller(copier = CardCopy(space(Long.MAX_VALUE), hooks = hooks))
        c.update { it.copy(destination = dest.toString(), sequenceName = "Quit") }
        c.scanned(card)
        c.start()
        assertTrue(opened.await(20, TimeUnit.SECONDS))
        Thread { Thread.sleep(200); release.countDown() }.start()
        c.stopForQuit()
        assertFalse(c.isRunning)
        Files.list(dest.resolve("2024-05-01_Quit")).use { s -> assertTrue(s.noneMatch { it.fileName.toString().endsWith(".keylapse-part") }) }
    }

    @Test fun aFailedPhotoIsNamedAndTheResultIsNotCalledComplete() = runBlocking {
        val r = rig()
        val card = r.card("A.ARW", "B.ARW", "C.ARW")
        val hooks = object : CopyHooks() {
            override fun wrapOutput(part: Path, out: OutputStream): OutputStream {
                if (part.fileName.toString().contains("_B.ARW")) throw IOException("the disk said no")
                return out
            }
        }
        val c = r.controller(copier = CardCopy(space(Long.MAX_VALUE), hooks = hooks))
        c.update { it.copy(destination = r.destination().toString(), sequenceName = "Failing") }
        c.scanned(card)
        c.start()!!.join()
        val o = assertIs<CardRun.Finished>(c.run.value).outcome
        assertFalse(o.complete)
        assertEquals(2, o.copied)
        assertEquals(listOf("DCIM/100TEST/B.ARW"), o.failed.map { it.cardPath })
        assertTrue(o.failed.single().reason.contains("the disk said no"))
    }

    @Test fun withoutExifToolTheDialogShowsWhereToGetIt() = runBlocking {
        val r = rig()
        val w = r.wiring
        val missing = Wiring(
            metadata = { throw MissingToolException("ExifTool was not found.") }, facts = w.facts, engineFor = w.engineFor,
            verificationFolder = w.verificationFolder, workBase = w.workBase, recentFile = w.recentFile, projectBase = w.projectBase,
            toolProblems = listOf(ToolProblem("ExifTool", "ExifTool was not found.", "brew install exiftool")),
        )
        val c = CardImportController(r.scope, missing, r.options())
        c.open()
        assertIs<CardScanState.NoExifTool>(c.scan.value)
        assertEquals("brew install exiftool", c.toolProblems.single().whereToGet)
        assertFalse(c.summary.value.canStart)
        val shot = OffscreenRenderer.render("card-import-no-exiftool", 700, 900) { KeylapseTheme { CardImportOverlay(c) } }
        assertTrue(shot.file.toFile().isFile)
    }

    @Test fun theDialogRendersOffscreenEmptyReadyRunningCompleteAndWithFailures() = runBlocking {
        val r = rig()
        val card = r.card("A.ARW", "B.ARW", "C.ARW")
        val dest = r.destination()
        val gate = CountDownLatch(1)
        val opened = CountDownLatch(1)
        val hooks = object : CopyHooks() {
            override fun openInput(path: Path): InputStream {
                if (path.fileName.toString() == "B.ARW") { opened.countDown(); gate.await(20, TimeUnit.SECONDS) }
                return super.openInput(path)
            }

            override fun wrapOutput(part: Path, out: OutputStream): OutputStream {
                if (part.fileName.toString().contains("_C.ARW")) throw IOException("the disk said no")
                return out
            }
        }
        val c = r.controller(copier = CardCopy(space(Long.MAX_VALUE), hooks = hooks))
        fun draw(name: String) = OffscreenRenderer.render(name, 700, 900) { KeylapseTheme { CardImportOverlay(c) } }
        val closed = OffscreenRenderer.render("card-import-closed", 700, 900) { KeylapseTheme { Box(Modifier.fillMaxSize()) {} } }
        c.open()
        val empty = draw("card-import-empty")
        assertNotEquals(closed.pixel(350, 450), empty.pixel(350, 450), "the dialog draws")
        c.update { it.copy(destination = dest.toString(), sequenceName = "Render") }
        c.scanned(card)
        val ready = draw("card-import-ready")
        assertTrue(ready.file.toFile().isFile)
        c.start()
        assertTrue(opened.await(20, TimeUnit.SECONDS))
        draw("card-import-running")
        gate.countDown()
        until("the end") { c.run.value is CardRun.Finished }
        assertEquals(1, assertIs<CardRun.Finished>(c.run.value).outcome.failed.size)
        draw("card-import-failures")
        // A complete result.
        c.dismissResult()
        val plain = r.controller(store = CardImportStore(r.root.resolve("data2").resolve("o.json")))
        plain.update { it.copy(destination = dest.toString(), sequenceName = "Complete") }
        plain.scanned(card.also { Files.deleteIfExists(it.resolve("DCIM/100TEST/C.ARW")) })
        plain.start()!!.join()
        assertTrue(assertIs<CardRun.Finished>(plain.run.value).outcome.complete)
        plain.open()
        OffscreenRenderer.render("card-import-complete", 700, 900) { KeylapseTheme { CardImportOverlay(plain) } }
    }

    // ---- opening the sequence (part 6) ----

    private fun TestRig.opening(
        copier: CardCopy? = null,
        session: Session = this.session,
        store: CardImportStore = options(),
    ) = CardImportController(
        scope, wiring, store, copier = copier ?: CardCopy(space(Long.MAX_VALUE)), session = session,
    ).also { session.openGuard = it::refusal }

    private fun CardImportController.named(r: TestRig, name: String) =
        update { it.copy(destination = r.destination().toString(), sequenceName = name) }

    private fun TestRig.openNames() = app.sequence.value?.project?.frames?.map { it.name }

    private fun failing(name: String, on: () -> Boolean) = run {
        object : CopyHooks() {
            override fun wrapOutput(part: Path, out: OutputStream): OutputStream {
                if (on() && part.fileName.toString().contains(name)) throw IOException("the disk said no")
                return out
            }
        }
    }

    @Test fun aCompleteImportOpensTheSequenceInCaptureOrderAndClosesTheDialog() = runBlocking {
        val r = rig()
        val card = r.card("C.ARW", "A.ARW", "B.ARW")
        val c = r.opening()
        c.named(r, "Open")
        c.open()
        c.scanned(card)
        c.start()!!.join()
        assertTrue(assertIs<CardRun.Finished>(c.run.value).outcome.complete)
        assertEquals(
            listOf("20240501-200000_A.ARW", "20240501-200100_B.ARW", "20240501-200200_C.ARW"),
            r.openNames(),
        )
        assertFalse(c.dialogOpen.value)
        assertIs<ImportState.Finished>(r.session.importState.value)
        assertEquals(CardOpen.Idle, c.opening.value)
    }

    @Test fun anIncompleteImportNeverOpensNamesTheFailureAndTryAgainCopiesOnlyTheMissingThenOpens() = runBlocking {
        val r = rig()
        val card = r.card("A.ARW", "B.ARW", "C.ARW")
        var fail = true
        val c = r.opening(CardCopy(space(Long.MAX_VALUE), hooks = failing("_B.ARW") { fail }))
        c.named(r, "Again")
        c.open()
        c.scanned(card)
        c.start()!!.join()
        val first = assertIs<CardRun.Finished>(c.run.value).outcome
        assertFalse(first.complete)
        assertEquals(listOf("DCIM/100TEST/B.ARW"), first.failed.map { it.cardPath })
        assertEquals(CardOpen.Idle, c.opening.value)
        assertNull(r.app.sequence.value)
        assertTrue(c.dialogOpen.value)
        val text = OffscreenRenderer.render("card-import-incomplete", 700, 900) { KeylapseTheme { CardImportOverlay(c) } }
        assertTrue(text.file.toFile().isFile)
        fail = false
        c.tryAgain()!!.join()
        val second = assertIs<CardRun.Finished>(c.run.value).outcome
        assertTrue(second.complete)
        assertEquals(1, second.copied)
        assertEquals(2, second.alreadyThere)
        assertEquals(3, r.openNames()?.size)
        assertFalse(c.dialogOpen.value)
    }

    @Test fun aCancelledImportDoesNotOpenAndOpenAnywayExplainsFirstThenOpensWhatIsThere() = runBlocking {
        val r = rig()
        val card = r.card("A.ARW", "B.ARW", "C.ARW")
        val opened = CountDownLatch(1)
        val release = CountDownLatch(1)
        val hooks = object : CopyHooks() {
            override fun openInput(path: Path): InputStream {
                if (path.fileName.toString() == "B.ARW") { opened.countDown(); release.await(20, TimeUnit.SECONDS) }
                return super.openInput(path)
            }
        }
        val c = r.opening(CardCopy(space(Long.MAX_VALUE), hooks = hooks))
        c.named(r, "Cancel")
        c.open()
        c.scanned(card)
        val job = c.start()!!
        assertTrue(opened.await(20, TimeUnit.SECONDS))
        c.cancel()
        release.countDown()
        job.join()
        val o = assertIs<CardRun.Finished>(c.run.value).outcome
        assertTrue(o.cancelled)
        assertNull(r.app.sequence.value)
        assertEquals(CardOpen.Idle, c.opening.value)
        // Nothing opens without the explanation being read.
        assertNull(c.confirmOpenAnyway())
        c.openAnyway()
        assertEquals(CardOpen.ConfirmAnyway, c.opening.value)
        OffscreenRenderer.render("card-import-open-anyway", 700, 900) { KeylapseTheme { CardImportOverlay(c) } }
        c.declineOpenAnyway()
        assertEquals(CardOpen.Idle, c.opening.value)
        c.openAnyway()
        c.confirmOpenAnyway()!!.join()
        assertEquals(1, r.openNames()?.size)
        assertFalse(c.dialogOpen.value)
    }

    @Test fun aFailureToOpenIsReportedSeparatelyAndTheCopyStaysComplete() = runBlocking {
        val r = rig()
        r.facts = r.facts.copy(rawTherapeeInstalled = false)
        val card = r.card("A.ARW", "B.ARW")
        val c = r.opening()
        c.named(r, "NoEngine")
        c.open()
        c.scanned(card)
        c.start()!!.join()
        val o = assertIs<CardRun.Finished>(c.run.value).outcome
        assertTrue(o.complete)
        assertEquals(2, o.copied)
        val failed = assertIs<CardOpen.Failed>(c.opening.value)
        assertTrue(failed.message.isNotBlank())
        assertTrue(c.dialogOpen.value)
        assertNull(r.app.sequence.value)
        OffscreenRenderer.render("card-import-open-failed", 700, 900) { KeylapseTheme { CardImportOverlay(c) } }
        // With the engine back, opening again does not copy anything.
        r.facts = r.facts.copy(rawTherapeeInstalled = true)
        c.retryOpen()!!.join()
        assertEquals(2, r.openNames()?.size)
        assertFalse(c.dialogOpen.value)
        assertTrue(assertIs<CardRun.Finished>(c.run.value).outcome.complete)
    }

    @Test fun importingIntoAFolderWithAProjectKeepsItsEditsAndReportsTheAddedPhotos() = runBlocking {
        val r = rig()
        val card = r.card("A.ARW", "B.ARW")
        val c = r.opening()
        c.named(r, "Grow")
        c.open()
        c.scanned(card)
        c.start()!!.join()
        val temperature = ControlKey("temperature", InterpolationKind.MIRED, SettingValue.Numeric(5500.0))
        r.app.execute(EditCommand.AddKeyframe(temperature, 1, SettingValue.Numeric(6000.0)))
        // Another photo arrives on the card and goes to the same folder.
        Files.writeString(card.resolve("DCIM").resolve("100TEST").resolve("D.ARW"), "raw D")
        c.dismissResult()
        c.open()
        c.scanned(card)
        c.start()!!.join()
        assertEquals(1, assertIs<CardRun.Finished>(c.run.value).outcome.copied)
        assertEquals(2, r.openNames()?.size, "the project keeps its frames")
        assertTrue(r.app.sequence.value!!.project.keyframesByEngine.isNotEmpty())
        val note = assertIs<CardOpen.OpenedWithNote>(c.opening.value).note
        assertTrue(note.contains("1 photo"), note)
        assertTrue(c.dialogOpen.value)
        assertEquals(listOf("20240501-200200_D.ARW"), r.session.sourceReport.value?.added)
    }

    @Test fun unsavedEditsOfThePreviousProjectStopANewImportFromOpening() = runBlocking {
        val r = rig()
        var failSave = false
        val app = AppState(r.scope, autosaveDelayMillis = 3_600_000, saveFile = { f, p ->
            if (failSave) throw IOException("disk full") else ProjectFile.save(f, p)
        })
        val session = Session(r.scope, r.wiring, app, EngineController(r.scope, r.wiring, app), batchSize = r.batchSize)
        r.photos("a.ARW", "b.ARW")
        session.importFolder(r.source).join()
        assertIs<ImportState.Finished>(session.importState.value)
        val before = app.sequence.value!!.project.sourceFolder
        val temperature = ControlKey("temperature", InterpolationKind.MIRED, SettingValue.Numeric(5500.0))
        app.execute(EditCommand.AddKeyframe(temperature, 1, SettingValue.Numeric(6000.0)))
        failSave = true
        val card = r.card("A.ARW", "B.ARW")
        val c = r.opening(session = session)
        c.named(r, "Next")
        c.open()
        c.scanned(card)
        c.start()!!.join()
        assertTrue(assertIs<CardRun.Finished>(c.run.value).outcome.complete)
        val failed = assertIs<CardOpen.Failed>(c.opening.value)
        assertTrue(failed.message.contains("could not be saved"), failed.message)
        assertEquals(before, app.sequence.value!!.project.sourceFolder, "the open project stays open")
        assertTrue(app.sequence.value!!.project.keyframesByEngine.isNotEmpty())
        assertIs<SaveStatus.Failed>(app.saveStatus.value)
    }

    // ---- several timelapses on one card (part 7) ----

    /** Three photos five minutes apart from 20:05 and three from 22:05, named A1..A3 and B1..B3. */
    private fun TestRig.twoShoots(): Path {
        records = { f, _ ->
            val n = f.fileName.toString()
            val hour = if (n.startsWith("A")) 20 else 22
            invented(n, n.substring(1, 2).toInt()).copy(dateTime = "2024:05:01 %02d:%02d:00".format(hour, 5 * n.substring(1, 2).toInt()))
        }
        return card("A1.ARW", "A2.ARW", "A3.ARW", "B1.ARW", "B2.ARW", "B3.ARW")
    }

    private fun CardImportController.names() = summary.value.groups.map { it.name }

    @Test fun twoShootsAnHourApartAreListedTickedWithDefaultNamesAndCopiedToOwnFolders() = runBlocking {
        val r = rig()
        val card = r.twoShoots()
        val c = r.controller()
        c.update { it.copy(destination = r.destination().toString(), sequenceName = "Harbour") }
        c.scanned(card)
        val s = c.summary.value
        assertTrue(s.split)
        assertEquals(listOf("Harbour-1", "Harbour-2"), c.names())
        assertTrue(s.groups.all { it.ticked && it.photos.size == 3 })
        assertTrue(s.canStart, s.problems.toString())
        c.update { it.copy(sequenceName = "") }
        assertEquals(listOf("Sequence-1", "Sequence-2"), c.names())
        assertTrue(c.summary.value.canStart)
        c.update { it.copy(sequenceName = "Harbour") }
        c.start()!!.join()
        val done = assertIs<CardRun.Finished>(c.run.value)
        assertEquals(2, done.groups.size)
        assertTrue(done.outcome.complete)
        assertEquals(0, done.notSelected)
        val dest = r.root.resolve("dest")
        fun list(d: String) = Files.list(dest.resolve(d)).use { st -> st.map { it.fileName.toString() }.sorted().toList() }
        assertEquals(3, list("2024-05-01_Harbour-1").size)
        assertEquals(3, list("2024-05-01_Harbour-2").size)
        assertTrue(list("2024-05-01_Harbour-1").all { it.contains("A") })
        // One sequence turns splitting off.
        c.dismissResult()
        c.update { it.copy(oneSequence = true) }
        assertFalse(c.summary.value.split)
        assertEquals(dest.resolve("2024-05-01_Harbour"), c.summary.value.folder)
    }

    @Test fun changingTheGapRegroupsKeepsTypedNamesAndUntickedGroupsStayOnTheCard() = runBlocking {
        val r = rig()
        val card = r.twoShoots()
        val c = r.controller()
        c.update { it.copy(destination = r.destination().toString(), sequenceName = "H") }
        c.scanned(card)
        val first = c.summary.value.groups[0].key
        val second = c.summary.value.groups[1].key
        c.update { it.copy(groupNames = mapOf(first to "Typed"), unticked = setOf(second)) }
        assertEquals(listOf("Typed", "H-2"), c.names())
        assertEquals(3, c.summary.value.notSelected)
        c.update { it.copy(gapMinutes = 1) }
        // At one minute every photo of a shoot is its own group; the first still starts with the same photo.
        assertEquals(6, c.summary.value.groups.size)
        assertEquals("Typed", c.summary.value.groups[0].name)
        c.update { it.copy(gapMinutes = 600) }
        assertFalse(c.summary.value.split)
        c.update { it.copy(gapMinutes = null) }
        assertEquals(listOf("Typed", "H-2"), c.names())
        c.start()!!.join()
        val done = assertIs<CardRun.Finished>(c.run.value)
        assertEquals(3, done.notSelected)
        assertEquals(1, done.groups.size)
        assertTrue(Files.isDirectory(r.root.resolve("dest").resolve("2024-05-01_Typed")))
        assertFalse(Files.exists(r.root.resolve("dest").resolve("2024-05-01_H-2")))
    }

    @Test fun twoTickedGroupsWithOneFolderStopTheImport() = runBlocking {
        val r = rig()
        val card = r.twoShoots()
        val c = r.controller()
        c.update { it.copy(destination = r.destination().toString(), sequenceName = "H", datePrefix = false) }
        c.scanned(card)
        val g = c.summary.value.groups
        c.update { it.copy(groupNames = mapOf(g[0].key to "Same", g[1].key to "same")) }
        assertFalse(c.summary.value.canStart)
        assertTrue(c.summary.value.problems.any { it.contains("same folder") })
        assertNull(c.start())
        c.update { it.copy(unticked = setOf(g[1].key)) }
        assertTrue(c.summary.value.canStart)
    }

    @Test fun aFailureInOneGroupDoesNotStopTheOthersAndOnlyCompleteGroupsCountAsComplete() = runBlocking {
        val r = rig()
        val card = r.twoShoots()
        val hooks = object : CopyHooks() {
            override fun wrapOutput(part: Path, out: OutputStream): OutputStream {
                if (part.fileName.toString().contains("_A2.ARW")) throw IOException("the disk said no")
                return out
            }
        }
        val c = r.controller(copier = CardCopy(space(Long.MAX_VALUE), hooks = hooks))
        c.update { it.copy(destination = r.destination().toString(), sequenceName = "H") }
        c.scanned(card)
        c.start()!!.join()
        val done = assertIs<CardRun.Finished>(c.run.value)
        assertFalse(done.groups[0].outcome.complete)
        assertTrue(done.groups[1].outcome.complete)
        assertEquals(3, done.groups[1].outcome.copied)
        assertFalse(done.outcome.complete)
        assertEquals(1, done.outcome.failed.size)
        assertNull(c.openGroup(done.groups[0].key))
        OffscreenRenderer.render("card-import-split-result", 700, 900) { KeylapseTheme { CardImportOverlay(c) } }
    }

    @Test fun theGroupListRendersOffscreen() = runBlocking {
        val r = rig()
        val card = r.twoShoots()
        val c = r.controller()
        c.update { it.copy(destination = r.destination().toString(), sequenceName = "H") }
        c.open()
        c.scanned(card)
        assertTrue(c.summary.value.split)
        val shot = OffscreenRenderer.render("card-import-split-list", 700, 900) { KeylapseTheme { CardImportOverlay(c) } }
        assertTrue(shot.file.toFile().isFile)
    }
}
