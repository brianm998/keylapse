package io.github.brianm998.keylapse.cli

import io.github.brianm998.keylapse.engine.AdobeProgram
import io.github.brianm998.keylapse.engine.FrameJob
import io.github.brianm998.keylapse.engine.FrameResult
import io.github.brianm998.keylapse.engine.OutputProbe
import io.github.brianm998.keylapse.engine.PhotoFormat
import io.github.brianm998.keylapse.engine.ProbeResult
import io.github.brianm998.keylapse.engine.RawEngine
import io.github.brianm998.keylapse.engine.adobe.AdobeApps
import io.github.brianm998.keylapse.engine.adobe.AdobeEngine
import io.github.brianm998.keylapse.engine.adobe.AdobeLookupResult
import io.github.brianm998.keylapse.engine.adobe.PhotoshopFinals
import io.github.brianm998.keylapse.engine.rawtherapee.RawTherapeeEngine
import io.github.brianm998.keylapse.platform.OperatingSystem
import io.github.brianm998.keylapse.platform.Platform
import io.github.brianm998.keylapse.platform.Tool
import io.github.brianm998.keylapse.platform.ToolDiscovery
import io.github.brianm998.keylapse.platform.ToolResult
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import java.time.LocalDate
import java.util.concurrent.TimeUnit
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.io.path.extension
import kotlin.io.path.fileSize
import kotlin.time.TimeSource

/**
 * Every photo format through the real programs (`scripts/real-checks.sh --formats`): the first [FRAMES] raws of the
 * test sequence go through RawTherapee and through DNG Converter alone in tiff16, tiff8 and jpeg, and through
 * Photoshop only when `KEYLAPSE_FORMATS_PHOTOSHOP=1` (`--photoshop`; it then appears on screen). Each row records the
 * frame format, the bytes per frame, the time and a probe of the video. A format an engine does not offer is recorded as such.
 * Without the sequence or a program the check says it is skipped and writes nothing. The raws are only read.
 */
@Tag("photo-formats-real")
@OptIn(ExperimentalPathApi::class)
class PhotoFormatRealChecks {
    private val rawExtensions = setOf("arw", "cr2", "cr3", "nef", "raf", "orf", "rw2", "dng")
    private val platform = Platform.current()
    private val tools = ToolDiscovery(platform.os, platform.tools).findAll(pathVariable = System.getenv("PATH"))
    private val apps = AdobeApps.findAll(platform.apps)
    private fun tool(t: Tool) = tools.firstOrNull { it.tool == t } as? ToolResult.Found
    private fun install(p: AdobeProgram) = (apps.firstOrNull { it.program == p } as? AdobeLookupResult.Found)?.selected

    private class Subject(val label: String, val make: (Path) -> RawEngine)

    @Test fun formats() {
        val folder = System.getenv("KEYLAPSE_TEST_SEQUENCE")?.takeIf { it.isNotBlank() }?.let { Path.of(it).toAbsolutePath().normalize() }
        if (folder == null || !Files.isDirectory(folder)) return skipped("KEYLAPSE_TEST_SEQUENCE is not set to a folder")
        val raws = Files.list(folder).use { s -> s.filter { Files.isRegularFile(it) && it.extension.lowercase() in rawExtensions }.sorted().toList() }
        if (raws.size < FRAMES) return skipped("the sequence has ${raws.size} raw files; $FRAMES are needed")
        val exif = tool(Tool.EXIFTOOL) ?: return skipped("ExifTool was not found")
        val ffmpeg = tool(Tool.FFMPEG) ?: return skipped("FFmpeg was not found")
        val ffprobe = tool(Tool.FFPROBE) ?: return skipped("ffprobe was not found")
        val rt = tool(Tool.RAWTHERAPEE)
        val dng = install(AdobeProgram.DNG_CONVERTER)?.takeIf { Files.isRegularFile(it.app.resolve("Contents/MacOS/Adobe DNG Converter")) }
        val ps = if (System.getenv("KEYLAPSE_FORMATS_PHOTOSHOP") == "1") install(AdobeProgram.PHOTOSHOP) else null

        val subjects = buildList {
            if (rt != null) add(Subject("RawTherapee ${rt.version}") { RawTherapeeEngine(workDir = it, executable = rt.path) })
            if (dng != null) add(Subject("DNG Converter ${dng.version} alone") { AdobeEngine(install = dng, workDir = it, exiftool = listOf(exif.path.toString()), platform = platform) })
            if (ps != null) {
                println("Photoshop ${ps.version} will open on this Mac's screen and render a few frames. Do not quit it.")
                add(Subject("Photoshop ${ps.version} with DNG Converter") {
                    AdobeEngine(install = dng, workDir = it, exiftool = listOf(exif.path.toString()), platform = platform, photoshop = PhotoshopFinals(ps, { println(it) }))
                })
            }
        }
        if (subjects.isEmpty()) return skipped("neither RawTherapee nor DNG Converter was found")

        val before = snapshot(folder)
        val scratch = Files.createTempDirectory("keylapse-formats-")
        val rows = StringBuilder()
        try {
            val real = realWiring()
            for (subject in subjects) for (format in PhotoFormat.entries) {
                val row = try {
                    row(subject, format, raws.take(FRAMES), scratch, real, ffmpeg.path, ffprobe.path, folder)
                } catch (e: Throwable) {
                    "failed: ${e.message ?: e.javaClass.simpleName}".replace('\n', ' ').take(300).let { "| ${subject.label} | ${format.cliName} | $it | | | |" }
                }
                println("[photo-formats] $row")
                rows.appendLine(row)
            }
        } finally {
            val after = snapshot(folder)
            runCatching { scratch.deleteRecursively() }
            check(after == before) { "The source folder changed during the run" }
        }
        val versions = "ExifTool ${exif.version}, FFmpeg ${ffmpeg.version}, JDK ${System.getProperty("java.version")}"
        val text = buildString {
            appendLine("# Photo formats on real programs")
            appendLine()
            appendLine("[TESTED] ${LocalDate.now()}, ${machine()}. Versions: $versions.")
            appendLine()
            appendLine("Frames 1-$FRAMES of the test sequence, each engine and format through `keylapse render --photo-format`. Frame format, bytes per frame and finals time come from the engine's own finals for the same frames; the video is a ProRes 422 HQ render of them probed with ffprobe and decoded with FFmpeg.")
            appendLine("A format an engine does not offer is refused as an input error. Photoshop is ${if (ps != null) "included (--photoshop)" else "not included (it is opened only with --photoshop)"}.")
            appendLine()
            appendLine("| Engine | Format | Frame format | Bytes per frame | Finals time | Video probe |")
            appendLine("|---|---|---|---|---|---|")
            append(rows)
            appendLine()
            appendLine("Source folder: unchanged (names, sizes and times of every entry compared before and after).")
        }
        val clean = text.replace(System.getProperty("user.home"), "<home>").replace(folder.toString(), "<sequence>")
            .replace(Regex("""/(Users|home)/[^/\s'"|]+"""), "<home>")
        println(clean)
        System.getProperty("keylapse.real.formats")?.let {
            val target = Path.of(it)
            Files.createDirectories(target.toAbsolutePath().parent)
            Files.writeString(target, clean)
        }
    }

    private fun skipped(why: String) = println("[photo-formats] SKIPPED: $why. No report was written.")

    private fun row(subject: Subject, format: PhotoFormat, sources: List<Path>, scratch: Path, real: Wiring, ffmpeg: Path, ffprobe: Path, folder: Path): String {
        val head = "| ${subject.label} | ${format.cliName} |"
        val probeEngine = subject.make(Files.createDirectories(scratch.resolve("probe-${subject.label.hashCode()}")))
        if (format !in probeEngine.supportedFormats()) {
            return "$head not offered by this engine | | | refused as an input error |"
        }
        // The engine's own finals: frame format, size and time.
        val finals = subject.make(Files.createDirectories(scratch.resolve("finals-${subject.label.hashCode()}-${format.name}")))
        val jobs = sources.mapIndexed { i, s -> FrameJob(s, i + 1, emptyMap()) }
        val mark = TimeSource.Monotonic.markNow()
        val results = runBlocking { finals.renderFinals(jobs, format).toList() }
        val seconds = mark.elapsedNow().inWholeMilliseconds / 1000.0
        val files = results.map { (it as? FrameResult.Ok)?.file ?: return "$head failed: a frame was not rendered | | %.1f s | |".format(seconds) }
        val infos = files.map { (OutputProbe.probe(it) as? ProbeResult.Ok)?.info ?: return "$head failed: a frame does not open | | | |" }
        val info = infos.first()
        check(infos.all { it == info }) { "frames differ in format" }
        check(info.bitsPerSample == format.bitsPerSample && info.format == format.imageFormat) { "expected ${format.bitsPerSample}-bit ${format.imageFormat}, got $info" }
        val bytes = files.map { it.fileSize() }.average().toLong()

        // The video, through the command line.
        val mov = Files.createDirectories(scratch.resolve("movie")).resolve("${subject.label.hashCode()}-${format.cliName}.mov")
        val wiring = Wiring(
            engineFor = { subject.make(it) }, encoder = real.encoder, metadata = real.metadata,
            verificationFolder = real.verificationFolder, defaultWorkBase = scratch.resolve("work"),
        )
        val log = StringBuilder()
        val code = runCli(
            listOf("render", folder.toString(), "--out", mov.toString(), "--frames", "1-${sources.size}", "--photo-format", format.cliName, "--work-dir", scratch.resolve("render-work").toString()),
            out = { log.appendLine(it) }, err = { log.appendLine(it) },
            command = buildCli(render = RenderCommand(wiring = { wiring }, print = { log.appendLine(it) }, printError = { log.appendLine(it) })),
        )
        val video = if (code != 0 || !Files.isRegularFile(mov) || mov.fileSize() == 0L) {
            "failed: exit code $code, ${log.toString().trim().lines().last().take(200)}"
        } else {
            val facts = run(ffprobe.toString(), "-v", "error", "-select_streams", "v:0", "-count_frames", "-show_entries", "stream=codec_name,pix_fmt,nb_read_frames", "-of", "default=nw=1", mov.toString())
                .lines().mapNotNull { l -> l.split('=', limit = 2).takeIf { it.size == 2 }?.let { it[0] to it[1] } }.toMap()
            val decode = run(ffmpeg.toString(), "-v", "error", "-i", mov.toString(), "-f", "null", "-")
            val ok = facts["codec_name"] == "prores" && facts["nb_read_frames"] == sources.size.toString() && decode.isBlank()
            "${if (ok) "ok" else "FAILED"}: ${facts["codec_name"]} ${facts["pix_fmt"]}, ${facts["nb_read_frames"]} frames, ${mov.fileSize()} bytes, decode ${if (decode.isBlank()) "clean" else "errors"}"
        }
        return "$head ${if (info.format.name == "JPEG") "JPEG" else "TIFF"} ${info.bitsPerSample}-bit, ${info.channels} channels, ${info.width}x${info.height} | $bytes | %.1f s | $video |".format(seconds)
    }

    private fun run(vararg command: String): String {
        val p = ProcessBuilder(command.toList()).redirectErrorStream(true).start()
        val text = p.inputStream.bufferedReader().readText()
        check(p.waitFor(300, TimeUnit.SECONDS)) { "${Path.of(command[0]).fileName} did not finish" }
        return text.trim()
    }

    private fun snapshot(folder: Path): Map<String, String> = Files.walk(folder).use { s ->
        s.toList().associate { p -> folder.relativize(p).toString() to "${Files.size(p)}/${Files.getLastModifiedTime(p).toMillis()}" }
    }

    private fun machine(): String {
        fun sh(vararg c: String): String = try {
            val p = ProcessBuilder(c.toList()).redirectErrorStream(true).start()
            val text = p.inputStream.bufferedReader().readText()
            p.waitFor(30, TimeUnit.SECONDS)
            text.trim()
        } catch (e: Exception) { "unknown" }
        return if (platform.os == OperatingSystem.MACOS) {
            "${sh("/usr/sbin/sysctl", "-n", "hw.model")}, macOS ${sh("/usr/bin/sw_vers", "-productVersion")}, ${System.getProperty("os.arch")}"
        } else "${System.getProperty("os.name")} ${System.getProperty("os.version")}, ${System.getProperty("os.arch")}"
    }

    private companion object { const val FRAMES = 3 }
}
