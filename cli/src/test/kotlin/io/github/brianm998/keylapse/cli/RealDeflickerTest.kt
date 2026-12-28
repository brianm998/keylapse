package io.github.brianm998.keylapse.cli

import io.github.brianm998.keylapse.core.BaseLayer
import io.github.brianm998.keylapse.core.ControlKey
import io.github.brianm998.keylapse.core.DeflickerLayer
import io.github.brianm998.keylapse.core.Keyframe
import io.github.brianm998.keylapse.core.KeyframeLayer
import io.github.brianm998.keylapse.core.Keyframes
import io.github.brianm998.keylapse.core.SettingValue
import io.github.brianm998.keylapse.core.SettingsLayers
import io.github.brianm998.keylapse.core.deflicker.smoothTarget
import io.github.brianm998.keylapse.core.resolveFrame
import io.github.brianm998.keylapse.engine.AdobeProgram
import io.github.brianm998.keylapse.engine.Detection
import io.github.brianm998.keylapse.engine.FrameJob
import io.github.brianm998.keylapse.engine.RawEngine
import io.github.brianm998.keylapse.engine.SharedControl
import io.github.brianm998.keylapse.engine.adobe.AdobeApps
import io.github.brianm998.keylapse.engine.adobe.AdobeEngine
import io.github.brianm998.keylapse.engine.adobe.AdobeLookupResult
import io.github.brianm998.keylapse.engine.rawtherapee.RawTherapeeEngine
import io.github.brianm998.keylapse.metadata.ExifToolReader
import io.github.brianm998.keylapse.platform.Platform
import io.github.brianm998.keylapse.platform.Tool
import io.github.brianm998.keylapse.platform.ToolDiscovery
import io.github.brianm998.keylapse.platform.ToolResult
import io.github.brianm998.keylapse.render.ChunkPlan
import io.github.brianm998.keylapse.render.FinalRender
import io.github.brianm998.keylapse.render.ProResEncoder
import io.github.brianm998.keylapse.render.RenderEvent
import io.github.brianm998.keylapse.render.deflicker.DeflickerEvent
import io.github.brianm998.keylapse.render.deflicker.DeflickerOptions
import io.github.brianm998.keylapse.render.deflicker.DeflickerResult
import io.github.brianm998.keylapse.render.deflicker.DeflickerRun
import io.github.brianm998.keylapse.render.preview.PreviewCache
import io.github.brianm998.keylapse.verify.BitDepthVerdict
import io.github.brianm998.keylapse.verify.EngineVerifier
import io.github.brianm998.keylapse.verify.SettingsVerdict
import io.github.brianm998.keylapse.verify.VerificationStore
import io.github.brianm998.keylapse.video.ExportSettings
import io.github.brianm998.keylapse.video.FrameRate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.io.TempDir
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlin.io.path.extension
import kotlin.io.path.isRegularFile
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.sqrt
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Milestone 4 acceptance (task 4397): deflicker with the real engines. Opt-in twice: it is outside `check`
 * (tag `milestone4-real`, run by `./gradlew :cli:milestone4Real`), and every test is skipped unless
 * `KEYLAPSE_TEST_SEQUENCE` names a folder of raws and the tools are installed. A part that needs a program
 * that is missing (the Adobe DNG Converter, RawTherapee) is skipped on its own.
 *
 * The known flicker is a test-only layer: a random sign times [FLICKER] EV from the fixed seed [SEED], added to the
 * exposure of frames 1 to 100 in the jobs the deflicker run measures. The user's keyframes are never touched.
 * Nothing is written to the source folder. Results go to `build/milestone4/milestone-4-raw.md` for docs/results.
 */
@Tag("milestone4-real")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RealDeflickerTest {
    @TempDir lateinit var temp: Path

    private val source: Path? = System.getenv("KEYLAPSE_TEST_SEQUENCE")?.takeIf { it.isNotBlank() }?.let { Path.of(it) }
    private val platform = Platform.current()
    private val tools: Map<Tool, ToolResult.Found> by lazy {
        ToolDiscovery(platform.os, platform.tools).findAll(pathVariable = System.getenv("PATH"))
            .filterIsInstance<ToolResult.Found>().associateBy { it.tool }
    }
    private val adobeInstall by lazy {
        (AdobeApps.findAll(platform.apps).firstOrNull { it.program == AdobeProgram.DNG_CONVERTER } as? AdobeLookupResult.Found)?.selected
    }
    private val report = StringBuilder()
    private var before: List<String>? = null

    private fun requireSetup(needRawTherapee: Boolean, needAdobe: Boolean): Path {
        val folder = source
        assumeTrue(folder != null && Files.isDirectory(folder), "KEYLAPSE_TEST_SEQUENCE is not set to a folder")
        assumeTrue(raws(folder!!).size >= FRAMES, "the sequence has fewer than $FRAMES raw files")
        for (t in listOf(Tool.EXIFTOOL, Tool.FFMPEG, Tool.FFPROBE)) assumeTrue(t in tools, "${t.id} is not installed")
        if (needRawTherapee) assumeTrue(Tool.RAWTHERAPEE in tools, "rawtherapee is not installed")
        if (needAdobe) assumeTrue(adobeInstall != null, "Adobe DNG Converter is not installed")
        return folder
    }

    private fun raws(folder: Path): List<Path> = Files.list(folder).use { s ->
        s.filter { it.isRegularFile() && it.extension.equals("arw", ignoreCase = true) }.sorted().toList()
    }

    private fun engine(kind: String, dir: Path): RawEngine = when (kind) {
        "rawtherapee" -> RawTherapeeEngine(workDir = dir, executable = tools.getValue(Tool.RAWTHERAPEE).path)
        else -> AdobeEngine(adobeInstall, dir, listOf(tools.getValue(Tool.EXIFTOOL).path.toString()), platform)
    }

    // ---- the known flicker, as a layer that exists only here ----

    private fun flicker(frames: Int, seed: Int = SEED): DoubleArray {
        val random = Random(seed)
        return DoubleArray(frames) { if (random.nextBoolean()) FLICKER else -FLICKER }
    }

    private class Setup(val keys: KeyframeLayer, val base: BaseLayer, val exposure: ControlKey)

    /** The user's settings: one exposure keyframe pair, held fixed. They must be identical before and after. */
    private fun userLayers(exposureDefault: Double, first: Int, last: Int): Setup {
        val key = ControlKey("exposure", io.github.brianm998.keylapse.core.InterpolationKind.LINEAR, SettingValue.Numeric(exposureDefault))
        val keys = KeyframeLayer(listOf(Keyframes(key, listOf(Keyframe(first, SettingValue.Numeric(0.0)), Keyframe(last, SettingValue.Numeric(0.0))))))
        return Setup(keys, BaseLayer(), key)
    }

    private fun jobs(sources: List<Path>, firstIndex: Int, setup: Setup, engineKey: String, flickerEv: DoubleArray?, layer: DeflickerLayer = DeflickerLayer()): List<FrameJob> =
        sources.indices.map { i ->
            val frame = firstIndex + i
            val resolved = resolveFrame(SettingsLayers(setup.base, setup.keys, deflicker = layer), frame, listOf(setup.exposure))
            val ev = (resolved.values.getValue("exposure") as SettingValue.Numeric).value + (flickerEv?.get(i) ?: 0.0)
            FrameJob(sources[i], frame, mapOf(engineKey to SettingValue.Numeric(ev)))
        }

    // ---- the checks that apply to every part ----

    private fun snapshot(folder: Path, hashed: Set<String>): List<String> {
        val out = ArrayList<String>()
        Files.walk(folder).use { s ->
            for (p in s.sorted().toList()) {
                val a = Files.readAttributes(p, BasicFileAttributes::class.java)
                val sum = if (a.isRegularFile && p.fileName.toString() in hashed) {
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

    private fun run(vararg command: String): String {
        val log = Files.createTempFile(temp, "cmd", ".log")
        val p = ProcessBuilder(command.toList()).redirectErrorStream(true).redirectOutput(log.toFile()).start()
        assertTrue(p.waitFor(30, TimeUnit.MINUTES), "timed out: ${command.first()}")
        val text = Files.readString(log, Charsets.ISO_8859_1)
        assertEquals(0, p.exitValue(), "${command.first()} failed: ${text.takeLast(2000)}")
        return text
    }

    private fun machine(): String {
        val cpu = if (System.getProperty("os.name").startsWith("Mac")) {
            runCatching { run("/usr/sbin/sysctl", "-n", "machdep.cpu.brand_string").trim() }.getOrDefault("unknown")
        } else "n/a"
        return "${System.getProperty("os.name")} ${System.getProperty("os.version")} ${System.getProperty("os.arch")}, " +
            "$cpu, ${Runtime.getRuntime().availableProcessors()} cores, JDK ${System.getProperty("java.version")}"
    }

    private fun flush() {
        val target = Path.of("build", "milestone4", "milestone-4-raw.md")
        Files.createDirectories(target.parent)
        Files.writeString(target, report.toString())
    }

    private fun rms(values: Collection<Double>) = if (values.isEmpty()) Double.NaN else sqrt(values.sumOf { it * it } / values.size)

    private class Run(val result: DeflickerResult, val passRms: List<Double>, val seconds: Double)

    private fun deflicker(engine: RawEngine, version: String, frames: List<FrameJob>, options: DeflickerOptions = DeflickerOptions()): Run {
        val cacheDir = Files.createTempDirectory(temp, "cache")
        val cache = PreviewCache(cacheDir, 4L * 1024 * 1024 * 1024)
        val runner = DeflickerRun(engine, version, cache)
        val started = System.nanoTime()
        val events = runBlocking { runner.events(frames, DeflickerLayer(), options).toList() }
        val seconds = (System.nanoTime() - started) / 1e9
        val result = (events.last() as DeflickerEvent.Finished).result
        return Run(result, events.filterIsInstance<DeflickerEvent.Pass>().mapNotNull { it.rms }, seconds)
    }

    private fun versionOf(engine: RawEngine) = runBlocking {
        (engine.detect() as? Detection.Installed)?.version ?: error("${engine.id} is not usable")
    }

    private fun describeVersions(kind: String, version: String) = when (kind) {
        "rawtherapee" -> "RawTherapee $version"
        else -> "Adobe DNG Converter $version (Camera Raw ${adobeInstall?.cameraRaw ?: "unknown"})"
    }

    private fun header(kind: String, version: String) {
        report.appendLine("## ${kind.replaceFirstChar { it.uppercase() }}")
        report.appendLine("engine: ${describeVersions(kind, version)}")
    }

    // ---- 1. the added flicker on frames 1 to 100, on each engine ----

    /** Frames [first] to [last], numbered from 1. Only the run on the frames after [UNSTABLE] must reach the tolerance; the other is recorded. */
    private fun addedFlicker(kind: String, first: Int, last: Int, mustConverge: Boolean) {
        val folder = requireSetup(needRawTherapee = kind == "rawtherapee", needAdobe = kind == "adobe")
        val count = last - first + 1
        val sources = raws(folder).subList(first - 1, last)
        val hashed = sources.map { it.fileName.toString() }.toSet()
        val snapshotBefore = snapshot(folder, hashed)
        val engine = engine(kind, temp.resolve("$kind-engine"))
        val version = versionOf(engine)
        val exposure = engine.controls(version).single { it.shared == SharedControl.EXPOSURE }
        val setup = userLayers(exposure.default, first, last)
        val keysBefore = setup.keys.byControl.getValue("exposure").frames.toList()
        val noise = flicker(count)

        // The clean sequence first, so the added flicker can be told from what the photos already have.
        val clean = jobs(sources, first, setup, exposure.key, null)
        val flickered = jobs(sources, first, setup, exposure.key, noise)
        val cleanRun = deflicker(engine, version, clean, DeflickerOptions(tolerance = 1e6))
        val run = deflicker(engine, version, flickered)
        val result = run.result

        // The correction, applied to the baseline jobs, measured again with a fresh preview cache.
        val corrected = jobs(sources, first, setup, exposure.key, noise, result.layer)
        val check = deflicker(engine, version, corrected, DeflickerOptions(tolerance = 1e6))
        val frames = (first..last).toList()
        val cleanEv = frames.map { cleanRun.result.analysis.before[it] ?: Double.NaN }
        val flickerEv = frames.map { result.analysis.before[it] ?: Double.NaN }
        val correctedEv = frames.map { check.result.analysis.before[it] ?: Double.NaN }
        fun roughness(v: List<Double>) = rms(v.indices.map { v[it] - smoothTarget(v.toDoubleArray(), 15)[it] }.filter { !it.isNaN() })
        val smoothClean = smoothTarget(cleanEv.toDoubleArray(), 15)
        val rawRoughClean = roughness(cleanEv)
        val rawRoughFlicker = roughness(flickerEv)
        val rawRoughCorrected = roughness(correctedEv)
        // The measured residual of the corrected frames against the smooth curve of the clean photos.
        val residual = rms(frames.indices.map { correctedEv[it] - smoothClean[it] }.filter { !it.isNaN() })
        val addedError = rms(frames.indices.map { flickerEv[it] - cleanEv[it] }.filter { !it.isNaN() })

        header(kind, version)
        report.appendLine("### Added flicker on frames $first-$last")
        report.appendLine("exposure control: key ${exposure.key}, range ${exposure.min}..${exposure.max}, step ${exposure.step}")
        report.appendLine("added flicker: random sign x $FLICKER EV from seed $SEED on frames $first-$last (RMS $FLICKER EV)")
        report.appendLine("measured RMS of the added flicker, as the engine renders it: %.4f EV (clean sequence roughness %.4f EV)".format(addedError, rawRoughClean))
        report.appendLine("error per pass (RMS of target minus measurement, before each pass): " + run.passRms.joinToString(", ") { "%.4f".format(it) } +
            "; after the last pass %.4f".format(result.rms ?: Double.NaN))
        report.appendLine("passes: ${result.passes}, state ${result.analysis.state}, estimated gain %.3f, skipped ${result.skipped.size}, clamped ${result.clamped.size}".format(result.gain))
        report.appendLine("time for the run (previews, 640 px long edge): %.0f s".format(run.seconds))
        report.appendLine("re-measured after applying the layer (fresh previews): roughness %.4f EV (before %.4f); RMS against the smooth curve of the clean photos %.4f EV".format(rawRoughCorrected, rawRoughFlicker, residual))
        report.appendLine("tolerance ${DeflickerOptions().tolerance} EV RMS; offsets set on ${result.layer.offsets.size} frames, largest %.3f EV".format(result.layer.offsets.values.maxOfOrNull { abs(it) } ?: 0.0))

        report.appendLine("per frame (EV of the preview's brightness): frame, clean, flickered, target, best measured, corrected re-measured, added flicker, layer offset")
        for (f in frames) {
            report.appendLine("%d %.3f %.3f %.3f %.3f %.3f %+.2f %+.3f".format(f, cleanEv[f - first], flickerEv[f - first], result.analysis.target[f] ?: Double.NaN,
                result.analysis.after[f] ?: Double.NaN, correctedEv[f - first], noise[f - first], result.layer.offsets[f] ?: 0.0))
        }
        // The user's keyframes and the source folder are unchanged.
        assertEquals(keysBefore, setup.keys.byControl.getValue("exposure").frames.toList(), "the user's keyframes changed")
        assertEquals(snapshotBefore, snapshot(folder, hashed), "the source folder changed")
        report.appendLine("user keyframes identical before and after; source folder: ${snapshotBefore.size} entries identical (names, sizes, modification times; SHA-256 of the $count used raws)")
        flush()

        assertTrue(result.passes <= 5, "more than 5 passes: ${result.passes}")
        if (mustConverge) assertTrue(result.rms != null && result.rms!! < DeflickerOptions().tolerance, "did not fall below the tolerance: ${result.rms}, per pass ${run.passRms}")
    }

    @Test fun addedFlickerRawTherapee() = addedFlicker("rawtherapee", 1, FRAMES, mustConverge = false)

    @Test fun addedFlickerRawTherapeeAfterTheBrightFrames() = addedFlicker("rawtherapee", UNSTABLE + 1, FRAMES, mustConverge = true)

    @Test fun addedFlickerAdobe() = addedFlicker("adobe", 1, FRAMES, mustConverge = false)

    @Test fun addedFlickerAdobeAfterTheBrightFrames() = addedFlicker("adobe", UNSTABLE + 1, FRAMES, mustConverge = true)

    // ---- the engine's own response to exposure, for the frames where the deflicker run struggles ----

    private fun response(kind: String) {
        val folder = requireSetup(needRawTherapee = kind == "rawtherapee", needAdobe = kind == "adobe")
        val all = raws(folder)
        val engine = engine(kind, temp.resolve("$kind-response"))
        val version = versionOf(engine)
        val exposure = engine.controls(version).single { it.shared == SharedControl.EXPOSURE }
        val chosen = listOf(1, 2, 3, 6, 10, 12, 14, 20, 30, 60)
        val steps = listOf(-0.4, -0.2, -0.1, 0.0, 0.1, 0.2, 0.4)
        val cache = PreviewCache(Files.createTempDirectory(temp, "response"), 1L shl 30)
        header(kind, version)
        report.appendLine("### Response of the preview brightness (EV) to exposure, relative to exposure 0; steps ${steps.joinToString(" ")}")
        for (f in chosen) {
            val job = { ev: Double -> FrameJob(all[f - 1], f, mapOf(exposure.key to SettingValue.Numeric(ev))) }
            val values = steps.map { ev ->
                val run = deflicker(engine, version, listOf(job(ev), job(ev).copy(index = f + 1, source = all[f])), DeflickerOptions(tolerance = 1e6))
                run.result.analysis.before.getValue(f)
            }
            val zero = values[steps.indexOf(0.0)]
            report.appendLine("frame $f (brightness %.3f at 0): ".format(zero) + values.joinToString(" ") { "%+.3f".format(it - zero) })
        }
        flush()
    }

    @Test fun responseRawTherapee() = response("rawtherapee")

    @Test fun responseAdobe() = response("adobe")

    // ---- 2. later frames with camera steps of about a third of a stop ----

    private fun cameraSteps(kind: String) {
        val folder = requireSetup(needRawTherapee = kind == "rawtherapee", needAdobe = kind == "adobe")
        val all = raws(folder)
        val records = runBlocking { ExifToolReader(temp.resolve("exif"), tools.getValue(Tool.EXIFTOOL).path.toString()).read(all.map { it }) }.associateBy { it.fileName }
        // Camera exposure as stops: log2(shutter x ISO / aperture squared), so that a step is a number.
        val camera = all.map { f ->
            val r = records[f.fileName.toString()]
            if (r?.shutter == null || r.iso == null || r.aperture == null) Double.NaN
            else ln(r.shutter!!.seconds * r.iso!! / (r.aperture!! * r.aperture!!)) / ln(2.0)
        }
        val steps = (1 until all.size).filter { camera[it].isFinite() && camera[it - 1].isFinite() && abs(camera[it] - camera[it - 1]) in 0.25..0.45 }
        assumeTrue(steps.isNotEmpty(), "no camera steps of about a third of a stop in the sequence")
        val firstStep = steps.firstOrNull { it > 200 } ?: steps.first()
        val start = (firstStep - 40).coerceAtLeast(0)
        val end = minOf(all.size, start + 100)
        val inside = steps.filter { it in start + 1 until end }
        val sources = all.subList(start, end)
        val hashed = sources.map { it.fileName.toString() }.toSet()
        val snapshotBefore = snapshot(folder, hashed)
        val engine = engine(kind, temp.resolve("$kind-steps-engine"))
        val version = versionOf(engine)
        val exposure = engine.controls(version).single { it.shared == SharedControl.EXPOSURE }
        val setup = userLayers(exposure.default, start + 1, end)
        val baseline = jobs(sources, start + 1, setup, exposure.key, null)
        val run = deflicker(engine, version, baseline)
        val result = run.result
        val check = deflicker(engine, version, jobs(sources, start + 1, setup, exposure.key, null, result.layer), DeflickerOptions(tolerance = 1e6))

        header(kind, version)
        report.appendLine("### Camera steps (frames ${start + 1}-$end, no flicker added)")
        report.appendLine("camera exposure steps of 0.25 to 0.45 stop inside the range, at frames: " +
            inside.joinToString(", ") { "${it + 1} (%+.2f)".format(camera[it] - camera[it - 1]) })
        report.appendLine("error per pass: " + run.passRms.joinToString(", ") { "%.4f".format(it) } + "; after the last pass %.4f".format(result.rms ?: Double.NaN))
        report.appendLine("passes: ${result.passes}, state ${result.analysis.state}, estimated gain %.3f, skipped ${result.skipped.size}, clamped ${result.clamped.size}".format(result.gain))
        report.appendLine("time for the run: %.0f s".format(run.seconds))
        for (s in inside) {
            val frame = s + 1
            fun jump(m: Map<Int, Double>): Double {
                val a = (frame - 3 until frame).mapNotNull { m[it] }.average()
                val b = (frame until frame + 3).mapNotNull { m[it] }.average()
                return b - a
            }
            report.appendLine(
                "step at frame $frame (camera %+.2f stop): measured picture jump over 3 frames each side %+.3f EV before, %+.3f EV after the layer, smooth target jump %+.3f EV; layer offsets %s"
                    .format(camera[s] - camera[s - 1], jump(result.analysis.before), jump(check.result.analysis.before), jump(result.analysis.target),
                        (frame - 2..frame + 1).joinToString(" ") { "%+.2f".format(result.layer.offsets[it] ?: 0.0) }),
            )
        }
        for (s in inside) {
            val frame = s + 1
            val range = (frame - 3..frame + 3).filter { it in result.analysis.before }
            report.appendLine("picture brightness around frame $frame, frames ${range.first()}-${range.last()}: before " +
                range.joinToString(" ") { "%.3f".format(result.analysis.before.getValue(it)) } + "; after the layer " +
                range.joinToString(" ") { "%.3f".format(check.result.analysis.before[it] ?: Double.NaN) } + "; target " +
                range.joinToString(" ") { "%.3f".format(result.analysis.target[it] ?: Double.NaN) })
        }
        report.appendLine("re-measured RMS against the smooth target after the layer: %.4f EV".format(
            rms(check.result.analysis.before.filterKeys { it in result.analysis.target }.map { (k, v) -> v - result.analysis.target.getValue(k) })))
        assertEquals(snapshotBefore, snapshot(folder, hashed), "the source folder changed")
        report.appendLine("source folder identical before and after")
        flush()
    }

    @Test fun cameraStepsRawTherapee() = cameraSteps("rawtherapee")

    @Test fun cameraStepsAdobe() = cameraSteps("adobe")

    // ---- 3. a final video made from the corrected settings ----

    private fun frameMeans(video: Path): List<DoubleArray> {
        val raw = Files.createTempFile(temp, "means", ".rgb")
        run(
            tools.getValue(Tool.FFMPEG).path.toString(), "-v", "error", "-y", "-i", video.toString(),
            "-vf", "scale=1:1:flags=area+accurate_rnd+full_chroma_int:in_color_matrix=bt709:in_range=tv:out_range=pc,format=rgb48le",
            "-f", "rawvideo", raw.toString(),
        )
        val b = ByteBuffer.wrap(Files.readAllBytes(raw)).order(ByteOrder.LITTLE_ENDIAN)
        return List(b.remaining() / 6) { DoubleArray(3) { (b.short.toInt() and 0xFFFF) / 65535.0 } }
    }

    /** EV of the mean picture brightness: luma of the encoded means, back to linear light with a 2.4 power. */
    private fun evOf(rgb: DoubleArray) = ln((0.2126 * rgb[0] + 0.7152 * rgb[1] + 0.0722 * rgb[2]).coerceAtLeast(1e-6).pow(2.4)) / ln(2.0)

    private fun render(probe: RawEngine, version: String, frames: List<FrameJob>, name: String): Path {
        val target = temp.resolve("$name.mov")
        val plan = ChunkPlan(frames, 6000, 4000)
        val encoder = ProResEncoder(tools.getValue(Tool.FFMPEG).path.toString(), tools.getValue(Tool.FFPROBE).path.toString())
        val finalRender = FinalRender({ dir -> engine(probe.id, dir) }, encoder, lockedVersion = version, export = ExportSettings(width = 1280))
        val events = runBlocking { finalRender.render(plan, FrameRate(24), target).flowOn(Dispatchers.IO).toList() }
        val done = events.lastOrNull()
        assertTrue(done is RenderEvent.Complete, "the render of $name did not complete: $events")
        assertTrue(Files.size(target) > 0)
        return target
    }

    @Test fun finalVideoFromCorrectedSettings() {
        val folder = requireSetup(needRawTherapee = true, needAdobe = false)
        val first = UNSTABLE + 1
        val count = FRAMES - UNSTABLE
        val sources = raws(folder).subList(UNSTABLE, FRAMES)
        val hashed = sources.map { it.fileName.toString() }.toSet()
        val snapshotBefore = snapshot(folder, hashed)
        val engine = engine("rawtherapee", temp.resolve("final-probe"))
        val version = versionOf(engine)
        val verification = runBlocking { EngineVerifier(VerificationStore(temp.resolve("verification"))).verify(engine, version, sources.last()) }
        assertEquals(BitDepthVerdict.PASS, verification.bitDepth, verification.bitDepthMessage)
        assertEquals(SettingsVerdict.PASS, verification.settings, verification.settingsMessage)
        val exposure = engine.controls(version).single { it.shared == SharedControl.EXPOSURE }
        val setup = userLayers(exposure.default, first, FRAMES)
        val noise = flicker(count)
        val flickered = jobs(sources, first, setup, exposure.key, noise)
        val result = deflicker(engine, version, flickered).result

        val videos = linkedMapOf(
            "clean" to render(engine, version, jobs(sources, first, setup, exposure.key, null), "clean"),
            "flickered" to render(engine, version, flickered, "flickered"),
            "corrected" to render(engine, version, jobs(sources, first, setup, exposure.key, noise, result.layer), "corrected"),
        )
        val ev = videos.mapValues { (_, v) -> frameMeans(v).map(::evOf) }
        ev.values.forEach { assertEquals(count, it.size) }
        fun roughness(v: List<Double>): Double {
            val smooth = smoothTarget(v.toDoubleArray(), 15)
            return rms(v.indices.map { v[it] - smooth[it] })
        }
        val rough = ev.mapValues { roughness(it.value) }
        val clipped = ev.getValue("clean").count { it > -0.05 }

        header("rawtherapee", version)
        report.appendLine("### Final video (frames $first-$FRAMES, 16-bit TIFFs through FFmpeg to ProRes 422 HQ, 1280 px wide)")
        report.appendLine("bit-depth check ${verification.bitDepth}, settings check ${verification.settings}")
        report.appendLine("measure: EV of each video frame's mean brightness, RMS of its difference from a window-15 smooth curve of the same video")
        for ((name, r) in rough) report.appendLine("- $name video: %.4f EV".format(r))
        report.appendLine("the layer from the previews: passes ${result.passes}, final preview RMS %.4f EV; frames at the top of the range in the clean video: $clipped".format(result.rms ?: Double.NaN))
        assertEquals(snapshotBefore, snapshot(folder, hashed), "the source folder changed")
        report.appendLine("source folder identical before and after")
        flush()

        assertTrue(rough.getValue("corrected") < rough.getValue("flickered") * 0.5, "the finals are not clearly steadier: $rough")
    }

    @Test fun recordMachine() {
        requireSetup(needRawTherapee = false, needAdobe = false)
        report.appendLine("machine: ${machine()}")
        report.appendLine("tools: " + tools.values.sortedBy { it.tool.id }.joinToString("; ") { "${it.tool.id} ${it.version}" })
        flush()
    }

    private companion object {
        const val FRAMES = 100

        /** Frames 1 to this one are bright, and the preview does not respond to exposure steadily (see the response test). */
        const val UNSTABLE = 20
        const val FLICKER = 0.2
        const val SEED = 4397
    }
}
