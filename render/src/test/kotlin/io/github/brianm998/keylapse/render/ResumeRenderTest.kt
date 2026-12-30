package io.github.brianm998.keylapse.render

import io.github.brianm998.keylapse.core.SettingValue
import io.github.brianm998.keylapse.engine.PhotoFormat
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

    @Test fun journalRoundTripsAndRejectsEdits() {
        val fingerprint = RenderFingerprint("e", "1", "a", "b", "c")
        val j = RenderJournal(
            fingerprint, 3, 25, null,
            listOf(JournalChunk(0, 0, 0, "", null, listOf(MissingFrame(4, Path.of("a b/4.raw"), "bad\ttab\nline")))),
        )
        assertEquals(RenderJournal.Read.Found(j), RenderJournal.parse(j.text()))
        assertIs<RenderJournal.Read.Damaged>(RenderJournal.parse(j.text().replace("plan\t3", "plan\t9")))
    }
}
