package io.github.brianm998.keylapse.cli

import io.github.brianm998.keylapse.core.whitebalance.CameraColour
import io.github.brianm998.keylapse.corpus.CorpusLocation
import io.github.brianm998.keylapse.corpus.CorpusSequence
import io.github.brianm998.keylapse.corpus.CorpusStore
import io.github.brianm998.keylapse.engine.AdobeProgram
import io.github.brianm998.keylapse.engine.Detection
import io.github.brianm998.keylapse.engine.RawEngine
import io.github.brianm998.keylapse.engine.adobe.AdobeApps
import io.github.brianm998.keylapse.engine.adobe.AdobeEngine
import io.github.brianm998.keylapse.engine.adobe.AdobeLookupResult
import io.github.brianm998.keylapse.engine.rawtherapee.RawTherapeeEngine
import io.github.brianm998.keylapse.metadata.CameraColourReader
import io.github.brianm998.keylapse.platform.OperatingSystem
import io.github.brianm998.keylapse.platform.Platform
import io.github.brianm998.keylapse.platform.Tool
import io.github.brianm998.keylapse.platform.ToolDiscovery
import io.github.brianm998.keylapse.platform.ToolResult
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

/**
 * The repeatable check of the white balance conversion against the local corpus (`scripts/real-checks.sh --white-balance`).
 * The corpus is found as the `corpus` commands find it (`KEYLAPSE_CORPUS_FOLDER` overrides, for a check of another folder).
 * It is only read: raws are copied to a scratch folder first, and the folder is compared before and after. Previews come from
 * RawTherapee and from Adobe DNG Converter's route; Photoshop is never started and no window opens.
 * Without a corpus, or without a sequence that has keyframes for both engines, it says it is skipped and writes no report.
 * The report holds sequence labels and frame numbers only.
 */
@Tag("white-balance-real")
@OptIn(ExperimentalPathApi::class)
class WhiteBalanceRealChecks {
    private val platform = Platform.current()
    private val tools = ToolDiscovery(platform.os, platform.tools).findAll(pathVariable = System.getenv("PATH"))
    private fun tool(t: Tool) = tools.firstOrNull { it.tool == t } as? ToolResult.Found

    @Test fun whiteBalance() {
        val report = System.getProperty("keylapse.real.whiteBalance")?.let { Path.of(it) }
        report?.let { Files.deleteIfExists(it) }
        val dirs = platform.appDirs
        val root = System.getenv("KEYLAPSE_CORPUS_FOLDER")?.takeIf { it.isNotBlank() }?.let { Path.of(it) }
            ?: CorpusLocation.resolve(dirs.configDir.resolve("corpus-folder"), dirs)
        val store = CorpusStore(root, platform.diskSpace, platform.cloner)
        if (!Files.isDirectory(root)) return skipped("there is no corpus folder")
        val exif = tool(Tool.EXIFTOOL)
        val rt = tool(Tool.RAWTHERAPEE)
        val dng = (AdobeApps.findAll(platform.apps).firstOrNull { it.program == AdobeProgram.DNG_CONVERTER } as? AdobeLookupResult.Found)?.selected
            ?.takeIf { Files.isRegularFile(it.app.resolve("Contents/MacOS/Adobe DNG Converter")) }

        val before = snapshot(root)
        val scratch = Files.createTempDirectory("keylapse-whitebalance-")
        val secrets = listOf(root.toAbsolutePath().normalize(), scratch)
        val text: String
        try {
            val usable = store.list(deep = false).usable
            fun corpusVersion(id: String) = usable.firstNotNullOfOrNull { s -> s.engines.firstOrNull { it.engine.id == id }?.engine?.version } ?: "unknown"
            val rtEngine: RawEngine = RawTherapeeEngine(scratch.resolve("rt"), rt?.path ?: Path.of("rawtherapee-cli"))
            val adobeEngine: RawEngine = AdobeEngine(dng, scratch.resolve("adobe"), listOf(exif?.path?.toString() ?: "exiftool"))
            val adobeVersion = dng?.let { detected(adobeEngine) } ?: corpusVersion("adobe")
            val rtVersion = rt?.let { detected(rtEngine) } ?: corpusVersion("rawtherapee")
            val sides = try {
                listOf(
                    WhiteBalanceSide("adobe", adobeEngine, adobeVersion, installed = dng != null),
                    WhiteBalanceSide("rawtherapee", rtEngine, rtVersion, installed = rt != null),
                )
            } catch (e: IllegalArgumentException) {
                return skipped("an engine's controls are not known (${e.message})")
            }
            val check = WhiteBalanceCheck(
                store, sides, scratch.resolve("work"),
                cameraColour = { seq, frames -> readColour(seq, frames, dng?.app?.resolve("Contents/MacOS/Adobe DNG Converter"), exif?.path, scratch) },
                log = { println("[white-balance] ${scrub(it, secrets)}") },
            )
            val outcome = check.run()
            val environment = listOf(
                "[TESTED] ${LocalDate.now()}, ${machine()}, JDK ${System.getProperty("java.version")}, ExifTool ${exif?.version ?: "not found"}, " +
                    "RawTherapee ${rt?.version ?: "not found"}, Adobe DNG Converter ${dng?.version ?: "not found"} (its preview route; Photoshop and Lightroom were not used).",
                "Previews only. Photoshop and Lightroom finals, and camera brands other than Sony, are [UNTESTED].",
            )
            text = scrub(WhiteBalanceReport.render(outcome, environment), secrets)
            if (outcome is WhiteBalanceOutcome.Skipped) return skipped(outcome.reason)
        } finally {
            runCatching { scratch.deleteRecursively() }
            check(snapshot(root) == before) { "The corpus changed during the run" }
        }
        println(text)
        report?.let {
            Files.createDirectories(it.toAbsolutePath().parent)
            Files.writeString(it, text)
        }
    }

    private fun skipped(why: String) = println("[white-balance] SKIPPED: $why. No report was written; this is not a pass.")

    private fun detected(engine: RawEngine): String? =
        (runBlocking { engine.detect() } as? Detection.Installed)?.version

    /** The camera's colour of the sequence, read from a DNG that DNG Converter makes from a copy of one frame; null when that cannot be done. */
    private fun readColour(seq: CorpusSequence, frames: List<Path>, converter: Path?, exiftool: Path?, scratch: Path): CameraColour? {
        if (exiftool == null) return null
        val frame = frames.firstOrNull() ?: return null
        val work = Files.createTempDirectory(scratch, "colour-")
        try {
            val copy = work.resolve("colour.${frame.extension.ifEmpty { "raw" }}")
            Files.copy(frame, copy)
            val dng = if (copy.extension.lowercase() == "dng") copy else {
                if (converter == null || !Files.isRegularFile(converter)) return null
                val out = Files.createDirectory(work.resolve("out"))
                val p = ProcessBuilder(listOf(converter.toString(), "-mp", "-c", "-p2", "-d", out.toString(), copy.toString()))
                    .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
                if (!p.waitFor(5, TimeUnit.MINUTES)) { p.destroyForcibly(); return null }
                Files.list(out).use { s -> s.filter { it.extension.lowercase() == "dng" }.findFirst().orElse(null) } ?: return null
            }
            val reading = runBlocking { CameraColourReader(work, exiftool.toString()).read(dng) }
            if (reading.colour == null) println("[white-balance] ${seq.label}: camera colour not read: ${reading.reason}")
            return reading.colour
        } finally {
            runCatching { work.deleteRecursively() }
        }
    }

    private fun scrub(text: String, secrets: List<Path>): String {
        var out = text
        for (p in (secrets + Path.of(System.getProperty("user.home"))).map { it.toString() }.filter { it.length > 1 }.sortedByDescending { it.length }) out = out.replace(p, "<folder>")
        return out.replace(Regex("""/(Users|home)/[^/\s'"|]+"""), "<home>")
    }

    private fun snapshot(folder: Path): Map<String, String> = Files.walk(folder).use { s ->
        s.toList().associate { p -> folder.relativize(p).joinToString("/") to "${Files.size(p)}/${Files.getLastModifiedTime(p).toMillis()}" }
    }

    private fun machine(): String {
        fun sh(vararg c: String): String = try {
            val p = ProcessBuilder(c.toList()).redirectErrorStream(true).start()
            val text = p.inputStream.bufferedReader().readText()
            p.waitFor(30, TimeUnit.SECONDS)
            text.trim()
        } catch (e: Exception) { "unknown" }
        return if (platform.os == OperatingSystem.MACOS) "${sh("/usr/sbin/sysctl", "-n", "hw.model")}, macOS ${sh("/usr/bin/sw_vers", "-productVersion")}, ${System.getProperty("os.arch")}"
        else "${System.getProperty("os.name")} ${System.getProperty("os.version")}, ${System.getProperty("os.arch")}"
    }
}
