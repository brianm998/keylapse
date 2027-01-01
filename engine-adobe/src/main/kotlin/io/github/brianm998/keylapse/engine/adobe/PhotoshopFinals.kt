package io.github.brianm998.keylapse.engine.adobe

import io.github.brianm998.keylapse.engine.AdobeProgram
import io.github.brianm998.keylapse.engine.FinalsTally
import io.github.brianm998.keylapse.engine.FrameResult
import io.github.brianm998.keylapse.engine.ImageFormat
import io.github.brianm998.keylapse.engine.OutputProbe
import io.github.brianm998.keylapse.engine.PhotoFormat
import io.github.brianm998.keylapse.engine.ProbeResult
import io.github.brianm998.keylapse.engine.TiffReader
import io.github.brianm998.keylapse.platform.OperatingSystem
import io.github.brianm998.keylapse.platform.Platform
import io.github.brianm998.keylapse.process.Ending
import io.github.brianm998.keylapse.process.JobLog
import io.github.brianm998.keylapse.process.ProcessRunner
import io.github.brianm998.keylapse.process.ProcessSpec
import io.github.brianm998.keylapse.process.Verdict
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/** The caller supplies a visible notice, delivered before sending any Apple event. */
class PhotoshopFinals(
    val install: AdobeInstall,
    private val notifyUser: (String) -> Unit,
    private val osascript: List<String> = macBridge(),
    internal val batchSize: Int = 25,
    private val stallTimeout: Duration = 3.minutes,
) {
    init {
        require(install.program == AdobeProgram.PHOTOSHOP)
        require(batchSize > 0 && osascript.isNotEmpty())
    }

    internal fun announce() = notifyUser("Keylapse will open Photoshop to render your frames. macOS may ask for Automation access.")

    /** One private scratch directory per batch. Only staged copies appear in the manifest. */
    internal suspend fun render(frames: List<DngFrame>, work: Path, out: Path, format: PhotoFormat = PhotoFormat.TIFF16): List<FrameResult> {
        if (frames.isEmpty()) return emptyList()
        Files.createDirectory(out)
        val script = work.resolve("render.jsx")
        checkNotNull(javaClass.getResourceAsStream("/render.jsx")).use { Files.copy(it, script) }
        val targets = frames.map { out.resolve("frame-${it.index}.${format.extension}") }
        // ASCII file URIs contain neither literal double quotes nor backslashes.
        val jobs = frames.indices.joinToString(",\n", "[\n", "\n]\n") {
            """["${frames[it].raw.toUri().toASCIIString()}","${targets[it].toUri().toASCIIString()}","${format.name}"]"""
        }
        Files.writeString(work.resolve("jobs.json"), jobs)
        val log = work.resolve("results.log")
        val command = osascript + listOf(
            "-e", "on run argv",
            "-e", "set jsxFile to POSIX file (item 1 of argv)",
            "-e", "set selectedApp to (POSIX file (item 2 of argv)) as alias",
            "-e", "with timeout of 900 seconds",
            "-e", """if (path to application id "${AdobeApps.PHOTOSHOP_BUNDLE_ID}") is not selectedApp then error "Select the active Photoshop installation in Keylapse."""",
            "-e", """tell application id "${AdobeApps.PHOTOSHOP_BUNDLE_ID}" to do javascript file jsxFile""",
            "-e", "end timeout",
            "-e", "end run", script.toString(), install.app.toString(),
        )
        val tally = FinalsTally.current()
        val spec = ProcessSpec(
            command, work, totalTimeout = 16.minutes, stallTimeout = stallTimeout,
            progressProbe = {
                tally.finished(completeLines(log).mapNotNull { it.substringBefore(' ').toIntOrNull() }.mapNotNull { frames.getOrNull(it)?.index })
                if (Files.isRegularFile(log)) Files.size(log) else 0L
            },
        )
        val run = JobLog(work.resolve("osascript.log")).use {
            ProcessRunner().run(spec, it) { Verdict.Accepted }
        }
        val denied = run.tail.any { "-1743" in it || it.contains("not authorized to send Apple events", ignoreCase = true) }
        // Refusal applies to all remaining chunks. Do not keep sending events.
        require(!denied) {
            "macOS refused Photoshop access. In System Settings > Privacy & Security > Automation, allow the calling app to control Adobe Photoshop."
        }
        val records = if (Files.isRegularFile(log)) Files.readAllLines(log).groupBy { it.substringBefore(' ') } else emptyMap()
        return frames.mapIndexed { i, frame ->
            val line = records[i.toString()]?.singleOrNull()?.substringAfter(' ')
            val failure = when {
                run.startError != null -> "Cannot start osascript: ${run.startError}"
                line == null -> "No unique Photoshop result (${run.ending}). ${run.tail.lastOrNull().orEmpty()}"
                line.startsWith("ERROR ") -> line.removePrefix("ERROR ")
                else -> validate(targets[i], line, format)
            }
            if (failure == null) FrameResult.Ok(frame.index, targets[i], bitsVerified = false)
            else FrameResult.Failed(frame.index, failure, run.ending == Ending.STALLED)
        }
    }

    /** The lines of [log] that end in a newline; the last one may still be being written. */
    private fun completeLines(log: Path): List<String> = try {
        if (!Files.isRegularFile(log)) emptyList()
        else Files.readString(log).substringBeforeLast('\n', "").lines().filter { it.isNotEmpty() }
    } catch (e: IOException) {
        emptyList()
    }

    private fun validate(file: Path, line: String, format: PhotoFormat): String? {
        if (!Files.isRegularFile(file, NOFOLLOW_LINKS)) return "Missing Photoshop ${format.extension.uppercase()} file"
        return try {
            when (format.imageFormat) {
                ImageFormat.TIFF -> validateTiff(file, line, format)
                ImageFormat.JPEG -> when (val probe = OutputProbe.probe(file)) {
                    is ProbeResult.Invalid -> "Invalid Photoshop JPEG: ${probe.reason}"
                    is ProbeResult.Ok -> with(probe.info) {
                        when {
                            line != "OK $width $height" -> "Photoshop result does not match JPEG dimensions"
                            this.format != ImageFormat.JPEG || bitsPerSample != 8 || channels != 3 -> "Expected an 8-bit RGB JPEG"
                            else -> null
                        }
                    }
                }
            }
        } catch (e: IOException) {
            "Invalid Photoshop file: ${e.message}"
        }
    }

    private fun validateTiff(file: Path, line: String, format: PhotoFormat): String? {
        val info = TiffReader.readInfo(file)
        val bytesPerPixel = 3 * format.bitsPerSample / 8
        return when {
            line != "OK ${info.width} ${info.height}" -> "Photoshop result does not match TIFF dimensions"
            info.channels != 3 || info.bitsPerSample != format.bitsPerSample || info.planar || info.compression != 1 ->
                "Expected an uncompressed interleaved ${format.bitsPerSample}-bit RGB TIFF"
            info.stripByteCounts.withIndex().any { (i, bytes) ->
                val rows = minOf(info.rowsPerStrip, info.height - i * info.rowsPerStrip)
                bytes / bytesPerPixel / rows < info.width
            } -> "Photoshop TIFF has incomplete rows"
            else -> null
        }
    }

    companion object {
        private fun macBridge(): List<String> {
            require(Platform.current().os == OperatingSystem.MACOS) { "Photoshop automation requires macOS" }
            return listOf("/usr/bin/osascript")
        }
    }
}
