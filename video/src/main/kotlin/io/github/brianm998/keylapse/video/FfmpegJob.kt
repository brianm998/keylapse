package io.github.brianm998.keylapse.video

import io.github.brianm998.keylapse.process.JobLog
import io.github.brianm998.keylapse.process.OutputCheck
import io.github.brianm998.keylapse.process.ProcessRunner
import io.github.brianm998.keylapse.process.ProcessSpec
import io.github.brianm998.keylapse.process.Verdict
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours

sealed interface VideoOutcome {
    data class Done(val file: Path, val info: StreamInfo) : VideoOutcome
    data class Failed(val reason: String) : VideoOutcome
}

/**
 * Runs one ffmpeg command that writes to a temporary name in the destination folder, checks
 * the result, and only then renames it to [target]. An exit code never decides anything.
 */
internal class FfmpegJob(
    private val prober: Prober,
    private val runner: ProcessRunner,
    private val totalTimeout: Duration = 6.hours,
) {
    suspend fun run(
        target: Path,
        overwrite: Boolean,
        expected: ExpectedVideo,
        log: JobLog,
        onFrames: ((Int) -> Unit)? = null,
        command: (temp: Path) -> List<String>,
    ): VideoOutcome {
        val dir = target.toAbsolutePath().parent ?: return VideoOutcome.Failed("No destination folder for $target")
        if (!overwrite && Files.exists(target)) return VideoOutcome.Failed("$target exists and may not be replaced")
        Files.createDirectories(dir)
        val temp = dir.resolve(".${target.fileName}.${System.nanoTime()}.part")
        try {
            val result = runner.run(
                ProcessSpec(
                    command(temp),
                    totalTimeout = totalTimeout,
                    lineListener = if (onFrames == null) null else { stream, line -> stream == "out" && consumeProgress(line, onFrames) },
                ),
                log,
                OutputCheck { exit -> if (exit.exitCode == 0) Verdict.Accepted else Verdict.Rejected("ffmpeg exit ${exit.exitCode}") },
            )
            if (!result.accepted) {
                return VideoOutcome.Failed("ffmpeg failed: ${(result.verdict as? Verdict.Rejected)?.reason ?: result.ending}")
            }
            if (!Files.isRegularFile(temp) || Files.size(temp) == 0L) return VideoOutcome.Failed("ffmpeg wrote no output")
            val info = prober.probe(temp, countFrames = true, log) ?: return VideoOutcome.Failed("Could not probe the output")
            val problems = ProbeParser.mismatches(info, expected)
            if (problems.isNotEmpty()) return VideoOutcome.Failed("Output check failed: " + problems.joinToString("; "))
            publish(temp, target, overwrite)?.let { return VideoOutcome.Failed(it) }
            return VideoOutcome.Done(target, info)
        } finally {
            runCatching { Files.deleteIfExists(temp) }
        }
    }

    private fun publish(temp: Path, target: Path, overwrite: Boolean): String? = try {
        if (!overwrite) {
            Files.move(temp, target) // fails if the target appeared meanwhile
        } else {
            try {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (e: AtomicMoveNotSupportedException) {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING)
            }
        }
        null
    } catch (e: java.io.IOException) {
        "Could not rename the output to $target: ${e.message}"
    }

    internal companion object {
        /** The keys `-progress` writes. Lines with these keys are progress, whether or not their value parses. */
        private val KEYS = setOf(
            "frame", "fps", "bitrate", "total_size", "out_time_us", "out_time_ms", "out_time",
            "dup_frames", "drop_frames", "speed", "progress",
        )

        /**
         * Takes a `-progress` line. True when it is one (it then stays out of the log); a `frame=N` with a
         * usable N is passed to [onFrames]. The count is for display only, so a callback that throws changes nothing.
         */
        fun consumeProgress(line: String, onFrames: (Int) -> Unit): Boolean {
            val at = line.indexOf('=')
            if (at <= 0) return false
            val key = line.substring(0, at).trim()
            if (key !in KEYS && !key.startsWith("stream_")) return false
            if (key == "frame") {
                val n = line.substring(at + 1).trim().toIntOrNull()
                if (n != null && n >= 0) runCatching { onFrames(n) }
            }
            return true
        }
    }
}
