package io.github.brianm998.keylapse.cli

import io.github.brianm998.keylapse.core.SettingValue
import io.github.brianm998.keylapse.core.suggest.FrameSignature
import io.github.brianm998.keylapse.core.suggest.PlannedKeyframe
import io.github.brianm998.keylapse.core.suggest.SuggestOptions
import io.github.brianm998.keylapse.core.suggest.cameraExposure
import io.github.brianm998.keylapse.core.FrameInfo
import io.github.brianm998.keylapse.engine.Detection
import io.github.brianm998.keylapse.engine.FrameJob
import io.github.brianm998.keylapse.engine.SharedControl
import io.github.brianm998.keylapse.engine.rawtherapee.RawTherapeeEngine
import io.github.brianm998.keylapse.metadata.ExifToolReader
import io.github.brianm998.keylapse.platform.Platform
import io.github.brianm998.keylapse.platform.Tool
import io.github.brianm998.keylapse.platform.ToolDiscovery
import io.github.brianm998.keylapse.platform.ToolResult
import io.github.brianm998.keylapse.render.preview.PreviewCache
import io.github.brianm998.keylapse.render.suggest.SuggestResult
import io.github.brianm998.keylapse.render.suggest.SuggestRun
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import kotlin.io.path.extension
import kotlin.io.path.isRegularFile
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Task 4474: suggested keyframes on the real sequence with RawTherapee. Outside `check` (tag `suggest-real`, run by
 * `./gradlew :cli:suggestReal`); skipped unless the sequence folder is found through `KEYLAPSE_TEST_SEQUENCE` or
 * `~/.config/keylapse/test-sequence`. Nothing is written to the source folder. The raw report goes to
 * `cli/build/suggest/suggest-raw.md`; it names no folders and holds no photo metadata beyond frame numbers and
 * the exposure settings of the camera.
 */
@Tag("suggest-real")
class RealSuggestTest {
    @TempDir lateinit var temp: Path

    private val platform = Platform.current()
    private val tools: Map<Tool, ToolResult.Found> by lazy {
        ToolDiscovery(platform.os, platform.tools).findAll(pathVariable = System.getenv("PATH"))
            .filterIsInstance<ToolResult.Found>().associateBy { it.tool }
    }

    private fun sequenceFolder(): Path? {
        val fromEnv = System.getenv("KEYLAPSE_TEST_SEQUENCE")?.takeIf { it.isNotBlank() }
        val text = fromEnv ?: runCatching {
            Files.readString(Path.of(System.getProperty("user.home"), ".config", "keylapse", "test-sequence")).trim()
        }.getOrNull()?.takeIf { it.isNotBlank() }
        return text?.let { Path.of(it) }?.takeIf { Files.isDirectory(it) }
    }

    private fun raws(folder: Path): List<Path> = Files.list(folder).use { s ->
        s.filter { it.isRegularFile() && it.extension.equals("arw", ignoreCase = true) }.sorted().toList()
    }

    private fun snapshot(folder: Path): List<String> {
        val out = ArrayList<String>()
        Files.walk(folder).use { s ->
            for (p in s.sorted().toList()) {
                val a = Files.readAttributes(p, BasicFileAttributes::class.java)
                val sum = if (a.isRegularFile) {
                    val md = MessageDigest.getInstance("SHA-256")
                    Files.newInputStream(p).use { i ->
                        val buf = ByteArray(1 shl 20)
                        while (true) { val n = i.read(buf); if (n < 0) break; md.update(buf, 0, n) }
                    }
                    md.digest().joinToString("") { "%02x".format(it) }
                } else ""
                out += "${folder.relativize(p)}|${a.size()}|${a.lastModifiedTime().toMillis()}|$sum"
            }
        }
        return out
    }

    private fun machine(): String {
        val cpu = if (System.getProperty("os.name").startsWith("Mac")) {
            runCatching {
                val p = ProcessBuilder("/usr/sbin/sysctl", "-n", "machdep.cpu.brand_string").redirectErrorStream(true).start()
                p.inputStream.readBytes().toString(Charsets.UTF_8).trim().also { p.waitFor() }
            }.getOrDefault("unknown")
        } else "n/a"
        return "${System.getProperty("os.name")} ${System.getProperty("os.version")} ${System.getProperty("os.arch")}, " +
            "$cpu, ${Runtime.getRuntime().availableProcessors()} cores, JDK ${System.getProperty("java.version")}"
    }

    private class Outcome(val name: String, val options: SuggestOptions, val result: SuggestResult, val seconds: Double, val run: SuggestRun)

    @Test fun suggestOnTheRealSequence() {
        val folder = sequenceFolder()
        assumeTrue(folder != null, "no test sequence: set KEYLAPSE_TEST_SEQUENCE or ~/.config/keylapse/test-sequence")
        val all = raws(folder!!)
        assumeTrue(all.size >= 100, "the sequence has fewer than 100 raw files")
        for (t in listOf(Tool.EXIFTOOL, Tool.RAWTHERAPEE)) assumeTrue(t in tools, "${t.id} is not installed")

        val before = snapshot(folder)
        val engine = RawTherapeeEngine(workDir = temp.resolve("engine"), executable = tools.getValue(Tool.RAWTHERAPEE).path)
        val version = runBlocking { (engine.detect() as? Detection.Installed)?.version } ?: error("rawtherapee is not usable")
        val controls = engine.controls(version)
        // Fixed white balance, as the app does: the camera's per-frame auto white balance is not a scene change.
        val fixed = listOf(SharedControl.EXPOSURE, SharedControl.TEMPERATURE, SharedControl.TINT)
            .mapNotNull { s -> controls.firstOrNull { it.shared == s } }
            .associate { it.key to SettingValue.Numeric(it.default) as SettingValue }
        val jobs = all.mapIndexed { i, p -> FrameJob(p, i + 1, fixed) }
        val count = jobs.size

        val records = runBlocking { ExifToolReader(temp.resolve("exif"), tools.getValue(Tool.EXIFTOOL).path.toString()).read(all) }
            .associateBy { it.fileName }
        val infos = all.map { p ->
            val r = records[p.fileName.toString()]
            FrameInfo(p.fileName.toString(), iso = r?.iso, shutterSeconds = r?.shutter?.let { it.numerator.toDouble() / it.denominator }, aperture = r?.aperture)
        }
        val exposure = DoubleArray(count) { cameraExposure(infos[it]) }

        fun measure(name: String, options: SuggestOptions): Outcome {
            val cache = PreviewCache(Files.createTempDirectory(temp, "cache"), 2L shl 30)
            val run = SuggestRun(engine, version, cache)
            val started = System.nanoTime()
            val result = runBlocking { run.run(jobs, options, exposure) }
            return Outcome(name, options, result, (System.nanoTime() - started) / 1e9, run)
        }

        // Every 10th frame, measured the same way, is the reference. No limit can split, so only the length rule acts.
        val reference = measure("reference", SuggestOptions(maxGap = 10, brightnessLimit = 1e6, colourLimit = 1e6)).also {
            assertTrue(it.result.measured, "the reference could not be measured")
        }
        val refFrames = reference.result.keyframes.map { it.frame }
        val refSigs = refFrames.map { reference.run.signatureAt(it - 1) }

        val outcomes = listOf(
            measure("default", SuggestOptions()),
            measure("maximum 5", SuggestOptions(maximum = 5)),
            measure("maximum 10", SuggestOptions(maximum = 10)),
            measure("sensitivity lowest (0.5)", SuggestOptions(sensitivity = 0.5)),
            measure("sensitivity highest (2.0)", SuggestOptions(sensitivity = 2.0)),
        )

        val report = StringBuilder()
        report.appendLine("machine: ${machine()}")
        report.appendLine("engine: RawTherapee $version; frames in sequence: $count; fixed white balance and exposure at the engine defaults; 640 px previews")
        report.appendLine()
        report.appendLine("## Runs")
        for (o in outcomes) {
            report.appendLine("### ${o.name}")
            val op = o.options
            report.appendLine("options: maxGap ${op.maxGap}, brightness ${op.brightnessLimit}, colour ${op.colourLimit}, minGap ${op.minGap}, maximum ${op.maximum}, sensitivity ${op.sensitivity}")
            report.appendLine("keyframes: ${o.result.keyframes.size}; frames rendered: ${o.result.rendered}; elapsed %.0f s; measured ${o.result.measured}; substitutions ${o.result.substitutions.size}; unmeasurable ${o.result.unmeasurable.size}".format(o.seconds))
            report.appendLine("frame reason: " + o.result.keyframes.joinToString(", ") { "${it.frame} ${it.reason}" })
            report.appendLine("per 100 frames: " + density(o.result.keyframes, count))
            val max = op.maximum
            if (max != null) report.appendLine("maximum respected: ${o.result.keyframes.size <= max}")
        }
        report.appendLine()
        report.appendLine("## Reference: every ~10th frame (${refFrames.size} frames, rendered %.0f s)".format(reference.seconds))
        report.appendLine("frame, camera exposure EV (ISO 100), ISO, clipped fraction, near-black fraction, brightness step from the previous reference frame (stops), colour step (stops)")
        for ((i, f) in refFrames.withIndex()) {
            val s = refSigs[i]
            val d = if (i > 0 && s != null && refSigs[i - 1] != null) s.differenceTo(refSigs[i - 1]!!) else null
            report.appendLine("%d %.2f %s %s %s %s %s".format(
                f, exposure[f - 1], infos[f - 1].iso ?: "-",
                s?.luminance?.last()?.let { "%.3f".format(it) } ?: "-",
                s?.luminance?.first()?.let { "%.3f".format(it) } ?: "-",
                d?.let { "%.3f".format(it.brightness) } ?: "-", d?.let { "%.3f".format(it.colour) } ?: "-"))
        }

        val after = snapshot(folder)
        assertEquals(before, after, "the source folder changed")
        report.appendLine()
        report.appendLine("source folder: ${before.size} entries, names, sizes, modification times and SHA-256 of every file identical before and after")
        val target = Path.of("build", "suggest", "suggest-raw.md")
        Files.createDirectories(target.parent)
        Files.writeString(target, report.toString())
        println(report)

        for (o in outcomes) {
            val max = o.options.maximum
            if (max != null) assertTrue(o.result.keyframes.size <= max, "${o.name}: ${o.result.keyframes.size} keyframes, over the maximum $max")
        }
    }

    private fun density(keys: List<PlannedKeyframe>, count: Int): String =
        (0 until count step 100).joinToString(" ") { s -> "${s + 1}-${minOf(count, s + 100)}:${keys.count { it.frame - 1 in s until s + 100 }}" }

}
