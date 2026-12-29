package io.github.brianm998.keylapse.cli

import io.github.brianm998.keylapse.engine.AdobeProgram
import io.github.brianm998.keylapse.core.SettingValue
import io.github.brianm998.keylapse.engine.ControlSpec
import io.github.brianm998.keylapse.engine.FrameJob
import io.github.brianm998.keylapse.engine.FrameResult
import io.github.brianm998.keylapse.engine.RawEngine
import io.github.brianm998.keylapse.engine.adobe.AdobeApps
import io.github.brianm998.keylapse.engine.adobe.AdobeEngine
import io.github.brianm998.keylapse.engine.adobe.AdobeInstall
import io.github.brianm998.keylapse.engine.adobe.AdobeLookupResult
import io.github.brianm998.keylapse.engine.adobe.PhotoshopFinals
import io.github.brianm998.keylapse.engine.rawtherapee.RawTherapeeEngine
import io.github.brianm998.keylapse.platform.OperatingSystem
import io.github.brianm998.keylapse.platform.Platform
import io.github.brianm998.keylapse.platform.Tool
import io.github.brianm998.keylapse.platform.ToolDiscovery
import io.github.brianm998.keylapse.platform.ToolResult
import io.github.brianm998.keylapse.verify.ControlResult
import io.github.brianm998.keylapse.verify.SliderCheck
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
import kotlin.io.path.name

/**
 * The slider check on real files (`scripts/real-checks.sh --sliders`). One raw of the test sequence goes through
 * RawTherapee and through Adobe DNG Converter's 8-bit route; Photoshop is never started and nothing is opened on screen.
 * With `KEYLAPSE_SLIDER_PHOTOSHOP=1` (`--sliders --photoshop`) it runs only the Photoshop finals check instead, and Photoshop appears on screen.
 * It prints the table for docs/results/controls.md and does not touch docs/results/milestone-2.md.
 * `KEYLAPSE_SLIDER_CONTROLS` lists the command-line names to test (default: the four colour sliders).
 */
@Tag("sliders-real")
@OptIn(ExperimentalPathApi::class)
class SliderRealChecks {
    private val rawExtensions = setOf("arw", "cr2", "cr3", "nef", "raf", "orf", "rw2", "dng")

    @Test fun sliders() {
        val folder = System.getenv("KEYLAPSE_TEST_SEQUENCE")?.takeIf { it.isNotBlank() }?.let { Path.of(it).toAbsolutePath().normalize() }
            ?: error("KEYLAPSE_TEST_SEQUENCE is not set")
        val names = (System.getenv("KEYLAPSE_SLIDER_CONTROLS")?.takeIf { it.isNotBlank() } ?: "vibrance,saturation,rt-vibrance,rt-saturation")
            .split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        val platform = Platform.current()
        val tools = ToolDiscovery(platform.os, platform.tools).findAll(pathVariable = System.getenv("PATH"))
        fun tool(t: Tool) = tools.firstOrNull { it.tool == t } as? ToolResult.Found
        val apps = AdobeApps.findAll(platform.apps)
        val dng = (apps.firstOrNull { it.program == AdobeProgram.DNG_CONVERTER } as? AdobeLookupResult.Found)?.selected

        val before = snapshot(folder)
        val photoshopRun = System.getenv("KEYLAPSE_SLIDER_PHOTOSHOP") == "1"
        val sample = Files.list(folder).use { s -> s.filter { Files.isRegularFile(it) && it.extension.lowercase() in rawExtensions }.sorted().toList() }.firstOrNull()
            ?: error("no raw files in the sequence folder")
        val scratch = Files.createTempDirectory("keylapse-sliders-")
        val machine = machine(platform.os)
        val out = StringBuilder()
        if (photoshopRun) {
            try { out.append(photoshopRun(platform, dng, apps, scratch, sample, machine, tool(Tool.EXIFTOOL)?.path?.toString())) }
            finally { runCatching { scratch.deleteRecursively() } }
            finish(folder, before, out)
            return
        }
        try {
            val rt = tool(Tool.RAWTHERAPEE)
            if (rt != null) out.append(runEngine("rawtherapee", "RawTherapee ${rt.version}", machine, RawTherapeeEngine(scratch.resolve("rt"), rt.path), rt.version, names, sample))
            else out.appendLine("RawTherapee was not found: not run.")
            if (dng != null && Files.isRegularFile(dng.app.resolve("Contents/MacOS/Adobe DNG Converter"))) {
                val exif = tool(Tool.EXIFTOOL) ?: error("ExifTool was not found")
                // No Photoshop bridge is given, so this engine cannot start Photoshop; finals take the 8-bit route.
                val adobe = EightBitFinalEngine(AdobeEngine(dng, scratch.resolve("adobe"), listOf(exif.path.toString())))
                out.append(runEngine("adobe", "Adobe DNG Converter ${dng.version} (8-bit route)", machine, adobe, dng.version, names, sample))
            } else out.appendLine("Adobe DNG Converter was not found: not run.")
        } finally {
            runCatching { scratch.deleteRecursively() }
        }
        finish(folder, before, out)
    }

    private fun finish(folder: Path, before: Map<String, String>, out: StringBuilder) {
        check(snapshot(folder) == before) { "The source folder changed during the run" }
        out.appendLine("Source folder: unchanged (names, sizes and times of every entry compared before and after).")
        val text = out.toString()
        println(text)
        System.getProperty("keylapse.real.sliders")?.let { target ->
            val path = Path.of(target)
            Files.createDirectories(path.toAbsolutePath().parent)
            Files.writeString(path, text)
        }
    }

    /** Photoshop finals only; reached only when `--photoshop` was given. Photoshop comes to the front. */
    private fun photoshopRun(platform: Platform, dng: AdobeInstall?, apps: List<AdobeLookupResult>, scratch: Path, sample: Path, machine: String, exif: String?): String {
        val date = LocalDate.now().toString()
        val hidden = mapOf(System.getProperty("user.home") to "<home>", scratch.toString() to "<scratch>", sample.parent.toString() to "<sequence>")
        fun clean(t: String): String {
            var x = t
            for ((k, v) in hidden.entries.sortedByDescending { it.key.length }) if (k.isNotBlank()) x = x.replace(k, v)
            return x.replace(Regex("""/(Users|home)/[^/\s'"]+"""), "<home>").replace(Regex("""\s*[\r\n]+\s*"""), " ").trim()
        }
        val ps = (apps.firstOrNull { it.program == AdobeProgram.PHOTOSHOP } as? AdobeLookupResult.Found)?.selected
        var engine: RawEngine? = null
        var why: String? = null
        when {
            platform.os != OperatingSystem.MACOS -> why = "Photoshop is driven on macOS only"
            ps == null -> why = "Adobe Photoshop is not installed"
            else -> {
                println("Photoshop ${ps.version} will open on this Mac's screen and render a few frames. Do not quit it.")
                engine = AdobeEngine(dng, scratch.resolve("adobe-ps"), listOfNotNull(exif ?: "exiftool"), photoshop = PhotoshopFinals(ps, { println(it) }))
            }
        }
        val outcome = runBlocking {
            PhotoshopSliders.run(engine, why, ps?.version ?: "", ps?.version ?: "not found", sample, machine, date, ::clean)
        }
        println("[sliders-real] ${outcome.status.word}: ${outcome.detail}")
        System.getProperty("keylapse.real.sliderOutcome")?.let { PhotoshopSliders.write(Path.of(it), outcome, ::clean) }
        return buildString {
            appendLine("Photoshop finals, one raw, every exposed Adobe control beyond Exposure, Temperature and Tint. Result: ${outcome.status.word}.")
            appendLine()
            if (outcome.table.isNotEmpty()) outcome.table.lines().forEach { appendLine(clean(it)) }
            appendLine(clean(outcome.detail))
            appendLine()
        }
    }

    private fun runEngine(id: String, label: String, machine: String, engine: RawEngine, version: String, names: Set<String>, sample: Path): String {
        val controls = engine.candidateControls(version).filter { it.cliName in names }
        if (controls.isEmpty()) return "$label: none of the requested controls belong to this engine.\n"
        val results: List<ControlResult> = runBlocking { SliderCheck.run(engine, version, sample, controls) }
        for (r in results) println("[$id] ${r.control.label}: ${r.verdict} - ${r.message}")
        val identity = runBlocking { atDefault(engine, controls, sample) }
        println("[$id] $identity")
        return SliderCheck.table(id, label.replace("|", "/"), machine, results) + "\n$identity\n\n"
    }

    /** A render with no settings at all against one with every tested control written at its default: the same picture. */
    private suspend fun atDefault(engine: RawEngine, controls: List<ControlSpec>, sample: Path): String {
        val jobs = listOf(
            FrameJob(sample, 0, emptyMap()),
            FrameJob(sample, 1, controls.associate { it.key to SettingValue.Numeric(it.default) as SettingValue }),
        )
        val files = engine.renderFinals(jobs).toList().sortedBy { it.index }.map { (it as? FrameResult.Ok)?.file }
        if (files.size != 2 || files.any { it == null }) return "Default-value identity: not judged, a render failed."
        val d = SliderCheck.distance(SliderCheck.blocks(files[0]!!), SliderCheck.blocks(files[1]!!))
        return "Default-value identity (${controls.joinToString { it.label }} written at 0 against not written): difference %.5f.".format(d)
    }

    private fun snapshot(folder: Path): Map<String, String> = Files.walk(folder).use { s ->
        s.toList().associate { p -> folder.relativize(p).toString() to "${Files.size(p)}/${Files.getLastModifiedTime(p).toMillis()}" }
    }

    private fun machine(os: OperatingSystem): String {
        fun sh(vararg c: String): String = try {
            val p = ProcessBuilder(c.toList()).redirectErrorStream(true).start()
            val text = p.inputStream.bufferedReader().readText()
            p.waitFor(30, TimeUnit.SECONDS)
            text.trim()
        } catch (e: Exception) { "unknown" }
        return if (os == OperatingSystem.MACOS) {
            "${sh("/usr/sbin/sysctl", "-n", "hw.model")}, macOS ${sh("/usr/bin/sw_vers", "-productVersion")}, ${System.getProperty("os.arch")}, JDK ${System.getProperty("java.version")}"
        } else "${System.getProperty("os.name")} ${System.getProperty("os.version")}, ${System.getProperty("os.arch")}, JDK ${System.getProperty("java.version")}"
    }
}
