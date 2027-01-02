package io.github.brianm998.keylapse.engine.adobe.lightroom

import io.github.brianm998.keylapse.engine.adobe.AdobeApps
import io.github.brianm998.keylapse.process.Ending
import io.github.brianm998.keylapse.process.JobLog
import io.github.brianm998.keylapse.process.ProcessResult
import io.github.brianm998.keylapse.process.ProcessRunner
import io.github.brianm998.keylapse.process.ProcessSpec
import io.github.brianm998.keylapse.process.Verdict
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/** Starting, finding and quitting Lightroom Classic. Tests use a stand-in, so none of them starts the real one. */
interface LightroomApp {
    fun isRunning(): Boolean

    /** Starts Lightroom in the background on [catalog]. Returning says nothing about whether it opened. */
    suspend fun open(catalog: Path)

    /** Asks Lightroom to quit, as its own menu does. It may still be open afterwards; it is never forced. */
    suspend fun quit(): QuitAnswer
}

enum class QuitAnswer {
    ASKED,

    /** macOS does not let Keylapse control Lightroom. */
    REFUSED,
}

/** The real program, at [app]. The output of the helper programs goes to [logs]. */
class MacLightroom(private val app: Path, private val logs: Path) : LightroomApp {
    override fun isRunning(): Boolean = isRunning(EXECUTABLE)

    override suspend fun open(catalog: Path) {
        val run = run("open.log", listOf("/usr/bin/open", "-g", "-a", app.toString(), catalog.toString()), 1.minutes)
        if (run.ending != Ending.EXITED || run.exitCode != 0) {
            throw IOException("macOS could not open Lightroom Classic: ${run.startError ?: run.tail.lastOrNull() ?: run.ending}")
        }
    }

    override suspend fun quit(): QuitAnswer {
        // Long enough to answer macOS's question whether Keylapse may control Lightroom.
        val script = listOf(
            "-e", "with timeout of 120 seconds",
            "-e", """tell application id "${AdobeApps.LIGHTROOM_BUNDLE_ID}" to quit""",
            "-e", "end timeout",
        )
        return answer(run("quit.log", listOf("/usr/bin/osascript") + script, 3.minutes).tail)
    }

    private suspend fun run(log: String, command: List<String>, limit: Duration): ProcessResult {
        Files.createDirectories(logs)
        return JobLog(logs.resolve(log)).use { ProcessRunner().run(ProcessSpec(command, totalTimeout = limit), it) { Verdict.Accepted } }
    }

    internal companion object {
        const val EXECUTABLE = "/Contents/MacOS/Adobe Lightroom Classic"

        fun isRunning(executable: String): Boolean = ProcessHandle.allProcesses().use { all ->
            all.anyMatch { it.info().command().orElse("").endsWith(executable) }
        }

        fun answer(output: List<String>): QuitAnswer =
            if (output.any { "-1743" in it || it.contains("not authorized to send Apple events", ignoreCase = true) }) QuitAnswer.REFUSED else QuitAnswer.ASKED
    }
}
