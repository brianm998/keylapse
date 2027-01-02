package io.github.brianm998.keylapse.cli

import io.github.brianm998.keylapse.core.SettingValue
import io.github.brianm998.keylapse.core.whitebalance.CameraColour
import io.github.brianm998.keylapse.corpus.CorpusLocation
import io.github.brianm998.keylapse.corpus.CorpusStore
import io.github.brianm998.keylapse.engine.AdobeProgram
import io.github.brianm998.keylapse.engine.FrameJob
import io.github.brianm998.keylapse.engine.FrameResult
import io.github.brianm998.keylapse.engine.RawEngine
import io.github.brianm998.keylapse.engine.SharedControl
import io.github.brianm998.keylapse.engine.adobe.AdobeApps
import io.github.brianm998.keylapse.engine.adobe.AdobeEngine
import io.github.brianm998.keylapse.engine.adobe.AdobeLookupResult
import io.github.brianm998.keylapse.engine.rawtherapee.RawTherapeeEngine
import io.github.brianm998.keylapse.metadata.CameraColourReader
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
import java.util.concurrent.TimeUnit
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.io.path.extension
import kotlin.math.ln
import kotlin.math.roundToInt

/**
 * The brightness gap between Adobe's preview and RawTherapee's at the same exposure value (task 5043). Measurement only: it writes
 * one CSV line per frame and RawTherapee exposure offset to the file named by KEYLAPSE_BRIGHTNESS_OUT, with sequence labels and frame
 * numbers only. Run: `./gradlew :cli:whiteBalanceReal --tests '*EngineBrightnessRealChecks'` (it shares the tag of the white balance check).
 * The corpus is only read (raws are copied to a scratch folder first); no window opens.
 */
@Tag("white-balance-real")
@OptIn(ExperimentalPathApi::class)
class EngineBrightnessRealChecks {
    private val platform = Platform.current()
    private val tools = ToolDiscovery(platform.os, platform.tools).findAll(pathVariable = System.getenv("PATH"))
    private fun tool(t: Tool) = tools.firstOrNull { it.tool == t } as? ToolResult.Found

    @Test fun brightness() {
        val out = System.getenv("KEYLAPSE_BRIGHTNESS_OUT")?.takeIf { it.isNotBlank() }?.let { Path.of(it) } ?: return println("[brightness] SKIPPED: KEYLAPSE_BRIGHTNESS_OUT is not set")
        val dirs = platform.appDirs
        val root = System.getenv("KEYLAPSE_CORPUS_FOLDER")?.takeIf { it.isNotBlank() }?.let { Path.of(it) }
            ?: CorpusLocation.resolve(dirs.configDir.resolve("corpus-folder"), dirs)
        if (!Files.isDirectory(root)) return println("[brightness] SKIPPED: no corpus")
        val store = CorpusStore(root, platform.diskSpace, platform.cloner)
        val exif = tool(Tool.EXIFTOOL)
        val rt = tool(Tool.RAWTHERAPEE)
        val dngApp = (AdobeApps.findAll(platform.apps).firstOrNull { it.program == AdobeProgram.DNG_CONVERTER } as? AdobeLookupResult.Found)?.selected
        val converter = dngApp?.app?.resolve("Contents/MacOS/Adobe DNG Converter")
        if (rt == null || exif == null || dngApp == null || converter == null || !Files.isRegularFile(converter)) return println("[brightness] SKIPPED: an engine or ExifTool is missing")
        val scratch = Files.createTempDirectory("keylapse-brightness-")
        val lines = ArrayList<String>()
        try {
            val rtEngine: RawEngine = RawTherapeeEngine(scratch.resolve("rt"), rt.path)
            val adobeEngine: RawEngine = AdobeEngine(dngApp, scratch.resolve("adobe"), listOf(exif.path.toString()))
            val sides = listOf(
                WhiteBalanceSide("adobe", adobeEngine, dngApp.version ?: "unknown", true),
                WhiteBalanceSide("rawtherapee", rtEngine, rt.version ?: "unknown", true),
            )
            val (adobe, raw) = sides
            val adobeExposure = adobeEngine.controls(adobe.version).first { it.shared == SharedControl.EXPOSURE }
            val rtExposure = rtEngine.controls(raw.version).first { it.shared == SharedControl.EXPOSURE }
            lines += "ENV,adobe ${adobe.version},rawtherapee ${raw.version}"
            for (seq in store.list(deep = false).usable.sortedBy { it.label }) {
                if (seq.engines.none { it.engine.id == "adobe" } || seq.engines.none { it.engine.id == "rawtherapee" }) continue
                fun exposures(id: String): Map<Int, Double> {
                    val k = seq.engines.first { it.engine.id == id }.keyframes.byControl["exposure"] ?: return emptyMap()
                    return k.frames.mapNotNull { f -> (f.value as? SettingValue.Numeric)?.let { f.frame to it.value } }.toMap()
                }
                val ea = exposures("adobe"); val er = exposures("rawtherapee")
                val points = WhiteBalanceCheck.pointsOf(seq, sides).filter { it.frame in ea && it.frame in er }
                if (points.isEmpty()) continue
                val files = store.frameFiles(seq)
                val frames = pick(points.sortedBy { ea.getValue(it.frame) }, FRAMES)
                val camera = readColour(files[frames.first().frame - 1], converter, exif.path, scratch, seq.label, lines) ?: CameraColour.TYPICAL
                val copies = frames.mapIndexed { i, p ->
                    val dir = Files.createDirectories(scratch.resolve("copies"))
                    val f = files[p.frame - 1]
                    dir.resolve("${seq.label}-f$i.${f.fileName.toString().substringAfterLast('.', "raw")}").also { Files.copy(f, it) }
                }
                val source = frames.map { it.owner.getValue("adobe") }
                val converted = source.map { raw.scale.fromNeutral(adobe.scale.toNeutral(it.temperature, it.tint, camera), camera) }
                val refJobs = frames.mapIndexed { i, p ->
                    FrameJob(copies[i], i, adobe.settings(source[i]) + (adobeExposure.key to SettingValue.Numeric(ea.getValue(p.frame))))
                }
                val offsets = OFFSETS
                val rtJobs = ArrayList<FrameJob>()
                for ((i, p) in frames.withIndex()) for ((k, o) in offsets.withIndex()) {
                    val e = (ea.getValue(p.frame) + o).coerceIn(rtExposure.min, rtExposure.max)
                    rtJobs += FrameJob(copies[i], i * 100 + k, raw.settings(converted[i]) + (rtExposure.key to SettingValue.Numeric(e)))
                }
                val ref = grids(adobeEngine, refJobs)
                val tgt = grids(rtEngine, rtJobs)
                for ((i, p) in frames.withIndex()) {
                    val r = ref[i] ?: continue
                    for ((k, o) in offsets.withIndex()) {
                        val t = tgt[i * 100 + k] ?: continue
                        lines += "ROW,${seq.label},${p.frame},${ea.getValue(p.frame)},${er.getValue(p.frame)},$o,${stats(r, t)}"
                    }
                }
                println("[brightness] ${seq.label}: ${frames.size} frames done")
            }
        } finally {
            runCatching { scratch.deleteRecursively() }
        }
        Files.createDirectories(out.toAbsolutePath().parent)
        Files.writeString(out, lines.joinToString("\n") + "\n")
        println("[brightness] wrote ${lines.size} lines")
    }

    private fun grids(engine: RawEngine, jobs: List<FrameJob>): Map<Int, Grid?> {
        val res = HashMap<Int, Grid?>()
        for (r in runBlocking { engine.renderPreviews(jobs, WhiteBalanceCheck.PREVIEW_EDGE).toList() }) {
            res[r.index] = when (r) {
                is FrameResult.Ok -> Grid.read(r.file).also { runCatching { Files.deleteIfExists(r.file) } }
                is FrameResult.Failed -> { println("[brightness] a preview failed: ${r.reason.take(120)}"); null }
            }
        }
        return res
    }

    private fun <T> pick(sorted: List<T>, n: Int): List<T> =
        if (sorted.size <= n) sorted else (0 until n).map { sorted[(it * (sorted.size - 1).toDouble() / (n - 1)).roundToInt()] }.distinct()

    private fun log2(x: Double) = ln(x) / ln(2.0)

    /**
     * Comma-separated: log2 ratio (RawTherapee over Adobe) of the mean linear green, of the median cell green, of the mean green in the
     * darkest, middle and brightest third of the cells (ranked by Adobe's green), then the share of cells with a clipped channel in
     * Adobe and in RawTherapee, then the share of cells near black in Adobe and in RawTherapee, then the mean green of Adobe.
     */
    private fun stats(ref: Grid, pic: Grid): String {
        val n = Grid.CELLS
        val rg = DoubleArray(n) { ref.rgb[it * 3 + 1].toDouble() }
        val pg = DoubleArray(n) { pic.rgb[it * 3 + 1].toDouble() }
        val order = (0 until n).sortedBy { rg[it] }
        fun ratio(idx: List<Int>) = log2(idx.sumOf { pg[it] }.coerceAtLeast(1e-9) / idx.sumOf { rg[it] }.coerceAtLeast(1e-9))
        val third = n / 3
        fun clipped(g: Grid) = (0 until n).count { i -> (0..2).any { g.rgb[i * 3 + it] >= io.github.brianm998.keylapse.engine.GainFitter.CLIPPED } }.toDouble() / n
        fun black(g: Grid) = (0 until n).count { i -> g.rgb[i * 3 + 1] <= io.github.brianm998.keylapse.engine.GainFitter.NEAR_BLACK }.toDouble() / n
        val med = { a: DoubleArray -> median(a.toList()) }
        return listOf(
            ratio(order), log2(med(pg).coerceAtLeast(1e-9) / med(rg).coerceAtLeast(1e-9)),
            ratio(order.take(third)), ratio(order.subList(third, 2 * third)), ratio(order.drop(2 * third)),
            clipped(ref), clipped(pic), black(ref), black(pic), rg.average(),
        ).joinToString(",") { "%.4f".format(java.util.Locale.ROOT, it) }
    }

    /** The camera's colour from a DNG made from a copy of the frame; also prints the DNG's tone tags. */
    private fun readColour(frame: Path, converter: Path, exiftool: Path, scratch: Path, label: String, lines: MutableList<String>): CameraColour? {
        val work = Files.createTempDirectory(scratch, "colour-")
        try {
            val copy = work.resolve("colour.${frame.extension.ifEmpty { "raw" }}")
            Files.copy(frame, copy)
            val outDir = Files.createDirectory(work.resolve("out"))
            val p = ProcessBuilder(listOf(converter.toString(), "-mp", "-c", "-p2", "-d", outDir.toString(), copy.toString()))
                .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
            if (!p.waitFor(5, TimeUnit.MINUTES)) { p.destroyForcibly(); return null }
            val dng = Files.list(outDir).use { s -> s.filter { it.extension.lowercase() == "dng" }.findFirst().orElse(null) } ?: return null
            val q = ProcessBuilder(listOf(exiftool.toString(), "-s", "-BaselineExposure", "-BaselineExposureOffset", "-DefaultBlackRender", "-ProfileName", "-ProfileToneCurve", "-BaselineSharpness", dng.toString()))
                .redirectErrorStream(true).start()
            val text = q.inputStream.bufferedReader().readText()
            q.waitFor(60, TimeUnit.SECONDS)
            for (l in text.lines().filter { it.isNotBlank() }) lines += "DNG,$label,${l.replace(',', ';').take(200)}"
            return runBlocking { CameraColourReader(work, exiftool.toString()).read(dng) }.colour
        } finally {
            runCatching { work.deleteRecursively() }
        }
    }

    companion object {
        const val FRAMES = 8
        val OFFSETS = (0..10).map { it * 0.25 }
    }
}
