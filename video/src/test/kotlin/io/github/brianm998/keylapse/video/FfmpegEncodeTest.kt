package io.github.brianm998.keylapse.video

import io.github.brianm998.keylapse.engine.TiffWriter
import io.github.brianm998.keylapse.process.JobLog
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import kotlin.math.abs
import kotlin.time.measureTime
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Needs ffmpeg and ffprobe on PATH; reported as skipped elsewhere. */
class FfmpegEncodeTest {
    @TempDir
    lateinit var dir: Path

    private val ffmpeg = System.getProperty("keylapse.ffmpeg", "ffmpeg")
    private val ffprobe = System.getProperty("keylapse.ffprobe", "ffprobe")
    private val packaged = System.getProperty("keylapse.ffmpeg") != null
    private val rate = FrameRate(24)
    private val w = 2048
    private val h = 64

    private fun available(): Boolean = listOf(ffmpeg, ffprobe).all {
        try {
            val p = ProcessBuilder(it, "-version").redirectErrorStream(true).start()
            p.inputStream.readAllBytes()
            p.waitFor() == 0
        } catch (e: Exception) {
            false
        }
    }

    private fun need() {
        if (packaged) assertTrue(available(), "Packaged FFmpeg pair unavailable")
        else assumeTrue(available(), "ffmpeg and ffprobe are not installed")
    }

    private fun ff(vararg args: String) {
        val p = ProcessBuilder(listOf(ffmpeg, "-hide_banner", "-nostdin", "-v", "error", "-y") + args)
            .redirectErrorStream(true).start()
        val out = p.inputStream.readAllBytes().decodeToString()
        assertEquals(0, p.waitFor(), out)
    }

    /** [n] TIFFs with a horizontal gradient of w distinct 16-bit levels, in the given pixel format. */
    private fun makeTiffs(sub: String, n: Int, pixFmt: String): ImageSequence {
        val d = Files.createDirectories(dir.resolve(sub))
        ff(
            "-f", "lavfi", "-i", "color=c=black:s=${w}x$h:r=24,format=gray16le,geq=lum='X*32'",
            "-frames:v", "$n", "-pix_fmt", pixFmt, "-c:v", "tiff", d.resolve("f%03d.tif").toString(),
        )
        return ImageSequence(d, "f%03d.tif", 1, n)
    }

    private fun log(name: String) = JobLog(dir.resolve("$name.log"))

    private fun decodeLuma(file: Path): ByteArray {
        val raw = dir.resolve(file.fileName.toString() + ".y")
        ff("-i", file.toString(), "-vf", "extractplanes=y", "-f", "rawvideo", raw.toString())
        return Files.readAllBytes(raw)
    }

    private fun row(file: Path): List<Int> {
        val luma = decodeLuma(file)
        return (0 until w).map { i ->
            (luma[2 * i].toInt() and 0xff) or ((luma[2 * i + 1].toInt() and 0xff) shl 8)
        }
    }

    private fun levels(file: Path) = row(file).toSet().size

    private fun encoder() = SegmentEncoder(ffmpeg, ffprobe)

    @Test
    fun `a gradient keeps well over 256 luma levels`() = runBlocking {
        need()
        val seq = makeTiffs("a", 4, "rgb48le")
        val out = dir.resolve("seg.mov")
        val r = log("a").use { encoder().encode(seq, rate, w, h, out, it) }
        val done = assertIs<VideoOutcome.Done>(r)
        assertEquals(4, done.info.decodedFrames)
        assertEquals("yuv422p10le", done.info.pixelFormat)
        val hq = levels(out)
        assertTrue(hq > 320, "levels: $hq")
        val master = dir.resolve("master.mov")
        val encoder4444 = SegmentEncoder(ffmpeg, ffprobe, VideoProfile.PRORES_4444)
        log("4444").use { assertIs<VideoOutcome.Done>(encoder4444.encode(seq, rate, w, h, master, it)) }
        assertTrue(levels(master) > hq)
        assertEquals(emptyList(), Files.list(dir.resolve(".")).use { s -> s.filter { it.fileName.toString().endsWith(".part") }.toList() })
    }

    @Test
    fun `HEVC from an odd 4444 master keeps more than 8 bits and the QuickTime tag`() = runBlocking {
        need()
        val hevc = HevcEncoder(ffmpeg, ffprobe)
        val reason = hevc.unavailableReason()
        if (packaged) assertEquals(null, reason)
        else assumeTrue(reason == null, "Needs 10-bit libx265")
        val seq = makeTiffs("gradient", 4, "rgb48le")
        val master = dir.resolve("master.mov")
        val output = dir.resolve("share.mov")
        log("share").use { log ->
            val encoder = SegmentEncoder(ffmpeg, ffprobe, VideoProfile.PRORES_4444)
            assertIs<VideoOutcome.Done>(encoder.encode(seq, rate, w + 1, h + 1, master, log))
            val expected = ExportSettings(VideoProfile.HEVC).output(w + 1, h + 1, rate, 4)
            val result = assertIs<VideoOutcome.Done>(hevc.encode(master, expected, output, log))
            assertEquals("hvc1", result.info.codecTag)
            assertTrue(levels(output) > 320)
        }
    }

    @Test
    fun `encode and transcode report rising frame counts that end at the total and keep the log free of progress`() = runBlocking {
        need()
        val hevc = HevcEncoder(ffmpeg, ffprobe)
        val reason = hevc.unavailableReason()
        if (packaged) assertEquals(null, reason)
        else assumeTrue(reason == null, "Needs 10-bit libx265")
        val seq = makeTiffs("counted", 12, "rgb48le")
        val master = dir.resolve("counted-master.mov")
        val output = dir.resolve("counted-share.mov")
        val encoded = java.util.Collections.synchronizedList(mutableListOf<Int>())
        val compressed = java.util.Collections.synchronizedList(mutableListOf<Int>())
        log("counted").use { log ->
            val encoder = SegmentEncoder(ffmpeg, ffprobe, VideoProfile.PRORES_4444)
            assertIs<VideoOutcome.Done>(encoder.encode(seq, rate, w, h, master, log, onFrames = { encoded += it }))
            val expected = ExportSettings(VideoProfile.HEVC).output(w, h, rate, 12)
            assertIs<VideoOutcome.Done>(hevc.encode(master, expected, output, log) { compressed += it })
        }
        for (counts in listOf(encoded, compressed)) {
            assertTrue(counts.isNotEmpty())
            assertEquals(counts.sorted(), counts.toList(), "counts never go down")
            assertEquals(12, counts.last())
            assertTrue(counts.all { it in 0..12 })
        }
        val logged = Files.readAllLines(dir.resolve("counted.log"))
        assertTrue(logged.none { it.startsWith("out| frame=") || it.startsWith("out| progress=") }, "progress lines leaked into the log")
    }

    /** Diagnostic only. An unavailable hardware session must never enable an export option. */
    @Test
    @EnabledOnOs(OS.MAC)
    fun `compare VideoToolbox with software on a gradient`() = runBlocking {
        need()
        val seq = makeTiffs("comparison", 24, "rgb48le")
        val master = dir.resolve("prores-4444.mov")
        val prober = Prober(ffprobe)
        val unavailable = mutableListOf<String>()
        for (profile in VideoProfile.exports) {
            val hevc = profile == VideoProfile.HEVC
            if (hevc && HevcEncoder(ffmpeg, ffprobe).unavailableReason() != null) {
                unavailable += "libx265"
                continue
            }
            val input = if (hevc) listOf("-i", master.toString()) else
                listOf("-framerate", rate.text, "-start_number", "1", "-i", seq.directory.resolve(seq.pattern).toString())
            val hardware = when (profile) {
                VideoProfile.PRORES_422_HQ -> profile.copy(pixelFormat = "p210le")
                VideoProfile.PRORES_4444 -> profile.copy(pixelFormat = "p416le")
                else -> profile.copy(pixelFormat = "p010le")
            }
            val options = if (hevc) listOf("-profile:v", "main10", "-b:v", "8M", "-tag:v", "hvc1")
                else profile.codecArgs.drop(2)
            val candidate = hardware.copy(
                id = "vt-${profile.id}",
                codecArgs = listOf("-c:v", "${profile.codecName}_videotoolbox", "-allow_sw", "0") + options,
            )
            var reference = emptyList<Int>()
            for (codec in listOf(profile, candidate)) {
                val file = dir.resolve("${codec.id}.mov")
                val args = input + listOf("-vf", FfmpegCommand.filter(codec, w, h)) + codec.codecArgs +
                    listOf("-color_primaries", "bt709", "-color_trc", "bt709", "-colorspace", "bt709", "-color_range", "tv", file.toString())
                val elapsed = try {
                    measureTime { ff(*args.toTypedArray()) }
                } catch (e: AssertionError) {
                    if (codec == profile) throw e
                    unavailable += "${codec.id} ${e.message?.lineSequence()?.firstOrNull()}"
                    continue
                }
                val info = log(codec.id).use { prober.probe(file, true, it) }
                val errors = info?.let { ProbeParser.mismatches(it, ExpectedVideo(profile, w, h, rate, seq.count)) }
                if (errors == null || errors.isNotEmpty()) {
                    if (codec == profile) error("Bad reference $info")
                    unavailable += "${codec.id} failed $info"
                    continue
                }
                val samples = row(file)
                if (codec == profile) reference = samples
                val mae = samples.zip(reference) { a, b -> abs(a - b) }.average()
                println("${codec.id} $elapsed ${samples.toSet().size} levels, MAE $mae, $info")
            }
        }
        assumeTrue(unavailable.isEmpty(), unavailable.joinToString())
    }

    @Test
    fun `joined segments equal a single encode`() = runBlocking {
        need()
        val seq = makeTiffs("b", 6, "rgb48le")
        val single = dir.resolve("single.mov")
        val s1 = dir.resolve("s1.mov")
        val s2 = dir.resolve("s2.mov")
        val joined = dir.resolve("joined.mov")
        log("b").use { l ->
            assertIs<VideoOutcome.Done>(encoder().encode(seq, rate, w, h, single, l))
            assertIs<VideoOutcome.Done>(encoder().encode(seq.copy(count = 3), rate, w, h, s1, l))
            assertIs<VideoOutcome.Done>(encoder().encode(seq.copy(startNumber = 4, count = 3), rate, w, h, s2, l))
            val j = Joiner(ffmpeg, ffprobe).join(listOf(Segment(s1, 3), Segment(s2, 3)), rate, w, h, joined, l)
            assertEquals(6, assertIs<VideoOutcome.Done>(j).info.decodedFrames)
            // A wrong total is caught.
            val wrong = Joiner(ffmpeg, ffprobe).join(listOf(Segment(s1, 3), Segment(s2, 4)), rate, w, h, dir.resolve("wrong.mov"), l)
            assertIs<VideoOutcome.Failed>(wrong)
            assertTrue(!Files.exists(dir.resolve("wrong.mov")))
        }
        assertTrue(decodeLuma(single).contentEquals(decodeLuma(joined)))
    }

    @Test
    fun `8-bit TIFFs are accepted only when the engine declares 8-bit finals`() = runBlocking {
        need()
        val eight = makeTiffs("e8", 2, "rgb24")
        log("e8").use { l ->
            assertIs<VideoOutcome.Failed>(encoder().encode(eight, rate, w, h, dir.resolve("e8a.mov"), l))
            assertIs<VideoOutcome.Done>(encoder().encode(eight, rate, w, h, dir.resolve("e8b.mov"), l, sourceFormats = SourceFormats.TIFF8))
            // 16-bit still passes with the flag; anything else is still refused.
            val sixteen = makeTiffs("e16", 2, "rgb48le")
            assertIs<VideoOutcome.Done>(encoder().encode(sixteen, rate, w, h, dir.resolve("e16.mov"), l, sourceFormats = SourceFormats.TIFF8))
        }
    }

    @Test
    fun `known colours from a JPEG and from a 16-bit TIFF encode to the same colours`() = runBlocking {
        need()
        val cw = 128
        val ch = 32
        val colours = listOf(
            intArrayOf(255, 255, 255), intArrayOf(0, 0, 0), intArrayOf(128, 128, 128), intArrayOf(255, 0, 0),
            intArrayOf(0, 255, 0), intArrayOf(0, 0, 255), intArrayOf(200, 120, 90), intArrayOf(30, 60, 200),
        )
        val patch = cw / colours.size
        val tiffDir = Files.createDirectories(dir.resolve("colour16"))
        val jpgDir = Files.createDirectories(dir.resolve("colourJpg"))
        val samples = IntArray(cw * ch * 3) { i -> colours[(i / 3) % cw / patch][i % 3] * 257 }
        TiffWriter.write16(tiffDir.resolve("f000.tif"), cw, ch, 3, samples)
        val image = java.awt.image.BufferedImage(cw, ch, java.awt.image.BufferedImage.TYPE_INT_RGB)
        for (y in 0 until ch) for (x in 0 until cw) {
            val c = colours[x / patch]
            image.setRGB(x, y, (c[0] shl 16) or (c[1] shl 8) or c[2])
        }
        val writer = javax.imageio.ImageIO.getImageWritersByFormatName("jpg").next()
        val param = writer.defaultWriteParam.apply {
            compressionMode = javax.imageio.ImageWriteParam.MODE_EXPLICIT
            compressionQuality = 0.98f
        }
        javax.imageio.ImageIO.createImageOutputStream(jpgDir.resolve("f000.jpg").toFile()).use {
            writer.output = it
            writer.write(null, javax.imageio.IIOImage(image, null, null), param)
        }
        writer.dispose()

        fun decode(images: ImageSequence, formats: Set<String>, name: String): ByteArray = runBlocking {
            val out = dir.resolve("$name.mov")
            log(name).use { assertIs<VideoOutcome.Done>(encoder().encode(images, rate, cw, ch, out, it, sourceFormats = formats)) }
            val raw = dir.resolve("$name.rgb")
            ff("-i", out.toString(), "-vf", "scale=in_color_matrix=bt709:in_range=tv:out_range=pc,format=rgb24", "-f", "rawvideo", raw.toString())
            Files.readAllBytes(raw)
        }
        val fromTiff = decode(ImageSequence(tiffDir, "f%03d.tif", 0, 1), SourceFormats.TIFF16, "c16")
        val fromJpeg = decode(ImageSequence(jpgDir, "f%03d.jpg", 0, 1), SourceFormats.JPEG, "cjpg")
        for ((i, c) in colours.withIndex()) {
            val at = ((ch / 2) * cw + i * patch + patch / 2) * 3
            for (k in 0..2) {
                val a = fromTiff[at + k].toInt() and 0xff
                val b = fromJpeg[at + k].toInt() and 0xff
                assertTrue(abs(a - c[k]) <= 3, "TIFF colour $i channel $k: $a, expected ${c[k]}")
                assertTrue(abs(a - b) <= 6, "colour $i channel $k: TIFF $a, JPEG $b")
            }
        }
    }

    @Test
    fun `source formats of another photo format are refused`() = runBlocking {
        need()
        val sixteen = makeTiffs("wrong16", 1, "rgb48le")
        log("wrong").use { l ->
            assertIs<VideoOutcome.Failed>(encoder().encode(sixteen, rate, w, h, dir.resolve("w1.mov"), l, sourceFormats = SourceFormats.JPEG))
            assertIs<VideoOutcome.Failed>(encoder().encode(sixteen, rate, w, h, dir.resolve("w2.mov"), l, sourceFormats = SourceFormats.TIFF8))
        }
    }

    /** [n] real TIFFs written by TiffWriter in the given byte order, with the same samples either way. */
    private fun writeTiffs(sub: String, n: Int, bigEndian: Boolean): ImageSequence {
        val d = Files.createDirectories(dir.resolve(sub))
        val samples = IntArray(w * h * 3) { i ->
            val x = (i / 3) % w
            when (i % 3) {
                0 -> x * 32
                1 -> (x * 17) % 65536
                else -> 65535 - x * 32
            }
        }
        for (i in 1..n) TiffWriter.write16(d.resolve("f%03d.tif".format(i)), w, h, 3, samples, bigEndian)
        return ImageSequence(d, "f%03d.tif", 1, n)
    }

    private fun decodeAll(file: Path): ByteArray {
        val raw = dir.resolve(file.fileName.toString() + ".raw")
        ff("-i", file.toString(), "-f", "rawvideo", raw.toString())
        return Files.readAllBytes(raw)
    }

    @Test
    fun `big-endian 16-bit TIFFs encode to the same frames as little-endian ones`() = runBlocking {
        need()
        val little = writeTiffs("le", 2, bigEndian = false)
        val big = writeTiffs("be", 2, bigEndian = true)
        val prober = Prober(ffprobe)
        log("probe").use {
            assertEquals("rgb48le", prober.probe(little.first, false, it)?.pixelFormat)
            assertEquals("rgb48be", prober.probe(big.first, false, it)?.pixelFormat)
        }
        for (profile in listOf(VideoProfile.PRORES_422_HQ, VideoProfile.PRORES_4444)) {
            val encoder = SegmentEncoder(ffmpeg, ffprobe, profile)
            val a = dir.resolve("${profile.id}-le.mov")
            val b = dir.resolve("${profile.id}-be.mov")
            log(profile.id).use { l ->
                assertIs<VideoOutcome.Done>(encoder.encode(little, rate, w, h, a, l))
                assertIs<VideoOutcome.Done>(encoder.encode(big, rate, w, h, b, l))
            }
            assertTrue(decodeAll(a).contentEquals(decodeAll(b)), "${profile.id} frames differ")
        }
    }

    @Test
    fun `8-bit TIFFs are refused by name and an existing file is kept`() = runBlocking {
        need()
        val eight = makeTiffs("c", 2, "rgb24")
        val out = dir.resolve("o.mov")
        log("c").use { l ->
            val r = assertIs<VideoOutcome.Failed>(encoder().encode(eight, rate, w, h, out, l))
            assertTrue("rgb24" in r.reason && "rgb48le" in r.reason, r.reason)
            assertTrue(!Files.exists(out))
            val good = makeTiffs("d", 2, "rgb48le")
            Files.writeString(out, "keep")
            assertIs<VideoOutcome.Failed>(encoder().encode(good, rate, w, h, out, l))
            assertEquals("keep", Files.readString(out))
            assertIs<VideoOutcome.Done>(encoder().encode(good, rate, w, h, out, l, overwrite = true))
        }
    }
}
