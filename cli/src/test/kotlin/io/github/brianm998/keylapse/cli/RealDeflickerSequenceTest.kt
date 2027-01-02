package io.github.brianm998.keylapse.cli

import io.github.brianm998.keylapse.core.ControlKey
import io.github.brianm998.keylapse.core.DeflickerLayer
import io.github.brianm998.keylapse.core.SettingValue
import io.github.brianm998.keylapse.core.SettingsLayers
import io.github.brianm998.keylapse.core.deflicker.smoothTarget
import io.github.brianm998.keylapse.core.resolveFrame
import io.github.brianm998.keylapse.engine.AdobeProgram
import io.github.brianm998.keylapse.engine.Detection
import io.github.brianm998.keylapse.engine.FrameJob
import io.github.brianm998.keylapse.engine.SharedControl
import io.github.brianm998.keylapse.engine.adobe.AdobeApps
import io.github.brianm998.keylapse.engine.adobe.AdobeEngine
import io.github.brianm998.keylapse.engine.adobe.AdobeLookupResult
import io.github.brianm998.keylapse.platform.Platform
import io.github.brianm998.keylapse.platform.Tool
import io.github.brianm998.keylapse.platform.ToolDiscovery
import io.github.brianm998.keylapse.platform.ToolResult
import io.github.brianm998.keylapse.project.ProjectFile
import io.github.brianm998.keylapse.render.deflicker.DeflickerOptions
import io.github.brianm998.keylapse.render.deflicker.DeflickerResult
import io.github.brianm998.keylapse.render.deflicker.DeflickerRun
import io.github.brianm998.keylapse.render.preview.PreviewCache
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Better deflicker, part 6 (task 4960): the whole run on a real night sequence, with the Adobe engine's previews from
 * DNG Converter. Photoshop is never started and no window is opened.
 *
 * Opt-in twice: tag `deflicker-night-real` keeps it out of `check` (run it with `./gradlew :cli:deflickerNightReal`), and it
 * is skipped unless `KEYLAPSE_DEFLICKER_PROJECT` names a saved Keylapse project file. The project's keyframes and base
 * values for the Adobe engine are used without its deflicker layer. The project file is copied first and only the copy is
 * read; the preview caches are temporary folders; nothing is written to the project or to the photos' folder.
 *
 * The report goes to `build/deflicker-night/deflicker-night-sequence.md` (docs/results holds the copy), and a per-frame table
 * next to it. The report holds no folder names, file names or paths.
 */
@Tag("deflicker-night-real")
class RealDeflickerSequenceTest {
    @TempDir lateinit var temp: Path

    private val platform = Platform.current()
    private val tools: Map<Tool, ToolResult.Found> by lazy {
        ToolDiscovery(platform.os, platform.tools).findAll(pathVariable = System.getenv("PATH"))
            .filterIsInstance<ToolResult.Found>().associateBy { it.tool }
    }
    private val adobeInstall by lazy {
        (AdobeApps.findAll(platform.apps).firstOrNull { it.program == AdobeProgram.DNG_CONVERTER } as? AdobeLookupResult.Found)?.selected
    }

    private class Region(val name: String, val range: IntRange)

    private fun log(message: String) = println("[deflicker-night %tT] %s".format(System.currentTimeMillis(), message))

    private fun sha256(file: Path): String {
        val md = MessageDigest.getInstance("SHA-256")
        Files.newInputStream(file).use { i ->
            val buf = ByteArray(1 shl 16)
            while (true) { val n = i.read(buf); if (n < 0) break; md.update(buf, 0, n) }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    /** Names, sizes and modification times of everything in the folder. */
    private fun snapshot(folder: Path): List<String> = Files.walk(folder).use { s ->
        s.sorted().toList().map {
            val a = Files.readAttributes(it, BasicFileAttributes::class.java)
            "${folder.relativize(it).joinToString("/")}|${a.size()}|${a.lastModifiedTime().toMillis()}"
        }
    }

    private fun machine(): String {
        val cpu = if (System.getProperty("os.name").startsWith("Mac")) {
            runCatching {
                val p = ProcessBuilder("/usr/sbin/sysctl", "-n", "machdep.cpu.brand_string").redirectErrorStream(true).start()
                val text = p.inputStream.readBytes().toString(Charsets.ISO_8859_1).trim()
                p.waitFor(30, TimeUnit.SECONDS)
                text
            }.getOrDefault("unknown")
        } else "n/a"
        return "${System.getProperty("os.name")} ${System.getProperty("os.version")} ${System.getProperty("os.arch")}, " +
            "$cpu, ${Runtime.getRuntime().availableProcessors()} cores, JDK ${System.getProperty("java.version")}"
    }

    private fun ev3(v: Double?) = if (v == null || v.isNaN()) "n/a" else "%.3f".format(Locale.ROOT, v)
    private fun ev4(v: Double?) = if (v == null || v.isNaN()) "n/a" else "%.4f".format(Locale.ROOT, v)

    /** "1-3, 7, 9-10" */
    private fun compact(frames: Collection<Int>): String {
        val sorted = frames.sorted()
        if (sorted.isEmpty()) return "none"
        val parts = ArrayList<String>()
        var start = sorted.first()
        var prev = start
        for (f in sorted.drop(1) + (Int.MAX_VALUE)) {
            if (f == prev + 1) { prev = f; continue }
            parts += if (start == prev) "$start" else "$start-$prev"
            start = f
            prev = f
        }
        return parts.joinToString(", ")
    }

    @Test
    fun deflickerTheWholeNight() {
        val variable = System.getenv("KEYLAPSE_DEFLICKER_PROJECT")?.takeIf { it.isNotBlank() }
        assumeTrue(variable != null, "KEYLAPSE_DEFLICKER_PROJECT is not set")
        val original = Path.of(variable!!)
        assumeTrue(Files.isRegularFile(original), "KEYLAPSE_DEFLICKER_PROJECT is not a file")
        for (t in listOf(Tool.EXIFTOOL, Tool.FFMPEG, Tool.FFPROBE)) assumeTrue(t in tools, "${t.id} is not installed")
        assumeTrue(adobeInstall != null, "Adobe DNG Converter is not installed")

        // Only a copy of the project is read.
        val projectHashBefore = sha256(original)
        val copy = temp.resolve("project.keylapse.json")
        Files.copy(original, copy, StandardCopyOption.REPLACE_EXISTING)
        val project = ProjectFile.load(copy)
        val source = Path.of(project.sourceFolder)
        assumeTrue(Files.isDirectory(source), "the project's photo folder is not here")
        val names = project.frames.map { it.name }
        assumeTrue(names.isNotEmpty() && names.all { Files.isRegularFile(source.resolve(it)) }, "not every photo of the project is in its folder")
        val n = names.size
        val sourceBefore = snapshot(source)

        val engine = AdobeEngine(adobeInstall, temp.resolve("engine"), listOf(tools.getValue(Tool.EXIFTOOL).path.toString()), platform)
        val version = runBlocking { (engine.detect() as? Detection.Installed)?.version ?: error("the Adobe engine is not usable") }
        val specs = engine.controls(version)
        val exposure = specs.single { it.shared == SharedControl.EXPOSURE }
        val record = project.recordOf("adobe")
        val keyframes = record.keyframes
        val base = record.base
        assertTrue(keyframes.byControl.isNotEmpty(), "the project has no keyframes for the Adobe engine")
        val keys = specs.map { ControlKey(it.cliName, it.interpolation, SettingValue.Numeric(it.default)) }
        val ranges = specs.associate { it.cliName to (it.min..it.max) }
        val engineKeys = specs.associate { it.cliName to it.key }

        // Jobs from the user's keyframes and base values, with the deflicker layer as given and nothing else.
        var clampedByLimits = 0
        fun jobs(layer: DeflickerLayer, range: IntRange = 1..n): List<FrameJob> = range.map { frame ->
            val resolved = resolveFrame(SettingsLayers(base, keyframes, deflicker = layer), frame, keys, ranges)
            if (layer.offsets.isNotEmpty()) clampedByLimits += resolved.clamps.size
            FrameJob(source.resolve(names[frame - 1]), frame, resolved.values.entries.associate { (id, v) -> engineKeys.getValue(id) to v })
        }
        val baseline = jobs(DeflickerLayer())
        val keyframesBefore = keyframes.byControl.mapValues { it.value.frames.toList() }

        fun newCache(label: String) = PreviewCache(Files.createDirectories(temp.resolve("cache-$label")), 8L * 1024 * 1024 * 1024)
        val measureOnly = DeflickerOptions(tolerance = 1e6, frameLimit = 1e6)

        // ---- the run ----
        log("deflicker run on $n frames")
        val cache1 = newCache("run")
        val passRms = ArrayList<Double>()
        var lastReport = -1L
        val started = System.nanoTime()
        val result: DeflickerResult = runBlocking {
            DeflickerRun(engine, version, cache1).run(
                baseline,
                progress = { passRms += listOfNotNull(it.rms); log("pass ${it.number} starts; error RMS before it ${ev4(it.rms)} EV") },
                frames = {
                    val tick = System.nanoTime() / 30_000_000_000L
                    if (it.done == it.total || it.done == 0 || tick != lastReport) {
                        lastReport = tick
                        log("${it.stage}${if (it.pass > 0) " ${it.pass}" else ""}: ${it.done} of ${it.total}")
                    }
                },
            )
        }
        val runSeconds = (System.nanoTime() - started) / 1e9
        log("run finished in %.0f s: %d passes, %d skipped, %d clamped".format(runSeconds, result.passes, result.skipped.size, result.clamped.size))

        // ---- the same previews again with the final offsets, in a fresh cache ----
        log("measuring again with the final offsets in a fresh cache")
        val corrected = jobs(result.layer)
        val cache2 = newCache("after")
        val started2 = System.nanoTime()
        val check = runBlocking { DeflickerRun(engine, version, cache2).run(corrected, options = measureOnly) }
        val checkSeconds = (System.nanoTime() - started2) / 1e9
        log("second measurement finished in %.0f s".format(checkSeconds))

        val regions = listOf(
            Region("Frames 1-100", 1..minOf(100, n)),
            Region("Frames 101-1480", minOf(101, n)..minOf(1480, n)),
            Region("Frames 1481-1569", minOf(1481, n)..n),
            Region("Whole sequence", 1..n),
        )
        // The worst grid region of each range, from the same cached previews (no new renders).
        fun worstRegion(range: IntRange, jobList: List<FrameJob>, cache: PreviewCache): String {
            if (range.count() < 2) return "n/a"
            val sub = runBlocking { DeflickerRun(engine, version, cache).run(jobList.subList(range.first - 1, range.last), options = measureOnly) }
            val w = sub.analysis.flicker?.worstRegionBefore ?: return "n/a"
            return "${w.region}, ${ev3(w.rmsEv)} EV"
        }

        val before = result.analysis.before
        val after = check.analysis.before
        val target = result.analysis.target
        val fixed15 = smoothTarget(DoubleArray(n) { before[it + 1] ?: Double.NaN }, 15)
        fun shift(range: IntRange): Pair<Int, Double>? =
            range.filter { it in target && fixed15[it - 1].isFinite() }.map { it to abs(target.getValue(it) - fixed15[it - 1]) }.maxByOrNull { it.second }
        val ramps = listOf("Frames 1-100" to regions[0].range, "Frames 1481-1569" to regions[2].range)

        // ---- the limits ----
        val middle = regions[1].range
        val middleNeighbour = DeflickerNightMetrics.neighbourRms(after, middle)
        val middlePulse = DeflickerNightMetrics.pulseRms(after, middle)
        val shifts = ramps.associate { (name, range) -> name to shift(range) }
        val afterOff = after.filter { (f, v) -> f in target && abs(v - target.getValue(f)) > DeflickerOptions().frameLimit }.keys
        val limits = listOf(
            Triple("Frames 101-1480: neighbour change below 0.015 EV RMS", middleNeighbour < 0.015, "${ev4(middleNeighbour)} EV RMS"),
            Triple("Frames 101-1480: pulse with a period of 12 to 50 frames below 0.015 EV", middlePulse < 0.015, "${ev4(middlePulse)} EV"),
            Triple("Ramps: target within 0.10 EV of the fixed-15 target", shifts.values.all { it != null && it.second <= 0.10 },
                shifts.entries.joinToString("; ") { (k, v) -> "$k: ${v?.let { "${ev3(it.second)} EV at frame ${it.first}" } ?: "n/a"}" }),
            Triple("No usable frame more than 0.02 EV from its target (the run's own check)", result.overLimit.isEmpty(),
                if (result.overLimit.isEmpty()) "none" else "${result.overLimit.size} frames: ${compact(result.overLimit)}"),
            Triple("No usable frame more than 0.02 EV from its target (the fresh measurement)", afterOff.isEmpty(),
                if (afterOff.isEmpty()) "none" else "${afterOff.size} frames: ${compact(afterOff)}"),
        )

        // ---- the report ----
        val report = StringBuilder()
        val paths = listOf(source.toString(), temp.toString(), original.toString())
        fun redact(text: String) = paths.fold(text) { t, p -> t.replace(p, "<path>") }
        report.appendLine("# Deflicker on a real night sequence")
        report.appendLine()
        report.appendLine("Produced by `RealDeflickerSequenceTest` (`./gradlew :cli:deflickerNightReal`, outside `check`, tag `deflicker-night-real`), task 4960. Every number below is copied from the test's own report (`cli/build/deflicker-night/deflicker-night-sequence.md`); the per-frame table is `deflicker-night-frames.tsv` next to it. The sequence is not named here.")
        report.appendLine()
        report.appendLine("- Machine: ${machine()}.")
        report.appendLine("- Engine: Adobe DNG Converter $version (Camera Raw ${adobeInstall?.cameraRaw ?: "unknown"}) for previews; the project's keyframes and base values are those of the Adobe engine (locked to version ${project.engineRef("adobe").version}), without its deflicker layer. Photoshop was not started.")
        report.appendLine("- Sequence: $n frames, ${keyframes.byControl.values.sumOf { it.frames.size }} keyframe points on ${keyframes.byControl.size} controls.")
        report.appendLine("- Run: default options (adaptive smoothing, tolerance ${DeflickerOptions().tolerance} EV RMS, per-frame limit ${DeflickerOptions().frameLimit} EV, at most 5 passes), previews of 640 px on the long edge, one preview batch at a time.")
        report.appendLine("- Measured on a second, separate render of every frame with the final offsets in a fresh preview cache, not on the run's own last passes.")
        report.appendLine()
        report.appendLine("## Limits")
        report.appendLine()
        report.appendLine("| Limit | Result | Numbers |")
        report.appendLine("|---|---|---|")
        for ((name, ok, numbers) in limits) report.appendLine("| $name | ${if (ok) "met" else "**MISSED**"} | $numbers |")
        report.appendLine()
        report.appendLine("## Neighbour change and pulse")
        report.appendLine()
        report.appendLine("Neighbour change is the RMS of the whole-picture EV difference between frames f and f+1, over the pairs inside the range that were both measured. The pulse is the RMS of the part of the curve with a period of 12 to 50 frames (straight line removed, Hann window, Fourier bins of those periods; a sine of amplitude A reads A/sqrt 2).")
        report.appendLine()
        report.appendLine("| Range | Neighbour change before | after | Pulse 12-50 before | after | Worst grid region before | after | Largest step before | after |")
        report.appendLine("|---|---|---|---|---|---|---|---|---|")
        for (r in regions) {
            fun step(m: Map<Int, Double>) = DeflickerNightMetrics.largestStep(m, r.range)?.let { "frame ${it.first}, %+.3f EV".format(Locale.ROOT, it.second) } ?: "n/a"
            val regionBefore = worstRegion(r.range, baseline, cache1)
            val regionAfter = worstRegion(r.range, corrected, cache2)
            report.appendLine(
                "| ${r.name} | ${ev4(DeflickerNightMetrics.neighbourRms(before, r.range))} | ${ev4(DeflickerNightMetrics.neighbourRms(after, r.range))} | " +
                    "${ev4(DeflickerNightMetrics.pulseRms(before, r.range))} | ${ev4(DeflickerNightMetrics.pulseRms(after, r.range))} | " +
                    "$regionBefore | $regionAfter | ${step(before)} | ${step(after)} |",
            )
        }
        report.appendLine()
        report.appendLine("Worst frame is the largest neighbour step in EV (the later frame of the pair, signed). Worst region is the grid cell (4 x 4 cells) with the largest neighbour-change RMS; clouds and lights can change a cell for real.")
        report.appendLine()
        report.appendLine("## Ramps against the fixed 15-frame target")
        report.appendLine()
        report.appendLine("Largest distance between the adaptive target the run used and the fixed 15-frame window target of the same first measurement.")
        report.appendLine()
        for ((name, s) in shifts) report.appendLine("- $name: ${s?.let { "${ev3(it.second)} EV at frame ${it.first}" } ?: "n/a"}")
        val steady = middle.filter { it in target && fixed15[it - 1].isFinite() }
        report.appendLine("- For information, frames 101-1480: largest ${ev3(steady.maxOfOrNull { abs(target.getValue(it) - fixed15[it - 1]) })} EV, RMS ${ev4(Math.sqrt(steady.sumOf { (target.getValue(it) - fixed15[it - 1]).let { d -> d * d } } / steady.size.coerceAtLeast(1)))} EV.")
        report.appendLine()
        report.appendLine("## The run")
        report.appendLine()
        report.appendLine("- State: ${result.analysis.state}; passes: ${result.passes}; error RMS before each pass: ${passRms.joinToString(", ") { ev4(it) }}; after the last pass ${ev4(result.rms)} EV.")
        report.appendLine("- Estimated gain ${"%.3f".format(Locale.ROOT, result.gain)}; offsets set on ${result.layer.offsets.size} frames, largest ${ev3(result.layer.offsets.values.maxOfOrNull { abs(it) })} EV.")
        report.appendLine("- Skipped frames: ${result.skipped.size}" + if (result.skipped.isEmpty()) "." else ", by reason:")
        for ((reason, frames) in result.skipped.entries.groupBy({ redact(it.value) }, { it.key })) report.appendLine("  - frames ${compact(frames)}: $reason")
        report.appendLine("- Clamped frames (exposure at the engine's limit): ${result.clamped.size}" + if (result.clamped.isEmpty()) "." else ": ${compact(result.clamped)}.")
        report.appendLine("- Frames the run left over the ${DeflickerOptions().frameLimit} EV limit: ${result.overLimit.size}" + if (result.overLimit.isEmpty()) "." else ": ${compact(result.overLimit)}.")
        report.appendLine("- Offsets that reached the range limit when resolved again: $clampedByLimits.")
        report.appendLine("- Time: the run %.0f s; the second measurement %.0f s.".format(Locale.ROOT, runSeconds, checkSeconds))
        report.appendLine("- Frames measured before: ${before.size} of $n; after: ${after.size} of $n; skipped in the second measurement: ${check.skipped.size}.")
        report.appendLine()

        // ---- nothing of the user's changed ----
        assertEquals(keyframesBefore, keyframes.byControl.mapValues { it.value.frames.toList() }, "the user's keyframes changed")
        assertEquals(projectHashBefore, sha256(original), "the project file changed")
        assertEquals(sourceBefore, snapshot(source), "the photo folder changed")
        report.appendLine("The project file (SHA-256) and the photo folder (names, sizes, modification times: ${sourceBefore.size} entries) were identical before and after; the user's keyframes were not changed.")

        val text = report.toString()
        assertTrue(paths.none { text.contains(it) }, "the report holds a path")
        val out = System.getProperty("keylapse.real.deflickerNight")?.let { Path.of(it) } ?: Path.of("build", "deflicker-night", "deflicker-night-sequence.md")
        Files.createDirectories(out.toAbsolutePath().parent)
        Files.writeString(out, text)
        val table = StringBuilder("frame\tbefore_ev\ttarget_ev\tfixed15_target_ev\tafter_ev\toffset_ev\n")
        for (f in 1..n) table.append("$f\t${ev4(before[f])}\t${ev4(target[f])}\t${ev4(fixed15[f - 1])}\t${ev4(after[f])}\t${ev4(result.layer.offsets[f] ?: 0.0)}\n")
        Files.writeString(out.resolveSibling("deflicker-night-frames.tsv"), table.toString())
        log("report written; " + limits.joinToString(" | ") { (name, ok, _) -> "${if (ok) "met" else "MISSED"}: $name" })

        // A missed limit is recorded above and fails the test; the limits are not loosened.
        val missed = limits.filter { !it.second }
        assertTrue(missed.isEmpty(), "missed: " + missed.joinToString("; ") { "${it.first} (${it.third})" })
    }
}
