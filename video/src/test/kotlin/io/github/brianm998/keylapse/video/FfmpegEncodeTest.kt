package io.github.brianm998.keylapse.video

import io.github.brianm998.keylapse.process.JobLog
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.io.TempDir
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

    private val rate = FrameRate(24)
    private val w = 2048
    private val h = 64

    private fun available(): Boolean = listOf("ffmpeg", "ffprobe").all {
        try {
            val p = ProcessBuilder(it, "-version").redirectErrorStream(true).start()
            p.inputStream.readAllBytes()
            p.waitFor() == 0
        } catch (e: Exception) {
            false
        }
    }

    private fun need() = assumeTrue(available(), "ffmpeg and ffprobe are not installed")

    private fun ff(vararg args: String) {
        val p = ProcessBuilder(listOf("ffmpeg", "-hide_banner", "-nostdin", "-v", "error", "-y") + args)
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
        ff("-i", file.toString(), "-vf", "extractplanes=y", "-pix_fmt", "gray10le", "-f", "rawvideo", raw.toString())
        return Files.readAllBytes(raw)
    }

    private fun encoder() = SegmentEncoder("ffmpeg", "ffprobe")

    @Test
    fun `a gradient keeps well over 256 luma levels`() = runBlocking {
        need()
        val seq = makeTiffs("a", 4, "rgb48le")
        val out = dir.resolve("seg.mov")
        val r = log("a").use { encoder().encode(seq, rate, w, h, out, it) }
        val done = assertIs<VideoOutcome.Done>(r)
        assertEquals(4, done.info.decodedFrames)
        assertEquals("yuv422p10le", done.info.pixelFormat)
        val luma = decodeLuma(out)
        val levels = HashSet<Int>()
        for (i in 0 until w) levels += (luma[2 * i].toInt() and 0xff) or ((luma[2 * i + 1].toInt() and 0xff) shl 8)
        assertTrue(levels.size > 256, "levels: ${levels.size}")
        assertEquals(emptyList(), Files.list(dir.resolve(".")).use { s -> s.filter { it.fileName.toString().endsWith(".part") }.toList() })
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
            val j = Joiner("ffmpeg", "ffprobe").join(listOf(Segment(s1, 3), Segment(s2, 3)), rate, w, h, joined, l)
            assertEquals(6, assertIs<VideoOutcome.Done>(j).info.decodedFrames)
            // A wrong total is caught.
            val wrong = Joiner("ffmpeg", "ffprobe").join(listOf(Segment(s1, 3), Segment(s2, 4)), rate, w, h, dir.resolve("wrong.mov"), l)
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
            assertIs<VideoOutcome.Done>(encoder().encode(eight, rate, w, h, dir.resolve("e8b.mov"), l, eightBitFinals = true))
            // 16-bit still passes with the flag; anything else is still refused.
            val sixteen = makeTiffs("e16", 2, "rgb48le")
            assertIs<VideoOutcome.Done>(encoder().encode(sixteen, rate, w, h, dir.resolve("e16.mov"), l, eightBitFinals = true))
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
