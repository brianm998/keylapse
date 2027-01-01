package io.github.brianm998.keylapse.process

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * What to run. The command is a list of arguments, never a shell string: the first element is
 * the program and nothing is interpreted by a shell.
 *
 * @property totalTimeout longest the whole run may take, or null for no limit.
 * @property stallTimeout longest the run may go without progress, or null for no limit.
 *   Progress is any output on either stream, or a change in the value of [progressProbe].
 * @property progressProbe called every [pollInterval] on an I/O thread; a changed return value
 *   counts as progress. Use it for things output does not show, such as output files growing.
 * @property lineListener sees every complete line with the stream it came from (`out` or `err`), on a reader
 *   thread. Returning true consumes the line: it is not written to the [JobLog], so a program that prints
 *   thousands of progress lines cannot push real errors out of the log's tail. A consumed line still counts as
 *   progress for [stallTimeout]. An exception in the listener is ignored and the line is logged as usual.
 */
class ProcessSpec(
    command: List<String>,
    val workingDirectory: Path? = null,
    val environment: Map<String, String> = emptyMap(),
    val totalTimeout: Duration? = null,
    val stallTimeout: Duration? = null,
    val progressProbe: (() -> Any?)? = null,
    val pollInterval: Duration = 50.milliseconds,
    val lineListener: ((stream: String, line: String) -> Boolean)? = null,
) {
    val command: List<String> = command.toList()

    init {
        require(this.command.isNotEmpty()) { "The command needs at least a program" }
        require(this.command[0].isNotBlank()) { "The program name is blank" }
        require(this.command.none { '\u0000' in it }) { "Arguments may not contain NUL" }
        require(pollInterval.isPositive()) { "pollInterval must be positive" }
        require(totalTimeout?.isPositive() != false) { "totalTimeout must be positive" }
        require(stallTimeout?.isPositive() != false) { "stallTimeout must be positive" }
    }
}

/** How a run ended. */
enum class Ending {
    /** The process exited by itself. */
    EXITED,

    /** The total timeout passed; the process and its descendants were ended. */
    TIMED_OUT,

    /** No progress within the stall timeout; the process and its descendants were ended. */
    STALLED,

    /** The program could not be started at all. */
    START_FAILED,
}

/** What the caller's check says about the output. */
sealed interface Verdict {
    data object Accepted : Verdict
    data class Rejected(val reason: String) : Verdict
}

/** What the output check is told: how the run ended and with which exit code. */
data class ProcessExit(val ending: Ending, val exitCode: Int?)

/**
 * The outcome of a run. It has no success flag of its own: [verdict] comes from the caller's
 * output check, and [accepted] is true only when the process exited by itself and that check
 * accepted the output. Exit code 0 alone never makes a run succeed.
 *
 * Cancellation is not a result: [ProcessRunner.run] ends the process and rethrows the
 * [CancellationException]; the log records `cancelled`.
 */
class ProcessResult(
    val ending: Ending,
    /** Null unless the process exited by itself. */
    val exitCode: Int?,
    val verdict: Verdict,
    /** The last lines of output, oldest first, each prefixed with `out| ` or `err| `. */
    val tail: List<String>,
    val logPath: Path,
    val startError: String? = null,
) {
    val accepted: Boolean get() = ending == Ending.EXITED && verdict is Verdict.Accepted

    override fun toString(): String = "ProcessResult(ending=$ending, exitCode=$exitCode, verdict=$verdict, log=$logPath)"
}

/** Decides whether the output is good. Called once, only after the process exited by itself. */
fun interface OutputCheck {
    suspend fun verify(exit: ProcessExit): Verdict
}

/**
 * Runs external programs. Output on both streams is read all the time into the [JobLog], so a
 * full pipe never blocks the program. On timeout, stall or cancellation the process started
 * here and its descendants (found through [ProcessHandle]) are asked to end, then forced after
 * [killGrace]. No other process is touched.
 */
class ProcessRunner(
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val killGrace: Duration = 2.seconds,
    private val drainGrace: Duration = 2.seconds,
) {
    suspend fun run(spec: ProcessSpec, log: JobLog, check: OutputCheck): ProcessResult =
        withContext(dispatcher) {
            log.note("start: " + spec.command.joinToString(" ") { "[$it]" })
            val builder = ProcessBuilder(platformArguments(spec.command))
            spec.workingDirectory?.let { builder.directory(it.toFile()) }
            builder.environment().putAll(spec.environment)
            builder.redirectInput(ProcessBuilder.Redirect.from(nullFile()))
            val process = try {
                builder.start()
            } catch (e: IOException) {
                val message = e.message ?: e.toString()
                log.note("could not start: $message")
                log.flush()
                val rejected = Verdict.Rejected("could not start: $message")
                return@withContext ProcessResult(Ending.START_FAILED, null, rejected, log.tail(), log.path, message)
            }

            val lastProgress = AtomicLong(System.nanoTime())
            // Not children of this coroutine: a read blocked on a pipe cannot be cancelled,
            // and must never hold up cancelling the run.
            val pumpScope = CoroutineScope(dispatcher + SupervisorJob())
            val pumps = listOf(
                pumpScope.launch { pump(process.inputStream, "out", log, lastProgress, spec.lineListener) },
                pumpScope.launch { pump(process.errorStream, "err", log, lastProgress, spec.lineListener) },
            )

            val ending = try {
                watch(spec, process, lastProgress)
            } catch (e: CancellationException) {
                withContext(NonCancellable) {
                    terminate(process)
                    finishPumps(process, pumps, pumpScope)
                    log.note("cancelled")
                    log.flush()
                }
                throw e
            }

            val exitCode = if (ending == Ending.EXITED) process.exitValue() else null
            if (ending != Ending.EXITED) withContext(NonCancellable) { terminate(process) }
            withContext(NonCancellable) { finishPumps(process, pumps, pumpScope) }
            log.note(
                when (ending) {
                    Ending.EXITED -> "exited with code $exitCode"
                    Ending.TIMED_OUT -> "timed out after ${spec.totalTimeout}; ended the process"
                    Ending.STALLED -> "no progress for ${spec.stallTimeout}; ended the process"
                    Ending.START_FAILED -> "not started"
                },
            )
            log.flush()

            val exit = ProcessExit(ending, exitCode)
            val verdict = if (ending == Ending.EXITED) {
                check.verify(exit)
            } else {
                Verdict.Rejected("not finished: $ending")
            }
            if (verdict is Verdict.Rejected) log.note("output rejected: ${verdict.reason}")
            log.flush()
            ProcessResult(ending, exitCode, verdict, log.tail(), log.path)
        }

    /** Waits for exit, the total timeout or the stall timeout. */
    private suspend fun watch(spec: ProcessSpec, process: Process, lastProgress: AtomicLong): Ending {
        val start = System.nanoTime()
        var lastProbe: Any? = probe(spec)
        while (true) {
            if (!process.isAlive) return Ending.EXITED
            val now = System.nanoTime()
            if (spec.totalTimeout != null && now - start >= spec.totalTimeout.inWholeNanoseconds) {
                return Ending.TIMED_OUT
            }
            if (spec.progressProbe != null) {
                val value = probe(spec)
                if (value != lastProbe) {
                    lastProbe = value
                    lastProgress.set(now)
                }
            }
            if (spec.stallTimeout != null && now - lastProgress.get() >= spec.stallTimeout.inWholeNanoseconds) {
                return Ending.STALLED
            }
            delay(spec.pollInterval)
        }
    }

    /** A probe that throws counts as "no change". */
    private fun probe(spec: ProcessSpec): Any? =
        try {
            spec.progressProbe?.invoke()
        } catch (e: Exception) {
            Unit
        }

    /** Ends the process and every descendant it has now: politely first, then forcibly. */
    private suspend fun terminate(process: Process) = withContext(NonCancellable + dispatcher) {
        val handle = process.toHandle()
        // Take the descendants before the parent dies, or they are re-parented and lost.
        val victims = (handle.descendants().toList() + handle).distinct()
        victims.asReversed().forEach { it.destroy() }
        val deadline = System.nanoTime() + killGrace.inWholeNanoseconds
        while (victims.any { it.isAlive } && System.nanoTime() < deadline) delay(20)
        val late = handle.descendants().toList()
        (victims + late).distinct().filter { it.isAlive }.forEach { it.destroyForcibly() }
        withTimeoutOrNull(killGrace) {
            while (process.isAlive) delay(20)
        }
    }

    /**
     * Lets the readers drain what is left in the pipes, then closes the streams. A descendant
     * that outlived the process and keeps a pipe open only delays this by [drainGrace].
     */
    private suspend fun finishPumps(process: Process, pumps: List<Job>, scope: CoroutineScope) {
        withTimeoutOrNull(drainGrace) { pumps.joinAll() }
        scope.cancel()
        // Closing may block on a reader that is stuck; do not wait for it.
        CoroutineScope(dispatcher).launch {
            runCatching { process.inputStream.close() }
            runCatching { process.errorStream.close() }
            runCatching { process.outputStream.close() }
        }
    }

    private fun pump(
        stream: InputStream,
        name: String,
        log: JobLog,
        lastProgress: AtomicLong,
        listener: ((String, String) -> Boolean)?,
    ) {
        fun emit(text: String) {
            val consumed = listener != null && try {
                listener(name, text)
            } catch (e: Exception) {
                false
            }
            if (!consumed) log.line(name, text)
        }
        try {
            val reader = InputStreamReader(stream, StandardCharsets.UTF_8)
            val buffer = CharArray(8192)
            val line = StringBuilder()
            while (true) {
                val n = reader.read(buffer)
                if (n < 0) break
                lastProgress.set(System.nanoTime())
                for (i in 0 until n) {
                    val c = buffer[i]
                    if (c == '\n') {
                        if (line.isNotEmpty() && line.last() == '\r') line.setLength(line.length - 1)
                        emit(line.toString())
                        line.setLength(0)
                    } else {
                        line.append(c)
                        if (line.length >= MAX_LINE_CHARS) {
                            emit(line.toString())
                            line.setLength(0)
                        }
                    }
                }
            }
            if (line.isNotEmpty()) emit(line.toString())
        } catch (e: IOException) {
            // The stream was closed under us after the process ended.
        }
    }

    private companion object {
        const val MAX_LINE_CHARS = 16_384
    }
}

private fun nullFile(): File = File(if (isWindows()) "NUL" else "/dev/null")

private fun isWindows(): Boolean = System.getProperty("os.name").startsWith("Windows", ignoreCase = true)

/**
 * Java does not escape quotes in arguments on Windows, and the receiving program splits the
 * command line by the Microsoft C rules. Quote the arguments that need it so each one
 * arrives intact. The program (first element) is left to Java. Elsewhere nothing changes.
 */
internal fun platformArguments(command: List<String>, windows: Boolean = isWindows()): List<String> =
    if (!windows) command else command.mapIndexed { i, a -> if (i == 0) a else quoteWindowsArgument(a) }

internal fun quoteWindowsArgument(argument: String): String {
    if (argument.isNotEmpty() && argument.none { it == ' ' || it == '\t' || it == '"' }) return argument
    val out = StringBuilder("\"")
    var backslashes = 0
    for (c in argument) {
        when (c) {
            '\\' -> backslashes++
            '"' -> {
                out.append("\\".repeat(backslashes * 2 + 1)).append('"')
                backslashes = 0
            }
            else -> {
                out.append("\\".repeat(backslashes)).append(c)
                backslashes = 0
            }
        }
    }
    out.append("\\".repeat(backslashes * 2)).append('"')
    return out.toString()
}
