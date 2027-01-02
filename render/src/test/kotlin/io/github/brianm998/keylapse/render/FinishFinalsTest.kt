package io.github.brianm998.keylapse.render

import io.github.brianm998.keylapse.engine.*
import io.github.brianm998.keylapse.video.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*

/** An engine that keeps a program open between chunks: when it is closed, and what happens when it stops. */
class FinishFinalsTest {
    private val root = Files.createTempDirectory("finish finals ")
    private val source = ResumeFixtures.sourceFolder(root)
    private val journal = root.resolve("work/final")
    private val output = root.resolve("movie.mov")
    private val events = mutableListOf<String>()

    @AfterTest fun cleanup() { root.toFile().deleteRecursively() }

    /** Writes down its chunks and when it is asked to finish. [before] may break a chunk. */
    private fun engines(before: suspend (Int) -> Unit = {}): (Path) -> RawEngine = { dir ->
        val inner = ResumeFixtures.engines { events += "chunk $it"; before(it) }(dir)
        object : RawEngine by inner {
            override suspend fun finishFinals() {
                delay(1) // works only where a cancelled render still lets it
                events += "finish"
                error("must not fail the render")
            }
        }
    }

    private val encoder = object : RenderEncoder by HashingEncoder() {
        private val inner = HashingEncoder()
        override suspend fun join(segments: List<Segment>, expected: ExpectedVideo, target: Path): VideoOutcome {
            events += "join"
            return inner.join(segments, expected, target)
        }
    }

    private fun render(engines: (Path) -> RawEngine) =
        FinalRender(engines, encoder).render(ResumeFixtures.plan(source), FrameRate(24), output, journal)

    @Test fun theProgramIsClosedBeforeTheVideoIsJoined() = runBlocking {
        assertEquals(RenderEvent.Complete(output), render(engines()).last())
        assertEquals(listOf("chunk 0", "chunk 1", "chunk 2", "chunk 3", "finish", "join", "finish"), events)
    }

    @Test fun anEngineThatStopsEndsTheRenderAtOnceAndItCanBeContinued() = runBlocking {
        val seen = render(engines { if (it == 2) throw EngineStoppedException("Lightroom Classic was closed.") }).toList()
        assertEquals("Lightroom Classic was closed.", assertIs<RenderEvent.Failed>(seen.last()).reason)
        assertTrue(seen.none { it is RenderEvent.Retrying || it is RenderEvent.Skipped })
        assertEquals(listOf("chunk 0", "chunk 1", "chunk 2", "finish"), events, "one call, not one per frame")

        events.clear()
        val again = render(engines()).toList()
        assertEquals(2, again.filterIsInstance<RenderEvent.Resumed>().single().chunks)
        assertEquals(RenderEvent.Complete(output), again.last())
        assertEquals(listOf("chunk 0", "chunk 1", "finish", "join", "finish"), events)
    }

    @Test fun theProgramIsClosedWhenTheRenderIsCancelled() = runBlocking {
        val reached = CompletableDeferred<Unit>()
        val work = launch(Dispatchers.Default) { render(engines { if (it == 1) { reached.complete(Unit); awaitCancellation() } }).collect { } }
        reached.await()
        work.cancelAndJoin()
        assertEquals(listOf("chunk 0", "chunk 1", "finish"), events)
    }
}
