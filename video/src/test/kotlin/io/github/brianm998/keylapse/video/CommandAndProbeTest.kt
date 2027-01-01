package io.github.brianm998.keylapse.video

import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class CommandAndProbeTest {
    private val images = ImageSequence(Path.of("frames"), "f%03d.tif", 0, 25)

    @Test
    fun `segment command follows the guide`() {
        val c = FfmpegCommand.encodeSegment("ffmpeg", images, FrameRate(24), 1920, 1080, VideoProfile.PRORES_422_HQ, Path.of("out.part"))
        assertEquals("ffmpeg", c[0])
        assertEquals("24", c[c.indexOf("-framerate") + 1])
        assertEquals("25", c[c.indexOf("-frames:v") + 1])
        assertEquals(Path.of("frames").resolve("f%03d.tif").toString(), c[c.indexOf("-i") + 1])
        val vf = c[c.indexOf("-vf") + 1]
        assertTrue(vf.startsWith("scale=1920:1080:out_color_matrix=bt709:out_range=tv"), vf)
        assertTrue(",format=yuv422p10le,setparams=color_primaries=bt709:color_trc=bt709:colorspace=bt709:range=tv" in vf, vf)
        assertEquals("prores_ks", c[c.indexOf("-c:v") + 1])
        assertEquals("3", c[c.indexOf("-profile:v") + 1])
        for (flag in listOf("-color_primaries", "-color_trc", "-colorspace")) assertEquals("bt709", c[c.indexOf(flag) + 1])
        assertEquals("tv", c[c.indexOf("-color_range") + 1])
        assertEquals("out.part", c.last())
    }

    @Test
    fun `encodes report progress on stdout and the join does not`() {
        val segment = FfmpegCommand.encodeSegment("ffmpeg", images, FrameRate(24), 1920, 1080, VideoProfile.PRORES_422_HQ, Path.of("out.part"))
        val hevc = FfmpegCommand.hevc(
            "ffmpeg", Path.of("master.mov"), ExportSettings(VideoProfile.HEVC, 1920).output(3840, 2160, FrameRate(24), 6), Path.of("out.mov"),
        )
        for (c in listOf(segment, hevc)) {
            assertEquals("pipe:1", c[c.indexOf("-progress") + 1])
            assertTrue("-nostats" in c)
            assertEquals("error", c[c.indexOf("-v") + 1])
            assertTrue(c.indexOf("-progress") < c.indexOf("-i"))
        }
        val join = FfmpegCommand.joinSegments("ffmpeg", Path.of("list.txt"), Path.of("out.mov"))
        assertTrue("-progress" !in join && "-nostats" !in join)
    }

    @Test
    fun `progress lines are taken, counted and never trusted`() {
        val counts = mutableListOf<Int>()
        fun take(line: String) = FfmpegJob.consumeProgress(line, counts::add)
        for (line in listOf("frame=1", "fps=24.0", "stream_0_0_q=-0.0", "bitrate=N/A", "out_time_us=41666", "speed=1.5x", "progress=continue")) {
            assertTrue(take(line), line)
        }
        assertEquals(listOf(1), counts)
        // Malformed values are still progress lines, but give no count.
        for (line in listOf("frame=", "frame=abc", "frame=-3", "frame=1.5", "frame=99999999999")) assertTrue(take(line), line)
        assertEquals(listOf(1), counts)
        // Repeated and missing counts are harmless: the callback just sees what was printed.
        assertTrue(take("frame=1"))
        assertEquals(listOf(1, 1), counts)
        // Anything else, errors included, is left for the log.
        for (line in listOf("", "=", "Error while decoding stream #0:0", "frames=5", "[error] frame=5 lost", "no equals")) {
            assertTrue(!take(line), line)
        }
        assertEquals(listOf(1, 1), counts)
        // A callback that throws changes nothing.
        assertTrue(FfmpegJob.consumeProgress("frame=7") { error("boom") })
    }

    @Test
    fun `only Main10 capable x265 is available and HEVC cannot be joined`() {
        assertTrue(!HevcEncoder.supportsMain10(listOf("out| Codec 'libx265' is not recognized")))
        assertTrue(!HevcEncoder.supportsMain10(listOf("out| Supported pixel formats: yuv420p")))
        assertTrue(HevcEncoder.supportsMain10(listOf("out| Supported pixel formats: yuv420p yuv420p10le")))
        assertFailsWith<IllegalArgumentException> { Joiner("ffmpeg", "ffprobe", VideoProfile.HEVC) }
        assertFailsWith<IllegalArgumentException> { SegmentEncoder("ffmpeg", "ffprobe", VideoProfile.HEVC) }
        val export = ExportSettings(VideoProfile.HEVC, 1920)
        val expected = export.output(3840, 2160, FrameRate(24), 6)
        assertEquals(1080, expected.height)
        val command = FfmpegCommand.hevc("ffmpeg", Path.of("master.mov"), expected, Path.of("out.mov"))
        assertTrue(command.any { it.startsWith("scale=1920:1080:") && ",format=yuv420p10le," in it })
        val info = StreamInfo("hevc", "yuv420p10le", 1920, 1080, FrameRate(24), 6, "bt709", "bt709", "bt709", "tv", "hev1")
        assertTrue(ProbeParser.mismatches(info, expected).single().contains("hvc1"))
    }

    @Test
    fun `fractional rates stay exact`() {
        assertEquals("30000/1001", FrameRate(30000, 1001).text)
        assertTrue(FrameRate(24).sameAs(FrameRate(48, 2)))
        assertEquals(FrameRate(24, 1), FrameRate.parse("24/1"))
        assertEquals(null, FrameRate.parse("0/0"))
    }

    @Test
    fun `concat entries are escaped`() {
        assertEquals("file '/a/b.mov'", FfmpegCommand.concatEntry("/a/b.mov", windows = false))
        assertEquals("file '/a/it'\\''s.mov'", FfmpegCommand.concatEntry("/a/it's.mov", windows = false))
        assertEquals("file 'C:/Users/me/seg 1.mov'", FfmpegCommand.concatEntry("C:\\Users\\me\\seg 1.mov", windows = true))
        assertEquals("file '/a/b\\c.mov'", FfmpegCommand.concatEntry("/a/b\\c.mov", windows = false))
        assertFailsWith<IllegalArgumentException> { FfmpegCommand.concatEntry("/a/b\nc", windows = false) }
    }

    @Test
    fun `ffprobe output is parsed and checked`() {
        val lines = """
            out| codec_name=prores
            out| width=64
            out| height=32
            out| pix_fmt=yuv422p10le
            out| color_range=tv
            out| color_space=bt709
            out| color_transfer=bt709
            out| color_primaries=bt709
            out| r_frame_rate=24/1
            out| nb_read_frames=6
            err| ignored=1
        """.trimIndent().lines()
        val info = ProbeParser.parse(lines)
        assertEquals(6, info.decodedFrames)
        val want = ExpectedVideo(VideoProfile.PRORES_422_HQ, 64, 32, FrameRate(24), 6)
        assertEquals(emptyList(), ProbeParser.mismatches(info, want))
        val bad = ProbeParser.mismatches(info.copy(pixelFormat = "yuv420p", decodedFrames = 5, matrix = null), want)
        assertEquals(3, bad.size, bad.toString())
        assertTrue(bad.any { it.startsWith("pixel format is yuv420p") })
    }

    @Test
    fun `N-A values are missing`() {
        val info = ProbeParser.parse(listOf("out| pix_fmt=rgb24", "out| nb_read_frames=N/A", "out| color_space=unknown"))
        assertEquals("rgb24", info.pixelFormat)
        assertEquals(null, info.decodedFrames)
        assertEquals(null, info.matrix)
    }
}
