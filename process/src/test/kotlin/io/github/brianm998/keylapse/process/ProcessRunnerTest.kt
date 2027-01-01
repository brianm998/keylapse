package io.github.brianm998.keylapse.process

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.io.TempDir
import java.nio.charset.Charset
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class ProcessRunnerTest {
    @TempDir
    lateinit var dir: Path

    private val runner = ProcessRunner(killGrace = 3.seconds)
    private val acceptAll = OutputCheck { Verdict.Accepted }

    private fun log(name: String = "job.log", tail: Int = 20) = JobLog(dir.resolve(name), tail)

    private fun alive(pid: Long) = ProcessHandle.of(pid).map { it.isAlive }.orElse(false)

    private suspend fun waitUntil(what: String, condition: () -> Boolean) {
        withTimeout(30.seconds) { while (!condition()) delay(25) }
    }

    @Test
    fun `exit code 0 with a bad output is not a success`() = runBlocking {
        val result = log().use { runner.run(ProcessSpec(FakeTool.command("exit", "0")), it) { Verdict.Rejected("no output file") } }
        assertEquals(Ending.EXITED, result.ending)
        assertEquals(0, result.exitCode)
        assertEquals(Verdict.Rejected("no output file"), result.verdict)
        assertFalse(result.accepted)
    }

    @Test
    fun `a nonzero exit code can still be accepted when the caller says so`() = runBlocking {
        val result = log().use { runner.run(ProcessSpec(FakeTool.command("exit", "3")), it) { e -> assertEquals(3, e.exitCode); Verdict.Accepted } }
        assertEquals(3, result.exitCode)
        assertTrue(result.accepted)
    }

    @Test
    fun `output check sees the file the tool wrote`() = runBlocking {
        val out = dir.resolve("out.txt")
        val result = log().use {
            runner.run(ProcessSpec(FakeTool.command("write", out.toString(), "hello")), it) {
                if (Files.exists(out) && Files.size(out) == 5L) Verdict.Accepted else Verdict.Rejected("missing")
            }
        }
        assertTrue(result.accepted)
    }

    @Test
    fun `a hang is ended by the total timeout`() = runBlocking {
        val pidFile = dir.resolve("pid")
        val result = log().use {
            runner.run(ProcessSpec(FakeTool.command("spawn", pidFile.toString()), totalTimeout = 3.seconds), it, acceptAll)
        }
        assertEquals(Ending.TIMED_OUT, result.ending)
        assertNull(result.exitCode)
        assertFalse(result.accepted)
        // The child it started is gone too, if it got as far as starting one.
        if (Files.exists(pidFile)) assertFalse(alive(Files.readString(pidFile).trim().toLong()))
    }

    @Test
    fun `a silent hang is ended by the stall timeout long before the total timeout`() = runBlocking {
        val started = System.nanoTime()
        val result = log().use {
            runner.run(ProcessSpec(FakeTool.command("silent-hang"), totalTimeout = 120.seconds, stallTimeout = 2.seconds), it, acceptAll)
        }
        assertEquals(Ending.STALLED, result.ending)
        assertTrue((System.nanoTime() - started) < 60_000_000_000L)
    }

    @Test
    fun `output counts as progress`() = runBlocking {
        val result = log().use {
            runner.run(ProcessSpec(FakeTool.command("chatter"), totalTimeout = 4.seconds, stallTimeout = 2.seconds), it, acceptAll)
        }
        assertEquals(Ending.TIMED_OUT, result.ending)
        assertTrue(result.tail.any { it == "out| tick" })
    }

    @Test
    fun `consumed lines stay out of the log and other lines stay in`() = runBlocking {
        val seen = java.util.Collections.synchronizedList(mutableListOf<String>())
        val listener: (String, String) -> Boolean = { stream, line ->
            seen += "$stream:$line"
            stream == "out" && (line.startsWith("frame=") || line.startsWith("fps=") || line.startsWith("progress="))
        }
        val result = log(tail = 5).use {
            runner.run(ProcessSpec(FakeTool.command("progress", "200"), lineListener = listener), it, acceptAll)
        }
        assertEquals(Ending.EXITED, result.ending)
        val logged = Files.readAllLines(result.logPath)
        assertTrue(logged.none { it.startsWith("out| frame=") || it.startsWith("out| fps=") || it.startsWith("out| progress=") }, "$logged")
        assertTrue("err| real error from the tool" in logged)
        assertTrue("out| a line that is not progress" in logged)
        assertTrue(result.tail.none { "frame=" in it || "progress=" in it }, "${result.tail}")
        assertTrue("out:frame=200" in seen)
    }

    @Test
    fun `an exception in the listener does not stop the reading and the line is logged`() = runBlocking {
        val calls = java.util.concurrent.atomic.AtomicInteger()
        val listener: (String, String) -> Boolean = { _, _ -> calls.incrementAndGet(); error("listener broke") }
        val result = log().use {
            runner.run(ProcessSpec(FakeTool.command("progress", "20"), lineListener = listener), it, acceptAll)
        }
        assertEquals(Ending.EXITED, result.ending)
        assertTrue(result.accepted)
        val logged = Files.readAllLines(result.logPath)
        assertTrue("out| frame=20" in logged)
        assertTrue("out| a line that is not progress" in logged)
        assertTrue(calls.get() > 40)
    }

    @Test
    fun `consumed lines still count as progress for the stall timeout`() = runBlocking {
        val result = log().use {
            runner.run(
                ProcessSpec(FakeTool.command("chatter"), totalTimeout = 4.seconds, stallTimeout = 2.seconds, lineListener = { _, _ -> true }),
                it,
                acceptAll,
            )
        }
        assertEquals(Ending.TIMED_OUT, result.ending)
        assertTrue(Files.readAllLines(result.logPath).none { it == "out| tick" })
    }

    @Test
    fun `a probe that sees files grow counts as progress`() = runBlocking {
        val file = dir.resolve("growing.bin")
        Files.write(file, byteArrayOf())
        val spec = ProcessSpec(
            FakeTool.command("grow", file.toString()),
            totalTimeout = 5.seconds,
            stallTimeout = 2.seconds,
            progressProbe = { Files.size(file) },
        )
        val result = log().use { runner.run(spec, it, acceptAll) }
        assertEquals(Ending.TIMED_OUT, result.ending)
    }

    @Test
    fun `heavy output on both streams does not block and is logged in full`() = runBlocking {
        val lines = 50_000
        val result = log(tail = 10).use {
            runner.run(ProcessSpec(FakeTool.command("flood", lines.toString()), totalTimeout = 120.seconds), it, acceptAll)
        }
        assertEquals(Ending.EXITED, result.ending)
        assertEquals(0, result.exitCode)
        assertEquals(10, result.tail.size)
        val logged = Files.readAllLines(result.logPath)
        assertEquals(lines, logged.count { it.startsWith("out| o") })
        assertEquals(lines, logged.count { it.startsWith("err| e") })
        assertTrue(logged.any { it.startsWith("out| o${lines - 1} ") })
        assertTrue(logged.any { it.startsWith("err| e${lines - 1} ") })
    }

    @Test
    fun `cancelling ends the process and its child and nothing else`() = runBlocking {
        val pidFile = dir.resolve("pid")
        val bystander = ProcessBuilder(FakeTool.command("hang")).start()
        try {
            val job = async(Dispatchers.Default) {
                log().use { runner.run(ProcessSpec(FakeTool.command("spawn", pidFile.toString())), it, acceptAll) }
            }
            waitUntil("child started") { Files.exists(pidFile) && Files.size(pidFile) > 0 }
            val childPid = Files.readString(pidFile).trim().toLong()
            val parent = ProcessHandle.of(childPid).get().parent().orElse(null)
            assertNotNull(parent)
            assertTrue(alive(childPid))

            job.cancel()
            assertFailsWith<CancellationException> { job.await() }

            waitUntil("child gone") { !alive(childPid) }
            assertFalse(parent.isAlive)
            assertTrue(bystander.isAlive)
            assertTrue(Files.readAllLines(dir.resolve("job.log")).any { it == "-- cancelled" })
        } finally {
            bystander.destroyForcibly()
        }
    }

    @Test
    fun `arguments and paths with spaces quotes and non-ASCII letters arrive intact`() = runBlocking {
        val tricky = listOf(
            "plain",
            "with space",
            "two  spaces and\ttab",
            "say \"hi\"",
            "it's",
            "trailing backslash\\",
            "back\\\\slashes \"and\" quotes\\",
            "",
            "100% \$HOME `ls` & | > < ; *",
            "Zoë Müller – 写真 – ñandú",
        )
        val jnu = Charset.forName(System.getProperty("sun.jnu.encoding") ?: "UTF-8")
        assumeTrue(tricky.all { jnu.newEncoder().canEncode(it) }, "This system's argument encoding cannot hold non-ASCII text")
        val folder = Files.createDirectories(dir.resolve("my folder \"x\" Zoë 写真".replace("\"", "'")))
        val out = folder.resolve("out file ü.txt")
        val args = tricky.filter { it.isNotEmpty() }
        val result = log().use {
            runner.run(ProcessSpec(FakeTool.command("args", out.toString()) + args, workingDirectory = folder), it) {
                if (Files.exists(out)) Verdict.Accepted else Verdict.Rejected("no output")
            }
        }
        assertTrue(result.accepted, result.toString())
        assertEquals(args, String(Files.readAllBytes(out), Charsets.UTF_8).split("\n"))
    }

    @Test
    fun `a program that does not exist is reported, not thrown`() = runBlocking {
        val result = log().use { runner.run(ProcessSpec(listOf(dir.resolve("no such program").toString())), it, acceptAll) }
        assertEquals(Ending.START_FAILED, result.ending)
        assertNotNull(result.startError)
        assertFalse(result.accepted)
    }

    @Test
    fun `an empty command is refused`() {
        assertFailsWith<IllegalArgumentException> { ProcessSpec(emptyList()) }
    }

    @Test
    fun `windows quoting follows the C runtime rules`() {
        assertEquals("plain", quoteWindowsArgument("plain"))
        assertEquals("\"a b\"", quoteWindowsArgument("a b"))
        assertEquals("\"say \\\"hi\\\"\"", quoteWindowsArgument("say \"hi\""))
        assertEquals("\"dir with space\\\\\"", quoteWindowsArgument("dir with space\\"))
        assertEquals("\"\"", quoteWindowsArgument(""))
        assertEquals(listOf("prog", "\"a b\""), platformArguments(listOf("prog", "a b"), windows = true))
        assertEquals(listOf("prog", "a b"), platformArguments(listOf("prog", "a b"), windows = false))
    }
}
