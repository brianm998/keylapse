package io.github.brianm998.keylapse.cli

import io.github.brianm998.keylapse.core.SettingValue
import io.github.brianm998.keylapse.engine.AdobeProgram
import io.github.brianm998.keylapse.engine.FrameJob
import io.github.brianm998.keylapse.engine.FrameResult
import io.github.brianm998.keylapse.engine.GainFitter
import io.github.brianm998.keylapse.engine.RawEngine
import io.github.brianm998.keylapse.engine.TiffReader
import io.github.brianm998.keylapse.engine.adobe.AdobeApps
import io.github.brianm998.keylapse.engine.adobe.AdobeEngine
import io.github.brianm998.keylapse.engine.adobe.AdobeLookupResult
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
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.time.LocalDate
import java.util.concurrent.TimeUnit
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.io.path.extension
import kotlin.math.ln

/**
 * Fits the instant estimate (`LinearGainApproximation`) to real renders (`scripts/real-checks.sh --gain-fit`).
 * For each engine and frame it renders full raws at several values of exposure, temperature and tint, measures the
 * per-channel gain in linear light on pixels that are neither clipped nor near black, fits the slopes, and then reports
 * the error of the shipped estimate on values not used in the fit against leaving the picture unchanged.
 * Frames: the raws a quarter, half and three quarters of the way through the test sequence and of each folder in `KEYLAPSE_FIT_EXTRA_SEQUENCES` (other cameras,
 * path-separated). Adobe goes through DNG Converter's 8-bit route; RawTherapee writes 16-bit. Nothing opens on screen.
 * The raws are only read. Without the sequence or an engine it says it is skipped and writes nothing.
 */
@Tag("gain-fit-real")
@OptIn(ExperimentalPathApi::class)
class GainFitRealChecks {
    private val rawExtensions = setOf("arw", "cr2", "cr3", "nef", "raf", "orf", "rw2", "dng")
    private val platform = Platform.current()
    private val tools = ToolDiscovery(platform.os, platform.tools).findAll(pathVariable = System.getenv("PATH"))
    private fun tool(t: Tool) = tools.firstOrNull { it.tool == t } as? ToolResult.Found

    /** One control: its engine key, the render it is measured from, the values fitted and the values judged. */
    private class Spec(val name: String, val key: String, val base: Double, val fit: List<Double>, val test: List<Double>, val axis: (Double) -> Double)

    private class Subject(val label: String, val id: String, val engine: RawEngine, val specs: List<Spec>, val keys: Map<String, Double>)

    private class Frame(val camera: String, val raw: Path)

    /** What one control measured on one frame: the fitted slope per channel and the judged rows. */
    private class Measured(val frame: Frame, val spec: Spec, val below: DoubleArray?, val above: DoubleArray?, val rows: List<String>, val worst: Double, val mean: Double, val unchanged: Double)

    @Test fun gainFit() {
        val folder = System.getenv("KEYLAPSE_TEST_SEQUENCE")?.takeIf { it.isNotBlank() }?.let { Path.of(it).toAbsolutePath().normalize() }
        if (folder == null || !Files.isDirectory(folder)) return skipped("KEYLAPSE_TEST_SEQUENCE is not set to a folder")
        val folders = listOf(folder) + (System.getenv("KEYLAPSE_FIT_EXTRA_SEQUENCES") ?: "").split(File.pathSeparator).filter { it.isNotBlank() }.map { Path.of(it).toAbsolutePath().normalize() }.filter { Files.isDirectory(it) }
        val exif = tool(Tool.EXIFTOOL) ?: return skipped("ExifTool was not found")
        val rt = tool(Tool.RAWTHERAPEE)
        val apps = AdobeApps.findAll(platform.apps)
        val dng = (apps.firstOrNull { it.program == AdobeProgram.DNG_CONVERTER } as? AdobeLookupResult.Found)?.selected
            ?.takeIf { Files.isRegularFile(it.app.resolve("Contents/MacOS/Adobe DNG Converter")) }
        if (rt == null && dng == null) return skipped("neither RawTherapee nor DNG Converter was found")

        val frames = folders.flatMap { f ->
            val raws = Files.list(f).use { s -> s.filter { Files.isRegularFile(it) && it.extension.lowercase() in rawExtensions }.sorted().toList() }
            if (raws.isEmpty()) emptyList() else listOf(raws[raws.size / 4], raws[raws.size / 2], raws[raws.size * 3 / 4]).distinct().map { Frame(camera(exif.path, it), it) }
        }
        if (frames.isEmpty()) return skipped("no raw files in the sequence")

        val before = folders.map { snapshot(it) }
        val scratch = Files.createTempDirectory("keylapse-gainfit-")
        val out = StringBuilder()
        try {
            val subjects = buildList {
                if (rt != null) {
                    val e = RawTherapeeEngine(scratch.resolve("rt"), rt.path)
                    add(Subject("RawTherapee ${rt.version}", "rawtherapee", e, rawTherapeeSpecs, rawTherapeeSpecs.associate { it.key to it.base }))
                }
                if (dng != null) {
                    val e = EightBitFinalEngine(AdobeEngine(dng, scratch.resolve("adobe"), listOf(exif.path.toString())))
                    add(Subject("Adobe DNG Converter ${dng.version} (8-bit route)", "adobe", e, adobeSpecs, adobeSpecs.associate { it.key to it.base }))
                }
            }
            val sections = subjects.map { s ->
                val measured = frames.flatMap { f -> s.specs.mapNotNull { spec -> measure(s, f, spec, scratch.resolve("${s.id}-${f.raw.fileName}-${spec.name}")) } }
                s to measured
            }
            report(out, sections, frames, exif.version, rt?.version, dng?.version)
        } finally {
            runCatching { scratch.deleteRecursively() }
            check(folders.map { snapshot(it) } == before) { "A source folder changed during the run" }
        }
        val text = out.toString().replace(System.getProperty("user.home"), "<home>").replace(Regex("""/(Users|home)/[^/\s'"|]+"""), "<home>")
            .let { t -> folders.fold(t) { acc, f -> acc.replace(f.toString(), "<sequence>") } }
        println(text)
        System.getProperty("keylapse.real.gainFit")?.let {
            val target = Path.of(it)
            Files.createDirectories(target.toAbsolutePath().parent)
            Files.writeString(target, text)
        }
    }

    private fun skipped(why: String) = println("[gain-fit] SKIPPED: $why. No report was written.")

    /** Null when too few pixels of the frame are neither clipped nor near black. */
    private fun measure(s: Subject, frame: Frame, spec: Spec, work: Path): Measured? {
        val stride = STRIDE
        fun settings(v: Double): Map<String, SettingValue> =
            s.keys.mapValues { (k, d) -> SettingValue.Numeric(if (k == spec.key) v else d) as SettingValue }
        val values = (listOf(spec.base) + spec.fit + spec.test).distinct()
        val jobs = values.mapIndexed { i, v -> FrameJob(frame.raw, i, settings(v)) }
        val files = runBlocking { s.engine.renderFinals(jobs).toList() }.sortedBy { it.index }
            .map { (it as? FrameResult.Ok)?.file ?: error("${s.label}: a render for ${spec.name} failed") }
        val pictures = HashMap<Double, FloatArray>()
        for ((i, v) in values.withIndex()) pictures[v] = readLinear(files[i], stride)
        files.forEach { Files.deleteIfExists(it) }
        val base = pictures.getValue(spec.base)

        // Fit: the log gain of each channel against the control's distance from its default, through the origin, apart for
        // values under and over the default (the engines are not symmetric).
        fun slopes(side: List<Double>): DoubleArray? {
            if (side.isEmpty()) return null
            val xs = side.map { spec.axis(it) - spec.axis(spec.base) }.toDoubleArray()
            val ys = Array(3) { DoubleArray(side.size) }
            for ((i, v) in side.withIndex()) {
                val g = GainFitter.logGains(base, pictures.getValue(v)) ?: return null
                for (c in 0..2) ys[c][i] = g[c]
            }
            return DoubleArray(3) { GainFitter.slopeThroughOrigin(xs, ys[it]) }
        }
        val below = slopes(spec.fit.filter { spec.axis(it) < spec.axis(spec.base) })
        val above = slopes(spec.fit.filter { spec.axis(it) > spec.axis(spec.base) })
        if ((below == null && spec.fit.any { spec.axis(it) < spec.axis(spec.base) }) || (above == null && spec.fit.any { spec.axis(it) > spec.axis(spec.base) })) return null

        // Every value's own gain, fitted or not, so a bend in the engine's response shows.
        val perValue = values.filter { it != spec.base }.joinToString("; ") { v ->
            val g = GainFitter.logGains(base, pictures.getValue(v))
            "${fmt(v)}: ${g?.joinToString("/") { "%.3f".format(it) } ?: "too few pixels"}"
        }
        println("[gain-fit] ${s.id} ${frame.camera} ${spec.name} log gain r/g/b per value from ${fmt(spec.base)}: $perValue")

        // Judge: shipped estimate against unchanged, from the base render and from the first fitted value, on values not fitted.
        val approx = s.engine.approximatePreview()!!
        val rows = ArrayList<String>()
        var worst = 0.0
        var sumEst = 0.0
        var sumUn = 0.0
        var n = 0
        for (from in listOf(spec.base, spec.fit.first())) for (to in spec.test) {
            val src = pictures.getValue(from)
            val tgt = pictures.getValue(to)
            val gains = approx.gains(settings(from), settings(to))
            val est = GainFitter.meanError(src, tgt, gains)
            if (false) println("[gain-fit-debug] ${s.id} ${spec.name} ${fmt(from)}->${fmt(to)} gains ${gains.joinToString { "%.3f".format(it) }} mean src %.4f tgt %.4f".format(src.average(), tgt.average()))
            val un = GainFitter.meanError(src, tgt)
            worst = maxOf(worst, est / un.coerceAtLeast(1e-9))
            sumEst += est; sumUn += un; n++
            rows += "| ${frame.camera} |${spec.name} | ${fmt(from)} → ${fmt(to)} | %.1f | %.1f | %.2f |".format(est, un, est / un.coerceAtLeast(1e-9))
        }
        println("[gain-fit] ${s.id} ${frame.camera} ${spec.name}: slopes below ${below?.joinToString { "%.5f".format(it) }} above ${above?.joinToString { "%.5f".format(it) }}, estimate %.2f against unchanged %.2f".format(sumEst / n, sumUn / n))
        return Measured(frame, spec, below, above, rows, worst, sumEst / n, sumUn / n)
    }

    private fun fmt(v: Double) = if (v == v.toLong().toDouble()) v.toLong().toString() else "%.2f".format(v)

    private fun report(out: StringBuilder, sections: List<Pair<Subject, List<Measured>>>, frames: List<Frame>, exifVersion: String, rt: String?, dng: String?) {
        out.appendLine("# Instant estimate against real renders")
        out.appendLine()
        out.appendLine("[TESTED] ${LocalDate.now()}, ${machine()}, JDK ${System.getProperty("java.version")}, ExifTool $exifVersion, RawTherapee ${rt ?: "not found"}, Adobe DNG Converter ${dng ?: "not found"}.")
        out.appendLine()
        out.appendLine("Frames (raws a quarter, half and three quarters of the way through each folder, full size, every ${STRIDE}th pixel): ${frames.joinToString { it.camera }}.")
        out.appendLine("Linear light by the sRGB curve; pixels neither clipped (>= ${GainFitter.CLIPPED}) nor near black (<= ${GainFitter.NEAR_BLACK}) in either picture are used for the fit. Errors are mean absolute differences of 255 over all sampled pixels, estimate against the real render and against leaving the picture unchanged.")
        for ((s, measured) in sections) {
            out.appendLine()
            out.appendLine("## ${s.label}")
            out.appendLine()
            out.appendLine("Fitted slopes: natural-log gain of red, green, blue per unit of the control's distance from its default (exposure: EV; temperature: mired, cooler positive; tint: ${if (s.id == "adobe") "tint units" else "ln of the multiplier"}), for values under and over the default.")
            out.appendLine()
            out.appendLine("| Camera | Control | Frame | Side | Red | Green | Blue |")
            out.appendLine("|---|---|---|---|---|---|---|")
            for (m in measured) for ((side, v) in listOf("below" to m.below, "above" to m.above)) if (v != null)
                out.appendLine("| ${m.frame.camera} | ${m.spec.name} | frame ${frames.indexOf(m.frame) + 1} | $side | ${v.joinToString(" | ") { "%.5f".format(it) }} |")
            out.appendLine()
            out.appendLine("Mean over all frames:")
            out.appendLine()
            out.appendLine("| Control | Side | Red | Green | Blue |")
            out.appendLine("|---|---|---|---|---|")
            for (spec in s.specs) for (side in listOf("below", "above")) {
                val all = measured.filter { it.spec === spec }.mapNotNull { if (side == "below") it.below else it.above }
                if (all.isNotEmpty()) out.appendLine("| ${spec.name} | $side | ${(0..2).joinToString(" | ") { c -> "%.5f".format(all.map { it[c] }.average()) }} |")
            }
            out.appendLine()
            out.appendLine("| Camera | Control | Values | Estimate | Unchanged | Ratio |")
            out.appendLine("|---|---|---|---|---|---|")
            for (m in measured) for (r in m.rows) out.appendLine(r)
            out.appendLine()
            for (spec in s.specs) {
                val ms = measured.filter { it.spec === spec }
                out.appendLine("- ${spec.name}: mean estimate %.2f against %.2f unchanged (ratio %.2f); worst single row ratio %.2f.".format(ms.map { it.mean }.average(), ms.map { it.unchanged }.average(), ms.map { it.mean }.average() / ms.map { it.unchanged }.average(), ms.maxOf { it.worst }))
            }
        }
        out.appendLine()
        out.appendLine("Source folders: unchanged (names, sizes and times of every entry compared before and after).")
    }

    /** Linear RGB of every [stride]th pixel, 0..1, by the sRGB curve. */
    private fun readLinear(path: Path, stride: Int): FloatArray {
        val info = TiffReader.readInfo(path)
        val ch = info.channels
        val max = if (info.bitsPerSample == 8) 255 else 65535
        val lut = FloatArray(max + 1) { GainFitter.srgbToLinear(it / max.toDouble()).toFloat() }
        val count = ((info.width * info.height + stride - 1) / stride).toInt()
        val out = FloatArray(count * 3)
        var index = 0L
        val read = if (info.bitsPerSample == 8) TiffReader::streamSamples8 else TiffReader::streamSamples16
        read(path, 65536) { buf, n ->
            for (i in 0 until n) {
                val sample = index + i
                val pixel = sample / ch
                val c = (sample % ch).toInt()
                if (c < 3 && pixel % stride == 0L) out[((pixel / stride) * 3 + c).toInt()] = lut[buf[i].coerceIn(0, max)]
            }
            index += n
        }
        return out
    }

    private fun camera(exiftool: Path, raw: Path): String = try {
        val p = ProcessBuilder(listOf(exiftool.toString(), "-s3", "-Model", raw.toString())).redirectErrorStream(true).start()
        val text = p.inputStream.bufferedReader().readText().trim()
        p.waitFor(60, TimeUnit.SECONDS)
        text.lineSequence().firstOrNull()?.takeIf { it.isNotBlank() } ?: "unknown camera"
    } catch (e: Exception) { "unknown camera" }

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
        return if (platform.os == OperatingSystem.MACOS) "${sh("/usr/sbin/sysctl", "-n", "hw.model")}, macOS ${sh("/usr/bin/sw_vers", "-productVersion")}, ${System.getProperty("os.arch")}"
        else "${System.getProperty("os.name")} ${System.getProperty("os.version")}, ${System.getProperty("os.arch")}"
    }

    private companion object {
        const val STRIDE = 7
        fun mired(k: Double) = 1_000_000.0 / k
        val adobeSpecs = listOf(
            Spec("Exposure", "Exposure2012", 0.0, listOf(-1.0, 0.5, 1.0), listOf(1.25, -0.5, -2.0, 2.0)) { it },
            Spec("Temperature", "Temperature", 5500.0, listOf(4000.0, 7000.0), listOf(3300.0, 4800.0, 7300.0)) { mired(it) - mired(5500.0) },
            Spec("Tint", "Tint", 0.0, listOf(-80.0, 30.0), listOf(-40.0, 55.0)) { it },
        )
        val rawTherapeeSpecs = listOf(
            Spec("Exposure", "Compensation", 0.0, listOf(-1.0, 0.5, 1.0), listOf(1.25, -0.5, -2.0, 2.0)) { it },
            Spec("Temperature", "Temperature", 5500.0, listOf(4000.0, 7000.0), listOf(3300.0, 4800.0, 7300.0)) { mired(it) - mired(5500.0) },
            Spec("Tint", "Green", 1.0, listOf(0.8, 1.25), listOf(0.9, 1.1, 1.4)) { ln(it) },
        )
    }
}
