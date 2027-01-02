package io.github.brianm998.keylapse.render

import io.github.brianm998.keylapse.core.SettingValue
import io.github.brianm998.keylapse.engine.Detection
import io.github.brianm998.keylapse.engine.FinalsMaker
import io.github.brianm998.keylapse.engine.PhotoFormat
import io.github.brianm998.keylapse.engine.RawEngine
import io.github.brianm998.keylapse.video.FrameRate
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*

class ResumeRenderTest {
    private val root = Files.createTempDirectory("resume render ")
    private val source = ResumeFixtures.sourceFolder(root)
    private val journal = root.resolve("work/final")
    private val rate = FrameRate(24)

    @AfterTest fun cleanup() { root.toFile().deleteRecursively() }

    private fun render(
        output: Path,
        engines: (Path) -> io.github.brianm998.keylapse.engine.RawEngine = ResumeFixtures.engines(),
        plan: ChunkPlan = ResumeFixtures.plan(source),
        directory: Path = journal,
        restart: Boolean = false,
        lockedVersion: String? = null,
    ) = FinalRender(engines, HashingEncoder(), lockedVersion = lockedVersion).render(plan, rate, output, directory, restart)

    /** An uninterrupted render of the same inputs, for comparison. */
    private fun reference(): String = runBlocking {
        val out = root.resolve("reference.mov")
        assertEquals(RenderEvent.Complete(out), render(out, directory = root.resolve("reference-work")).last())
        Files.readString(out)
    }

    private fun interruptAt(chunk: Int, output: Path) = runBlocking {
        val engines = ResumeFixtures.engines { if (it == chunk) throw CancellationException("stop") }
        assertFailsWith<CancellationException> { render(output, engines).collect { } }
    }

    @Test fun continuesAfterTheLastFinishedChunkAndEqualsAnUninterruptedRender() = runBlocking {
        val out = root.resolve("movie.mov")
        interruptAt(2, out)
        assertFalse(Files.exists(out))
        val read = RenderJournal.read(journal)
        assertEquals(listOf(0, 1), (read as RenderJournal.Read.Found).journal.chunks.map { it.number })

        val rendered = mutableListOf<Int>()
        val engines = ResumeFixtures.engines { rendered += it }
        val events = render(out, engines).toList()
        assertEquals(RenderEvent.Complete(out), events.last())
        assertEquals(1, events.filterIsInstance<RenderEvent.Resumed>().size)
        assertEquals(listOf(0, 1), rendered) // only the two chunks after the finished ones
        assertEquals(reference(), Files.readString(out))
        assertEquals(76, Files.readString(out).lines().count { it.isNotEmpty() })
        assertFalse(Files.exists(journal.resolve(RenderJournal.FILE)))
    }

    @Test fun discardsTheInterruptedChunkAndRendersItAgain() = runBlocking {
        val out = root.resolve("movie.mov")
        interruptAt(2, out)
        // Leftovers of the interrupted chunk, as a kill would leave them.
        Files.createDirectories(journal.resolve("segment0002")).resolve("f000.tif").let { Files.writeString(it, "partial") }
        Files.writeString(journal.resolve("segment0002.mov"), "partial")
        Files.writeString(journal.resolve("engine/frame-00051.tif"), "partial")
        assertEquals(RenderEvent.Complete(out), render(out).last())
        assertEquals(reference(), Files.readString(out))
    }

    @Test fun aChangedSegmentIsRenderedAgain() = runBlocking {
        val out = root.resolve("movie.mov")
        interruptAt(3, out)
        Files.writeString(journal.resolve("segment0001.mov"), "tampered")
        val events = render(out).toList()
        assertTrue(events.any { it is RenderEvent.Restarting && "Segment 2" in it.reason })
        assertEquals(RenderEvent.Complete(out), events.last())
        assertEquals(reference(), Files.readString(out))
    }

    @Test fun refusesAndSaysWhyWhenInputsDiffer() = runBlocking {
        val out = root.resolve("movie.mov")
        interruptAt(2, out)
        fun refusal(engines: (Path) -> io.github.brianm998.keylapse.engine.RawEngine = ResumeFixtures.engines(), plan: ChunkPlan = ResumeFixtures.plan(source)): String {
            val events = runBlocking { render(out, engines, plan).toList() }
            return assertIs<RenderEvent.ResumeRefused>(events.last()).differences.joinToString()
        }
        assertTrue("settings" in refusal(plan = ResumeFixtures.plan(source, exposure = 2.0)))
        assertTrue("version" in refusal(ResumeFixtures.engines("2.0")))
        Files.setLastModifiedTime(source.resolve("5.raw"), java.nio.file.attribute.FileTime.fromMillis(5))
        assertTrue("source files" in refusal())
        // Nothing was discarded by refusing; --restart discards it and renders from the start.
        assertIs<RenderJournal.Read.Found>(RenderJournal.read(journal))
        val events = render(out, restart = true).toList()
        assertEquals(RenderEvent.Complete(out), events.last())
        assertTrue(events.none { it is RenderEvent.Resumed })
    }

    @Test fun refusesWhenTheWayPicturesAreMadeChanged() = runBlocking {
        val out = root.resolve("movie.mov")
        interruptAt(2, out)
        val raised: (Path) -> RawEngine = { dir ->
            object : RawEngine by ResumeFixtures.engines()(dir) {
                override val finalsRevision = 2
            }
        }
        val events = render(out, raised).toList()
        assertTrue("the way Keylapse makes the pictures" in assertIs<RenderEvent.ResumeRefused>(events.last()).differences.single())
    }

    /** The usual engines with their finals made by another program. */
    private fun withMaker(version: () -> String, beforeChunk: suspend (Int) -> Unit = {}): (Path) -> RawEngine {
        val engines = ResumeFixtures.engines(beforeChunk = beforeChunk)
        return { dir ->
            object : RawEngine by engines(dir) {
                override suspend fun separateFinalsMaker() = FinalsMaker("other-finals", Detection.Installed(version(), Path.of("other")))
            }
        }
    }

    @Test fun theJournalNamesTheEngineItselfUnlessAnotherProgramMakesTheFinals() = runBlocking {
        val out = root.resolve("movie.mov")
        fun made() = (RenderJournal.read(journal) as RenderJournal.Read.Found).journal.fingerprint.let { it.engine to it.version }
        interruptAt(1, out)
        assertEquals("fake" to "1.0", made())
        val stopping = withMaker({ "16.1" }) { if (it == 1) throw CancellationException("stop") }
        assertFailsWith<CancellationException> { render(out, stopping, restart = true).collect { } }
        assertEquals("other-finals" to "16.1", made())
        assertEquals(RenderEvent.Complete(out), render(out, withMaker({ "16.1" }), lockedVersion = "16.1").last())
        assertEquals(reference(), Files.readString(out))
    }

    @Test fun finalsOfTwoProgramsAreNeverMixed() = runBlocking {
        val out = root.resolve("movie.mov")
        interruptAt(2, out)
        // The same version number in both, so only the program differs.
        assertIs<RenderEvent.ResumeRefused>(render(out, withMaker({ "1.0" })).last())
        assertFalse(Files.exists(out))
    }

    @Test fun theLockedVersionIsThatOfTheProgramMakingTheFinals() = runBlocking {
        val out = root.resolve("movie.mov")
        var version = "16.1"
        val failed = assertIs<RenderEvent.Failed>(render(out, withMaker({ version }) { if (it == 1) version = "16.2" }, lockedVersion = "16.1").last())
        assertTrue("other-finals" in failed.reason && "16.1" in failed.reason && "16.2" in failed.reason, failed.reason)
    }

    /** An export stopped before two controls were added has frame settings with two entries fewer: it is refused, never mixed. */
    @Test fun anExportFromBeforeNewControlsWereAddedIsRefusedNotMixed() = runBlocking {
        val out = root.resolve("movie.mov")
        interruptAt(2, out)
        val wider = ChunkPlan(
            ResumeFixtures.plan(source).jobs.map { it.copy(settings = it.settings + mapOf("vibrance" to SettingValue.Numeric(0.0), "saturation" to SettingValue.Numeric(0.0))) },
            40, 30,
        )
        val events = render(out, plan = wider).toList()
        val why = assertIs<RenderEvent.ResumeRefused>(events.last()).differences.joinToString()
        assertTrue("settings" in why, why)
        assertTrue(events.none { it is RenderEvent.Resumed })
        // The earlier chunks are untouched until the owner chooses to start again.
        assertIs<RenderJournal.Read.Found>(RenderJournal.read(journal))
        assertEquals(RenderEvent.Complete(out), render(out, plan = wider, restart = true).toList().last())
    }

    @Test fun refusesWhenTheExportSettingsDiffer() = runBlocking {
        val out = root.resolve("movie.mov")
        interruptAt(2, out)
        val events = FinalRender(ResumeFixtures.engines(), HashingEncoder()).render(ResumeFixtures.plan(source), FrameRate(25), out, journal).toList()
        assertTrue("export settings" in assertIs<RenderEvent.ResumeRefused>(events.last()).differences.joinToString())
    }

    @Test fun anExportCannotBeContinuedInAnotherFormat() = runBlocking {
        val out = root.resolve("movie.mov")
        interruptAt(2, out)
        for (other in listOf(PhotoFormat.TIFF8, PhotoFormat.JPEG)) {
            val events = FinalRender(ResumeFixtures.engines(), HashingEncoder(), format = other)
                .render(ResumeFixtures.plan(source), rate, out, journal).toList()
            assertTrue("export settings" in assertIs<RenderEvent.ResumeRefused>(events.last()).differences.joinToString(), "$other")
        }
        assertIs<RenderJournal.Read.Found>(RenderJournal.read(journal))
        // The same format still continues.
        assertTrue(render(out).toList().any { it is RenderEvent.Resumed })
    }

    /** The text hashed for a 16-bit or 8-bit TIFF export is the one written before formats existed, so older journals continue. */
    @Test fun aJournalFromBeforeFormatsExistedStillContinues() = runBlocking {
        val out = root.resolve("movie.mov")
        for ((format, bits) in listOf(PhotoFormat.TIFF16 to 16, PhotoFormat.TIFF8 to 8)) {
            Files.deleteIfExists(out)
            val work = root.resolve("old-$bits")
            val engines = ResumeFixtures.engines { if (it == 2) throw CancellationException("stop") }
            assertFailsWith<CancellationException> {
                FinalRender(engines, HashingEncoder(), format = format).render(ResumeFixtures.plan(source), rate, out, work).collect { }
            }
            val found = (RenderJournal.read(work) as RenderJournal.Read.Found).journal
            val old = "rate=24/1 bits=$bits profile=${io.github.brianm998.keylapse.video.VideoProfile.PRORES_422_HQ} chunk=25 output=${out.toAbsolutePath().parent.toRealPath().resolve(out.fileName)}"
            assertEquals(RenderJournal.sha256(old.toByteArray(Charsets.UTF_8)), found.fingerprint.export, "$format")
            val events = FinalRender(ResumeFixtures.engines(), HashingEncoder(), format = format).render(ResumeFixtures.plan(source), rate, out, work).toList()
            assertEquals(1, events.filterIsInstance<RenderEvent.Resumed>().size, "$format")
            assertEquals(RenderEvent.Complete(out), events.last())
        }
    }

    @Test fun aDamagedJournalRestartsSafely() = runBlocking {
        for (damage in listOf<(String) -> String>({ it.dropLast(40) }, { it.replace("done\t1", "done\t7") }, { "garbage" }, { "" })) {
            val out = root.resolve("movie.mov")
            Files.deleteIfExists(out)
            interruptAt(2, out)
            val file = journal.resolve(RenderJournal.FILE)
            Files.writeString(file, damage(Files.readString(file)))
            val events = render(out).toList()
            assertTrue(events.any { it is RenderEvent.Restarting }, "$events")
            assertEquals(RenderEvent.Complete(out), events.last())
            assertEquals(reference(), Files.readString(out))
            Files.deleteIfExists(root.resolve("reference.mov"))
            root.resolve("reference-work").toFile().deleteRecursively()
            journal.toFile().deleteRecursively()
        }
    }

    @Test fun twoRendersOfTheSameProjectCannotRunAtOnce() = runBlocking {
        val reached = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val first = launch(Dispatchers.IO) {
            render(root.resolve("a.mov"), ResumeFixtures.engines { if (it == 1) { reached.complete(Unit); gate.await() } }).collect { }
        }
        reached.await()
        val second = render(root.resolve("b.mov")).toList()
        assertTrue("Another render" in assertIs<RenderEvent.Failed>(second.last()).reason)
        gate.complete(Unit)
        first.join()
        assertTrue(Files.exists(root.resolve("a.mov")))
        // The lock is released, so a later render may use the folder.
        assertEquals(RenderEvent.Complete(root.resolve("c.mov")), render(root.resolve("c.mov")).last())
    }

    @Test fun resumesAfterTheProcessIsKilledInTheMiddleOfAChunk() = runBlocking {
        val classpath = System.getProperty("keylapse.test.classpath") ?: System.getProperty("java.class.path")
        val out = root.resolve("movie.mov")
        val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
        val child = ProcessBuilder(
            java, "-cp", classpath, "io.github.brianm998.keylapse.render.ResumeCrashMain",
            source.toString(), journal.toString(), out.toString(), "2",
        ).redirectErrorStream(true).start()
        val log = child.inputStream.readBytes().decodeToString()
        assertEquals(137, child.waitFor(), log)
        assertFalse(Files.exists(out))
        // The killed process left its lock file and a half-made chunk behind.
        assertTrue(Files.exists(journal.resolve(RunLock.FILE)))
        val found = RenderJournal.read(journal) as RenderJournal.Read.Found
        assertEquals(2, found.journal.chunks.size)

        val events = render(out).toList()
        assertEquals(RenderEvent.Complete(out), events.last())
        assertEquals(RenderEvent.Resumed(2, 50), events.filterIsInstance<RenderEvent.Resumed>().single())
        assertEquals(reference(), Files.readString(out))
    }

    /** The counts of a continued render start from the finished chunks. The journal's format has no stage in it, so older ones resume as before. */
    @Test fun aContinuedRenderStartsItsCountsFromTheFinishedChunks() = runBlocking {
        val out = root.resolve("movie.mov")
        interruptAt(2, out)
        assertFalse(Files.readString(journal.resolve(RenderJournal.FILE)).contains("stage", ignoreCase = true))
        val events = render(out).toList()
        assertEquals(RenderEvent.Complete(out), events.last())
        val develop = events.filterIsInstance<RenderEvent.StageProgress>().filter { it.stage == RenderStage.DEVELOP }
        val encode = events.filterIsInstance<RenderEvent.StageProgress>().filter { it.stage == RenderStage.ENCODE }
        assertEquals(RenderEvent.StageProgress(RenderStage.DEVELOP, 50, 76), develop.first())
        assertEquals(RenderEvent.StageProgress(RenderStage.ENCODE, 50, 76), encode.first())
        assertEquals(RenderEvent.StageProgress(RenderStage.DEVELOP, 76, 76), develop.last())
        assertEquals(RenderEvent.StageProgress(RenderStage.ENCODE, 76, 76), encode.last())
        assertEquals(listOf(RenderStage.DEVELOP, RenderStage.ENCODE, RenderStage.JOIN), events.filterIsInstance<RenderEvent.StagesPlanned>().single().stages)
    }

    @Test fun journalRoundTripsAndRejectsEdits() {
        val fingerprint = RenderFingerprint("e", "1", "a", "b", "c")
        val j = RenderJournal(
            fingerprint, 3, 25, null,
            listOf(JournalChunk(0, 0, 0, "", null, listOf(MissingFrame(4, Path.of("a b/4.raw"), "bad\ttab\nline")))),
        )
        assertEquals(RenderJournal.Read.Found(j), RenderJournal.parse(j.text()))
        assertIs<RenderJournal.Read.Damaged>(RenderJournal.parse(j.text().replace("plan\t3", "plan\t9")))
    }

    // ---- saving the photos ----

    private val shots = Files.createDirectories(root.resolve("out")).resolve("shots")
    private val unfinished = shots.resolveSibling("shots.unfinished")

    private fun renderSaving(
        save: SaveMode,
        output: Path? = root.resolve("movie.mov"),
        folder: Path = shots,
        engines: (Path) -> io.github.brianm998.keylapse.engine.RawEngine = ResumeFixtures.engines(),
        directory: Path = journal,
        restart: Boolean = false,
    ) = FinalRender(engines, HashingEncoder(), save = save)
        .render(ResumeFixtures.plan(source), rate, output.takeIf { save.video }, directory, restart, folder.takeIf { save.photos })

    private fun interruptSaving(save: SaveMode, chunk: Int) = runBlocking {
        val engines = ResumeFixtures.engines { if (it == chunk) throw CancellationException("stop") }
        assertFailsWith<CancellationException> { renderSaving(save, engines = engines).collect { } }
    }

    /** Frame number to checksum of every photo in a folder. */
    private fun checksums(folder: Path): Map<String, String> = Files.list(folder).use { s ->
        s.toList().associate { it.fileName.toString().substringAfter('_') to RenderJournal.sha256(it) }
    }

    private fun referencePhotos(): Map<String, String> = runBlocking {
        val other = Files.createDirectories(root.resolve("ref")).resolve("shots")
        assertIs<RenderEvent.Complete>(renderSaving(SaveMode.PHOTOS, folder = other, directory = root.resolve("reference-work")).last())
        checksums(other)
    }

    @Test fun aStoppedPhotoExportContinuesFromItsFinishedChunks() = runBlocking {
        interruptSaving(SaveMode.PHOTOS, 2)
        val chunks = (RenderJournal.read(journal) as RenderJournal.Read.Found).journal.chunks
        assertEquals(listOf(25, 25), chunks.map { it.photos.size })
        assertEquals((1..50).map { "shots_%05d.tif".format(it) }, Files.list(unfinished).use { s -> s.map { it.fileName.toString() }.sorted().toList() })
        // A photo of the interrupted chunk that the journal does not know is a leftover and is not kept.
        Files.writeString(unfinished.resolve("shots_00051.tif"), "partial")
        val rendered = mutableListOf<Int>()
        val events = renderSaving(SaveMode.PHOTOS, engines = ResumeFixtures.engines { rendered += it }).toList()
        assertEquals(RenderEvent.Complete(null, shots), events.last())
        assertEquals(listOf(0, 1), rendered)
        assertEquals(1, events.filterIsInstance<RenderEvent.Resumed>().size)
        assertEquals(referencePhotos(), checksums(shots))
        assertEquals(76, checksums(shots).size)
        assertFalse(Files.exists(unfinished))
        assertFalse(Files.exists(journal.resolve(RenderJournal.FILE)))
    }

    private fun photoChange(label: String, change: (Path) -> Unit) = runBlocking {
        interruptSaving(SaveMode.PHOTOS, 3)
        change(unfinished.resolve("shots_00030.tif")) // in chunk 1
        val rendered = mutableListOf<Int>()
        val events = renderSaving(SaveMode.PHOTOS, engines = ResumeFixtures.engines { rendered += it }).toList()
        assertTrue(events.any { it is RenderEvent.Restarting && "Segment 2" in it.reason }, label)
        assertEquals(RenderEvent.Complete(null, shots), events.last(), label)
        assertEquals(listOf(0, 1, 2), rendered, "chunk 1 and the ones after it are made again: $label")
        assertEquals(referencePhotos(), checksums(shots), label)
    }

    @Test fun aMissingPhotoMakesItsChunkBeRedone() = photoChange("missing") { Files.delete(it) }

    @Test fun aChangedPhotoMakesItsChunkBeRedone() = photoChange("changed") { Files.writeString(it, "tampered") }

    @Test fun aPhotoOfAnEarlierChunkThatChangedRedoesFromThere() = runBlocking {
        interruptSaving(SaveMode.BOTH, 2)
        Files.write(unfinished.resolve("shots_00003.tif"), ByteArray(10))
        val rendered = mutableListOf<Int>()
        val events = renderSaving(SaveMode.BOTH, engines = ResumeFixtures.engines { rendered += it }).toList()
        assertEquals(listOf(0, 1, 2, 3), rendered)
        val out = root.resolve("movie.mov")
        assertEquals(RenderEvent.Complete(out, shots), events.last())
        assertEquals(reference(), Files.readString(out))
        assertEquals(referencePhotos(), checksums(shots))
    }

    @Test fun theChoiceAndTheFolderAreWhatAStoppedExportIsCheckedAgainst() = runBlocking {
        interruptSaving(SaveMode.BOTH, 2)
        val other = shots.resolveSibling("other")
        assertTrue("photo folder" in assertIs<RenderEvent.ResumeRefused>(renderSaving(SaveMode.BOTH, folder = other).last()).differences.joinToString())
        assertIs<RenderEvent.ResumeRefused>(renderSaving(SaveMode.VIDEO).last())
        assertIs<RenderEvent.ResumeRefused>(renderSaving(SaveMode.PHOTOS).last())
        assertIs<RenderJournal.Read.Found>(RenderJournal.read(journal))
        assertEquals(RenderEvent.Complete(root.resolve("movie.mov"), shots), renderSaving(SaveMode.BOTH).last())
    }

    /** A video-only render is fingerprinted as it always was, so a journal written before photos could be saved still continues. */
    @Test fun aVideoJournalKeepsItsEarlierFingerprintAndHasNoPhotos() = runBlocking {
        val out = root.resolve("movie.mov")
        interruptAt(2, out)
        val found = (RenderJournal.read(journal) as RenderJournal.Read.Found).journal
        val target = out.toAbsolutePath().parent.toRealPath().resolve(out.fileName)
        val earlier = "rate=24/1 bits=16 profile=${io.github.brianm998.keylapse.video.ExportSettings().profile} chunk=25 output=$target"
        assertEquals(RenderJournal.sha256(earlier.toByteArray()), found.fingerprint.export)
        assertTrue(found.chunks.all { it.photos.isEmpty() })
        assertFalse(Files.readString(journal.resolve(RenderJournal.FILE)).contains("photo\t"))
        assertEquals(RenderEvent.Complete(out), render(out).last())
    }
}
