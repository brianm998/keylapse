package io.github.brianm998.keylapse.cli

import io.github.brianm998.keylapse.core.SettingValue
import io.github.brianm998.keylapse.engine.Detection
import io.github.brianm998.keylapse.engine.FrameJob
import io.github.brianm998.keylapse.engine.FrameResult
import io.github.brianm998.keylapse.engine.SharedControl
import io.github.brianm998.keylapse.platform.Platform
import io.github.brianm998.keylapse.platform.Tool
import io.github.brianm998.keylapse.platform.ToolDiscovery
import io.github.brianm998.keylapse.platform.ToolResult
import io.github.brianm998.keylapse.verify.BitDepthCheck
import io.github.brianm998.keylapse.verify.BitDepthVerdict
import io.github.brianm998.keylapse.verify.EngineVerifier
import io.github.brianm998.keylapse.verify.SettingsVerdict
import io.github.brianm998.keylapse.verify.VerificationStore
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assumptions.assumeTrue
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
import kotlin.io.path.name
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Milestone 1 acceptance: the README render of frames 1 to 100 of a real sequence, with the real RawTherapee,
 * ExifTool and FFmpeg. Opt-in: every test is skipped unless `KEYLAPSE_TEST_SEQUENCE` names a folder with at
 * least [FRAMES] raw files and the three tools are installed. Nothing is written to that folder; output and
 * working files go to temporary folders. The look is judged by the owner in QuickTime Player afterwards (D7).
 *
 * The run also writes `build/real-sequence-report.txt` (versions, machine, time, disk use, measurements) for
 * docs/results/milestone-1.md. It contains no path of the source folder and no photo metadata.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RealSequenceTest {
    @TempDir lateinit var temp: Path

    private val source: Path? = System.getenv("KEYLAPSE_TEST_SEQUENCE")?.takeIf { it.isNotBlank() }?.let { Path.of(it) }
    private val tools: Map<Tool, ToolResult.Found> by lazy {
        val platform = Platform.current()
        ToolDiscovery(platform.os, platform.tools).findAll(pathVariable = System.getenv("PATH"))
            .filterIsInstance<ToolResult.Found>().associateBy { it.tool }
    }
    private val report = StringBuilder()

    private fun requireSetup(): Path {
        val folder = source
        assumeTrue(folder != null && Files.isDirectory(folder), "KEYLAPSE_TEST_SEQUENCE is not set to a folder")
        assumeTrue(raws(folder!!).size >= FRAMES, "the sequence has fewer than $FRAMES raw files")
        for (t in listOf(Tool.RAWTHERAPEE, Tool.EXIFTOOL, Tool.FFMPEG, Tool.FFPROBE)) {
            assumeTrue(t in tools, "${t.id} is not installed")
        }
        return folder
    }

    /** Raw files directly in the folder, in file-name order (the same as capture order for a camera's numbering). */
    private fun raws(folder: Path): List<Path> = Files.list(folder).use { s ->
        s.filter { it.isRegularFile() && it.extension.equals("arw", ignoreCase = true) }.sorted().toList()
    }

    private fun wiring(): Wiring {
        val real = realWiring()
        return Wiring(real.engineFor, real.encoder, real.metadata, temp.resolve("verification"), temp.resolve("work"))
    }

    private fun run(vararg command: String, timeoutMinutes: Long = 10): String {
        val log = Files.createTempFile(temp, "cmd", ".log")
        val p = ProcessBuilder(command.toList()).redirectErrorStream(true).redirectOutput(log.toFile()).start()
        assertTrue(p.waitFor(timeoutMinutes, TimeUnit.MINUTES), "timed out: ${command.first()}")
        val text = Files.readString(log, Charsets.ISO_8859_1)
        assertEquals(0, p.exitValue(), "${command.first()} failed: ${text.takeLast(2000)}")
        return text
    }

    private fun probe(file: Path, countFrames: Boolean = false): Map<String, String> {
        val args = mutableListOf(tools.getValue(Tool.FFPROBE).path.toString(), "-v", "error", "-select_streams", "v:0")
        if (countFrames) args += "-count_frames"
        args += listOf(
            "-show_entries",
            "stream=codec_name,codec_tag_string,pix_fmt,width,height,r_frame_rate,avg_frame_rate,nb_read_frames," +
                "color_primaries,color_transfer,color_space,color_range",
            "-of", "default=nw=1", file.toString(),
        )
        return run(*args.toTypedArray()).lines().filter { '=' in it }.associate { it.substringBefore('=') to it.substringAfter('=').trim() }
    }

    /** Names, sizes, modification times and SHA-256 checksums of everything under [folder]. */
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

    private fun treeSize(folder: Path): Long = try {
        Files.walk(folder).use { s -> s.filter { Files.isRegularFile(it) }.mapToLong { runCatching { Files.size(it) }.getOrDefault(0) }.sum() }
    } catch (_: Exception) { 0L }

    private fun machine(): String {
        val cpu = if (System.getProperty("os.name").startsWith("Mac")) {
            runCatching { run("/usr/sbin/sysctl", "-n", "machdep.cpu.brand_string").trim() }.getOrDefault("unknown")
        } else "n/a"
        return "${System.getProperty("os.name")} ${System.getProperty("os.version")} ${System.getProperty("os.arch")}, " +
            "$cpu, ${Runtime.getRuntime().availableProcessors()} cores, ${Runtime.getRuntime().maxMemory() shr 20} MiB JVM heap limit, " +
            "JDK ${System.getProperty("java.version")}"
    }

    /** Mean red, green and blue (0 to 1, as encoded) of every frame of [video], from FFmpeg. */
    private fun frameMeans(video: Path): List<DoubleArray> {
        val raw = temp.resolve("means.rgb")
        run(
            tools.getValue(Tool.FFMPEG).path.toString(), "-v", "error", "-i", video.toString(),
            "-vf", "scale=1:1:flags=area+accurate_rnd+full_chroma_int:in_color_matrix=bt709:in_range=tv:out_range=pc,format=rgb48le",
            "-f", "rawvideo", "-y", raw.toString(),
        )
        val b = ByteBuffer.wrap(Files.readAllBytes(raw)).order(ByteOrder.LITTLE_ENDIAN)
        val frames = b.remaining() / 6
        return List(frames) { DoubleArray(3) { (b.short.toInt() and 0xFFFF) / 65535.0 } }
    }

    private fun summary(values: List<Double>, block: Int): String {
        val blocks = values.chunked(block).map { it.average() }
        return "means of consecutive blocks of $block frames: " + blocks.joinToString(" ") { "%.4f".format(it) }
    }

    /** The messages on one line, with the folders of this run replaced, so no path of this machine is recorded. */
    private fun scrub(lines: List<String>, folder: Path, video: Path): String {
        var text = lines.joinToString(" | ")
        for ((path, name) in listOf(folder to "<source>", temp to "<temp>", video.parent to "<temp>").sortedByDescending { it.first.toString().length }) {
            for (p in setOf(runCatching { path.toRealPath().toString() }.getOrDefault(""), path.toString()).sortedByDescending { it.length }) {
                if (p.isNotEmpty()) text = text.replace(p, name)
            }
        }
        return text
    }

    private fun flush() {
        val target = Path.of("build", "real-sequence-report.txt")
        Files.createDirectories(target.parent)
        Files.writeString(target, report.toString())
    }

    private fun render(folder: Path, frames: String?, keyframes: List<String>, video: Path, out: MutableList<String>, err: MutableList<String>): Int =
        runBlocking {
            RenderRunner(::wiring, { out += it }, { err += it }).run(RenderRequest.parse(folder.toString(), video.toString(), frames, "24", keyframes, null))
        }

    @Test
    fun framesOneTo100RenderToTheDocumentedVideo() {
        val folder = requireSetup()
        val before = snapshot(folder)
        val video = temp.resolve("keylapse-test.mov")
        val out = ArrayList<String>()
        val err = ArrayList<String>()

        var peak = 0L
        val poller = Thread {
            try {
                while (true) { peak = maxOf(peak, treeSize(temp.resolve("work")) + treeSize(temp.resolve("keylapse-test.mov.parts"))); Thread.sleep(1000) }
            } catch (_: InterruptedException) { }
        }.apply { isDaemon = true; start() }

        val started = System.nanoTime()
        val code = render(folder, "1-$FRAMES", listOf("1:exposure=0,temperature=5200", "$FRAMES:exposure=1,temperature=4200"), video, out, err)
        val seconds = (System.nanoTime() - started) / 1e9
        poller.interrupt()
        assertEquals(0, code, "render failed:\n${out.joinToString("\n")}\n${err.joinToString("\n")}")
        assertTrue(err.none { it.startsWith("Warning") || it.startsWith("Error") }, err.joinToString("\n"))

        // ffprobe, counting the frames that are really decoded.
        val info = probe(video, countFrames = true)
        assertEquals("prores", info["codec_name"])
        assertEquals("apch", info["codec_tag_string"], "ProRes 422 HQ")
        assertEquals("yuv422p10le", info["pix_fmt"])
        assertEquals("24/1", info["r_frame_rate"])
        assertEquals("24/1", info["avg_frame_rate"])
        assertEquals(FRAMES.toString(), info["nb_read_frames"])
        assertEquals("bt709", info["color_primaries"])
        assertEquals("bt709", info["color_transfer"])
        assertEquals("bt709", info["color_space"])

        // Measured, not asserted: the first frames of the FX3 sequence are clipped white by the sensor (daylight,
        // 30 s, ISO 100) and the scene darkens as the sun sets, so the direction of the edit is judged against an
        // unedited render of frames that are not clipped (requestedDirectionShowsAgainstAnUneditedRender).
        val means = frameMeans(video)
        assertEquals(FRAMES, means.size)
        val luma = means.map { luma(it) }
        val blueOverRed = means.map { it[2] / it[0] }

        // The source folder is untouched.
        assertEquals(before, snapshot(folder), "the source folder changed")

        report.appendLine("## Render of frames 1 to $FRAMES")
        report.appendLine("machine: ${machine()}")
        report.appendLine("tools: " + tools.values.sortedBy { it.tool.id }.joinToString("; ") { "${it.tool.id} ${it.version} ${it.architectures}" })
        report.appendLine("wall time: %.0f s (%.2f s per frame), including the first-use engine check".format(seconds, seconds / FRAMES))
        report.appendLine("video: ${Files.size(video)} bytes; peak working files: $peak bytes")
        report.appendLine("ffprobe: $info")
        report.appendLine("source folder: ${before.size} entries identical before and after (names, sizes, modification times, SHA-256)")
        report.appendLine("brightness (luma 0..1): " + summary(luma, 10))
        report.appendLine("blue over red: " + summary(blueOverRed, 10))
        report.appendLine("log: " + scrub(out.drop(1), folder, video))
        flush()
    }

    private fun luma(rgb: DoubleArray) = 0.2126 * rgb[0] + 0.7152 * rgb[1] + 0.0722 * rgb[2]

    /** Rises overall and block by block; flicker already in the photos is allowed for with a small slack. */
    private fun assertSteadyRise(values: List<Double>, what: String, block: Int) {
        val blocks = values.chunked(block).map { it.average() }
        val total = blocks.last() - blocks.first()
        assertTrue(total > 0, "$what does not rise: ${summary(values, block)}")
        for (i in 1 until blocks.size) {
            assertTrue(blocks[i] - blocks[i - 1] > -0.1 * total, "$what falls between blocks ${i - 1} and $i: ${summary(values, block)}")
        }
        // Correlation with the frame number: a steady ramp is close to a straight line.
        val n = values.size
        val mx = (n - 1) / 2.0
        val my = values.average()
        val cov = values.indices.sumOf { (it - mx) * (values[it] - my) }
        val r = cov / Math.sqrt(values.indices.sumOf { (it - mx) * (it - mx) } * values.sumOf { (it - my) * (it - my) })
        assertTrue(r > 0.9, "$what follows the frame number with r=%.3f only: ${summary(values, block)}".format(r))
    }

    /**
     * Frames 121 to 148 are the frames at constant ISO 100 that are neither clipped white nor dark. The same frames are rendered twice, with the
     * README ramp and with the first keyframe held; dividing the two removes the scene's own change (the light fades
     * and flickers), so what is left is the edit, and it must grow steadily from nothing.
     */
    @Test
    fun requestedDirectionShowsAgainstAnUneditedRender() {
        val folder = requireSetup()
        val before = snapshot(folder)
        val range = "121-148"
        val count = 28
        val edited = temp.resolve("edited.mov")
        val plain = temp.resolve("unedited.mov")
        val out = ArrayList<String>()
        val err = ArrayList<String>()
        assertEquals(0, render(folder, range, listOf("121:exposure=0,temperature=5200", "148:exposure=1,temperature=4200"), edited, out, err), (out + err).joinToString("\n"))
        assertEquals(0, render(folder, range, listOf("121:exposure=0,temperature=5200"), plain, out, err), (out + err).joinToString("\n"))
        val e = frameMeans(edited)
        val u = frameMeans(plain)
        assertEquals(count, e.size)
        assertEquals(count, u.size)
        assertTrue(u.all { luma(it) < 0.7 }, "the unedited frames are too bright to show a brightening")
        val brightness = e.indices.map { luma(e[it]) / luma(u[it]) }
        val coolness = e.indices.map { (e[it][2] / e[it][0]) / (u[it][2] / u[it][0]) }
        assertSteadyRise(brightness, "brightness against the unedited render", 7)
        assertSteadyRise(coolness, "blue over red against the unedited render (cooler)", 7)
        assertTrue(brightness.take(2).average() < 1.08, "the first frames should be unchanged: ${summary(brightness, 7)}")
        assertTrue(brightness.takeLast(4).average() > 1.2, "+1 EV at the end should be clearly brighter: ${summary(brightness, 7)}")
        assertTrue(coolness.takeLast(4).average() > 1.1, "5200 K to 4200 K should be clearly bluer: ${summary(coolness, 7)}")
        assertEquals(before, snapshot(folder), "the source folder changed")
        report.appendLine("## Direction of the edit, frames 121 to 148 against an unedited render")
        report.appendLine("brightness ratio edited/unedited: " + summary(brightness, 7))
        report.appendLine("blue-over-red ratio edited/unedited: " + summary(coolness, 7))
        flush()
    }

    @Test
    fun realFinalsPassTheBitDepthAndSettingsChecksAndFfmpegReadsThemAs16Bit() {
        val folder = requireSetup()
        val sample = raws(folder)[UNCLIPPED]
        val engine = wiring().engineFor(temp.resolve("finals"))
        runBlocking {
            val version = (engine.detect() as Detection.Installed).version
            val record = EngineVerifier(VerificationStore(temp.resolve("verification-only"))).verify(engine, version, sample)
            assertEquals(BitDepthVerdict.PASS, record.bitDepth, record.bitDepthMessage)
            assertEquals(SettingsVerdict.PASS, record.settings, record.settingsMessage)

            val controls = engine.controls(version)
            val key = { s: SharedControl -> controls.first { it.shared == s }.key }
            val job = FrameJob(
                sample, 1,
                mapOf(key(SharedControl.EXPOSURE) to SettingValue.Numeric(0.5), key(SharedControl.TEMPERATURE) to SettingValue.Numeric(5200.0)),
            )
            val ok = engine.renderFinals(listOf(job)).toList().single() as? FrameResult.Ok
                ?: error("the final did not render")
            val bits = BitDepthCheck.check(ok.file)
            assertEquals(BitDepthVerdict.PASS, bits.verdict, bits.message)
            val info = probe(ok.file)
            assertEquals("rgb48le", info["pix_fmt"], "FFmpeg reads the final as ${info["pix_fmt"]}")
            report.appendLine("## Finals")
            report.appendLine("bit-depth check: ${record.bitDepth} (${record.bitDepthMessage})")
            report.appendLine("settings check: ${record.settings} (${record.settingsMessage})")
            report.appendLine("final TIFF: ${info["width"]}x${info["height"]} ${info["pix_fmt"]}, ${Files.size(ok.file)} bytes")
            flush()
        }
    }

    @Test
    fun aDamagedCopyOfARawIsReportedByNameWhileTheRestRender() {
        val folder = requireSetup()
        val copies = temp.resolve("damaged-sequence")
        Files.createDirectories(copies)
        val chosen = raws(folder).drop(UNCLIPPED).take(5)
        for (raw in chosen) Files.copy(raw, copies.resolve(raw.name))
        val damaged = copies.resolve(chosen[2].name)
        // Keep the header, lose the picture data.
        Files.newByteChannel(damaged, java.nio.file.StandardOpenOption.WRITE).use { it.truncate(64 * 1024L) }
        val before = snapshot(folder)

        val video = temp.resolve("damaged.mov")
        val out = ArrayList<String>()
        val err = ArrayList<String>()
        val code = runBlocking {
            RenderRunner(::wiring, { out += it }, { err += it }).run(
                RenderRequest.parse(copies.toString(), video.toString(), null, "24", listOf("1:exposure=0,temperature=5200"), null),
            )
        }
        val text = (out + err).joinToString("\n")
        assertEquals(EXIT_INCOMPLETE, code, text)
        assertTrue(err.any { damaged.name in it }, "the damaged file is not named:\n$text")
        for (good in chosen.filter { it.name != damaged.name }) {
            assertTrue(err.none { good.name in it }, "${good.name} is reported although it is intact:\n$text")
        }
        assertEquals(before, snapshot(folder), "the source folder changed")
        report.appendLine("## Damaged copy")
        report.appendLine("exit code $code; messages: " + scrub((out + err).drop(1), copies, video))
        report.appendLine("video written: ${Files.exists(video)}")
        flush()
    }

    private companion object {
        const val FRAMES = 100

        /** Index of a frame that is not clipped white, unlike the first ninety or so of the FX3 sequence. */
        const val UNCLIPPED = 120
    }
}
