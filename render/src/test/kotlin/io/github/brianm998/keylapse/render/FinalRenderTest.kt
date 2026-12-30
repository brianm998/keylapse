package io.github.brianm998.keylapse.render

import io.github.brianm998.keylapse.engine.*
import io.github.brianm998.keylapse.video.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*

class FinalRenderTest {
    private val root = Files.createTempDirectory("final render ")
    private val source = Files.createDirectory(root.resolve("photos"))
    private val output = root.resolve("movie.mov")
    private lateinit var fake: FakeEngine
    private val calls = mutableListOf<List<Int>>()
    private val sequences = mutableListOf<ImageSequence>()
    private var faults = mapOf<Int, FakeEngine.Fault>()
    private var wrongSize: Int? = null
    private var free = Long.MAX_VALUE
    private var countError = 0
    private var onJoin: suspend () -> Unit = {}

    @AfterTest fun cleanup() { root.toFile().deleteRecursively() }

    private fun engine(dir: Path): RawEngine {
        fake = FakeEngine(dir)
        faults.forEach { (index, fault) -> fake.inject(index, fault) }
        return object : RawEngine by fake {
            override suspend fun renderFinals(jobs: List<FrameJob>, format: PhotoFormat): Flow<FrameResult> {
                calls.add(jobs.map { it.index })
                return fake.renderFinals(jobs, format).onEach {
                    if (it is FrameResult.Ok && it.index == wrongSize) {
                        TiffWriter.write16(it.file, 2, 2, 3, IntArray(12))
                    }
                }
            }
        }
    }

    private val encoder = object : RenderEncoder {
        override suspend fun encode(images: ImageSequence, expected: ExpectedVideo, target: Path, sourceFormats: Set<String>): VideoOutcome {
            sequences.lastOrNull()?.all?.forEach { assertFalse(Files.exists(it)) }
            sequences.add(images)
            images.all.forEach { assertIs<ProbeResult.Ok>(OutputProbe.probe(it)) }
            assertEquals(32, expected.width)
            assertEquals(24, expected.height)
            return done(target, images.count + countError)
        }

        override suspend fun join(segments: List<Segment>, expected: ExpectedVideo, target: Path): VideoOutcome {
            assertEquals(sequences.map { it.count }, segments.map { it.frames })
            val result = done(target, segments.sumOf { it.frames })
            onJoin()
            return result
        }

        private fun done(target: Path, frames: Int) = VideoOutcome.Done(
            Files.writeString(target, "video"),
            StreamInfo("prores", "yuv422p10le", 32, 24, FrameRate(24), frames, "bt709", "bt709", "bt709", "tv"),
        )
    }

    private fun render(count: Int, target: Path = output): Flow<RenderEvent> {
        val jobs = (1..count).map { FrameJob(source.resolve("$it.raw"), it, emptyMap()) }
        return FinalRender(::engine, encoder, DiskSpace { free })
            .render(ChunkPlan(jobs, 40, 30), FrameRate(24), target)
    }

    @Test fun refusesAProxyAsSourceInEveryFormat() {
        val proxies = Files.createDirectories(root.resolve("proxies"))
        val inFolder = FrameJob(proxies.resolve("abc.dng"), 1, emptyMap())
        val flagged = FrameJob(source.resolve("1.raw"), 1, emptyMap(), fromProxy = true)
        for (format in PhotoFormat.entries) for (job in listOf(inFolder, flagged)) {
            val renderer = FinalRender(::engine, encoder, DiskSpace { free }, format = format, proxyFolder = proxies)
            val events = runBlocking { renderer.render(ChunkPlan(listOf(job), 40, 30), FrameRate(24), output).toList() }
            val failed = assertIs<RenderEvent.Failed>(events.single())
            assertTrue("proxy" in failed.reason)
        }
        assertTrue(sequences.isEmpty())
    }

    @Test fun stopsWhenTheEngineVersionChangesBetweenChunks() = runBlocking {
        var installed = "1.0"
        val jobs = (1..51).map { FrameJob(source.resolve("$it.raw"), it, emptyMap()) }
        val renderer = FinalRender(
            { dir ->
                val inner = engine(dir)
                object : RawEngine by inner {
                    override suspend fun detect() = Detection.Installed(installed, Path.of("fake-engine"))
                }
            },
            encoder, DiskSpace { free }, lockedVersion = "1.0",
        )
        val events = mutableListOf<RenderEvent>()
        renderer.render(ChunkPlan(jobs, 40, 30), FrameRate(24), output).collect {
            events += it
            if (it is RenderEvent.SegmentReady) installed = "2.0"
        }
        val failed = assertIs<RenderEvent.Failed>(events.last())
        assertTrue("1.0" in failed.reason && "2.0" in failed.reason && "never mixed" in failed.reason, failed.reason)
        assertEquals(1, calls.size)
        assertFalse(Files.exists(output))
    }

    @Test fun keepsRenderingWhileTheVersionStaysTheSame() = runBlocking {
        val jobs = (1..51).map { FrameJob(source.resolve("$it.raw"), it, emptyMap()) }
        val events = FinalRender(::engine, encoder, DiskSpace { free }, lockedVersion = "1.0")
            .render(ChunkPlan(jobs, 40, 30), FrameRate(24), output).toList()
        assertEquals(RenderEvent.Complete(output), events.last())
    }

    @Test fun retriesOnceThenCompletes() = runBlocking {
        faults = mapOf(2 to FakeEngine.Fault.FAIL_ONCE)
        assertEquals(RenderEvent.Complete(output), render(3).last())
        assertEquals(listOf(listOf(1, 2, 3), listOf(2)), calls)
        assertEquals(3, sequences.single().count)
    }

    @Test fun joinsRealSegmentsWhenFfmpegIsInstalled() = runBlocking {
        val available = listOf("ffmpeg", "ffprobe").all {
            try {
                val process = ProcessBuilder(it, "-version").redirectErrorStream(true).start()
                process.inputStream.use { stream -> stream.readAllBytes() }
                process.waitFor() == 0
            } catch (_: java.io.IOException) {
                false
            }
        }
        org.junit.jupiter.api.Assumptions.assumeTrue(available, "Requires ffmpeg and ffprobe")
        val jobs = (1..26).map { FrameJob(source.resolve("$it.raw"), it, emptyMap()) }
        val renderer = FinalRender(::engine, ProResEncoder("ffmpeg", "ffprobe"))
        val events = renderer.render(ChunkPlan(jobs, 32, 24), FrameRate(24), output).toList()
        assertEquals(RenderEvent.Complete(output), events.last())
        assertEquals(listOf(25, 1), events.filterIsInstance<RenderEvent.SegmentReady>().map { it.frames })
    }

    private fun ffmpegInstalled() = listOf("ffmpeg", "ffprobe").all {
        try {
            val process = ProcessBuilder(it, "-version").redirectErrorStream(true).start()
            process.inputStream.use { stream -> stream.readAllBytes() }
            process.waitFor() == 0
        } catch (_: java.io.IOException) {
            false
        }
    }

    /** An engine whose finals are real 8-bit RGB TIFFs, as DNG Converter without Photoshop makes. */
    private fun eightBitEngine(dir: Path): RawEngine {
        val inner = engine(dir)
        return object : RawEngine by inner {
            override suspend fun renderFinals(jobs: List<FrameJob>, format: PhotoFormat): Flow<FrameResult> =
                inner.renderFinals(jobs, format).onEach {
                    if (it is FrameResult.Ok) TiffWriter.write8(it.file, 32, 24, 3, IntArray(32 * 24 * 3) { i -> i % 256 })
                }
        }
    }

    @Test fun eightBitFinalsEncodeToProResWhenDeclared() = runBlocking {
        org.junit.jupiter.api.Assumptions.assumeTrue(ffmpegInstalled(), "Requires ffmpeg and ffprobe")
        val jobs = (1..3).map { FrameJob(source.resolve("$it.raw"), it, emptyMap()) }
        val events = FinalRender(::eightBitEngine, ProResEncoder("ffmpeg", "ffprobe"), format = PhotoFormat.TIFF8)
            .render(ChunkPlan(jobs, 32, 24), FrameRate(24), output).toList()
        assertEquals(RenderEvent.Complete(output), events.last())
        assertTrue(Files.size(output) > 0)
    }

    @Test fun eachFormatRendersThroughRealFfmpegToAVerifiedVideo() = runBlocking {
        org.junit.jupiter.api.Assumptions.assumeTrue(ffmpegInstalled(), "Requires ffmpeg and ffprobe")
        for (format in PhotoFormat.entries) {
            val jobs = (1..3).map { FrameJob(source.resolve("$it.raw"), it, emptyMap()) }
            val out = root.resolve("movie-$format.mov")
            val events = FinalRender(::engine, ProResEncoder("ffmpeg", "ffprobe"), format = format)
                .render(ChunkPlan(jobs, 32, 24), FrameRate(24), out).toList()
            assertEquals(RenderEvent.Complete(out), events.last(), "$format")
            assertTrue(Files.size(out) > 0)
        }
    }

    @Test fun aFrameInTheWrongFormatIsRetriedThenReportedAndNeverEncoded() = runBlocking {
        val jobs = (1..3).map { FrameJob(source.resolve("$it.raw"), it, emptyMap()) }
        val formats = mutableListOf<PhotoFormat>()
        val encoded = mutableListOf<Path>()
        val wrong = { dir: Path ->
            val inner = engine(dir)
            object : RawEngine by inner {
                override suspend fun renderFinals(jobs: List<FrameJob>, format: PhotoFormat): Flow<FrameResult> {
                    formats += format
                    // Frame 2 always comes back as a 16-bit TIFF, whatever was asked for.
                    return inner.renderFinals(jobs, format).map {
                        if (it is FrameResult.Ok && it.index == 2) inner.renderFinals(listOf(jobs.first { j -> j.index == 2 }), PhotoFormat.TIFF16).first() else it
                    }
                }
            }
        }
        val recording = object : RenderEncoder by encoder {
            override suspend fun encode(images: ImageSequence, expected: ExpectedVideo, target: Path, sourceFormats: Set<String>): VideoOutcome {
                encoded.addAll(images.all)
                return encoder.encode(images, expected, target, sourceFormats)
            }
        }
        for (format in listOf(PhotoFormat.JPEG, PhotoFormat.TIFF8)) {
            formats.clear()
            encoded.clear()
            sequences.clear()
            val events = FinalRender(wrong, recording, DiskSpace { free }, format = format)
                .render(ChunkPlan(jobs, 32, 24), FrameRate(24), root.resolve("wrong-$format.mov")).toList()
            assertEquals(1, events.filterIsInstance<RenderEvent.Retrying>().size, "$format")
            assertEquals(listOf(2), events.filterIsInstance<RenderEvent.Skipped>().map { it.frame.index }, "$format")
            assertIs<RenderEvent.Incomplete>(events.last())
            assertTrue(formats.all { it == format }, "the engine is asked for $format, also on the retry: $formats")
            assertEquals(2, encoded.size, "$encoded")
            assertTrue(encoded.all { it.fileName.toString().endsWith("." + format.extension) })
        }
    }

    @Test fun diskSpaceCountsBytesPerPixelOfTheFormat() {
        val plan = ChunkPlan((1..4).map { FrameJob(source.resolve("$it.raw"), it, emptyMap()) }, 40, 30)
        val base = DiskSpace.requiredBytes(plan, format = PhotoFormat.TIFF16) - 40L * 30 * 4 * 6
        assertEquals(base + 40L * 30 * 4 * 3, DiskSpace.requiredBytes(plan, format = PhotoFormat.TIFF8))
        assertEquals(base + 40L * 30 * 4 * 3 / 2, DiskSpace.requiredBytes(plan, format = PhotoFormat.JPEG))
    }

    @Test fun sixteenBitRenderStillRefusesEightBitFiles() = runBlocking {
        org.junit.jupiter.api.Assumptions.assumeTrue(ffmpegInstalled(), "Requires ffmpeg and ffprobe")
        val seq = ImageSequence(Files.createDirectory(root.resolve("eight")), "f%03d.tif", 0, 1)
        TiffWriter.write8(seq.file(0), 32, 24, 3, IntArray(32 * 24 * 3))
        val expected = ExportSettings().master(32, 24, FrameRate(24), 1)
        val refused = ProResEncoder("ffmpeg", "ffprobe").encode(seq, expected, root.resolve("refused.mov"))
        assertTrue("rgb24" in assertIs<VideoOutcome.Failed>(refused).reason)
        val accepted = ProResEncoder("ffmpeg", "ffprobe").encode(seq, expected, root.resolve("ok.mov"), SourceFormats.TIFF8)
        assertIs<VideoOutcome.Done>(accepted)
    }

    @Test fun hevcChecksTheWholeMasterAndResumesAfterFailedVerification() = runBlocking {
        val plan = ChunkPlan((1..26).map { FrameJob(source.resolve("$it.raw"), it, emptyMap()) }, 32, 24)
        val journal = root.resolve("journal")
        val export = ExportSettings(VideoProfile.HEVC, 64)
        assertEquals(32L * 24 * (6 * 25 + 4 * 26) + 64L * 48 * 26, DiskSpace.requiredBytes(plan, export))
        var joins = 0
        var attempts = 0
        val codec = object : RenderEncoder {
            override suspend fun hevcUnavailableReason(): String? = null

            private fun prores(expected: ExpectedVideo, target: Path): VideoOutcome {
                assertEquals(VideoProfile.PRORES_4444, expected.profile)
                return VideoOutcome.Done(
                    Files.writeString(target, "4444"),
                    StreamInfo("prores", "yuv444p12le", 32, 24, FrameRate(24), expected.frames, "bt709", "bt709", "bt709", "tv"),
                )
            }

            override suspend fun encode(images: ImageSequence, expected: ExpectedVideo, target: Path, sourceFormats: Set<String>) = prores(expected, target)

            override suspend fun join(segments: List<Segment>, expected: ExpectedVideo, target: Path): VideoOutcome {
                joins++
                assertEquals(listOf(25, 1), segments.map { it.frames })
                return prores(expected, target)
            }

            override suspend fun transcode(master: Path, expected: ExpectedVideo, target: Path): VideoOutcome {
                assertEquals("4444", Files.readString(master))
                assertEquals(ExpectedVideo(VideoProfile.HEVC, 64, 48, FrameRate(24), 26), expected)
                return VideoOutcome.Done(
                    Files.writeString(target, "hevc"),
                    StreamInfo("hevc", "yuv420p10le", 64, 48, FrameRate(24), 26, "bt709", "bt709", "bt709", "tv",
                        if (++attempts == 1) "hev1" else "hvc1"),
                )
            }
        }
        fun run(settings: ExportSettings) = FinalRender(::engine, codec, export = settings)
            .render(plan, FrameRate(24), output, journal)
        assertTrue("hvc1" in assertIs<RenderEvent.Failed>(run(export).last()).reason)
        assertTrue(Files.exists(journal.resolve("master.mov")))
        assertFalse(Files.exists(output))
        assertIs<RenderEvent.ResumeRefused>(run(export.copy(width = 128)).last())
        assertIs<RenderEvent.ResumeRefused>(run(export.copy(profile = VideoProfile.PRORES_4444)).last())
        assertEquals(RenderEvent.Complete(output), run(export).last())
        assertEquals(2, calls.size)
        assertEquals(2, attempts)
        assertEquals(1, joins)
        assertFalse(Files.exists(journal.resolve("master.mov")))
        assertEquals("hevc", Files.readString(output))
    }

    @Test fun verifiesAndReleasesEachChunkBeforeTheNext() = runBlocking {
        val events = render(51).toList()
        assertEquals(RenderEvent.Complete(output), events.last())
        assertTrue(Files.exists(output))
        assertEquals(listOf(25, 25, 1), calls.map { it.size })
        assertEquals(listOf(25, 25, 1), sequences.map { it.count })
        assertTrue(sequences.flatMap { it.all }.none { Files.exists(it) })
        assertEquals(
            listOf("segment0000.mov", "segment0001.mov", "segment0002.mov"),
            events.filterIsInstance<RenderEvent.SegmentReady>().map { it.file.fileName.toString() },
        )
    }

    @Test fun retriesAloneAndCompactsSurvivors() = runBlocking {
        faults = mapOf(1 to FakeEngine.Fault.FAIL_ONCE, 2 to FakeEngine.Fault.FAIL_ALWAYS, 4 to FakeEngine.Fault.NO_FILE)
        wrongSize = 5
        val events = render(6).toList()
        assertEquals(listOf(listOf(1), listOf(2), listOf(4), listOf(5)), calls.drop(1))
        assertEquals(listOf(2, 2, 1, 2, 2, 1), (1..6).map(fake::attemptsFor))
        val result = assertIs<RenderEvent.Incomplete>(events.last())
        assertEquals(listOf("2.raw", "4.raw", "5.raw"), result.missing.map { it.source.fileName.toString() })
        assertTrue("permanent" in result.missing[0].reason)
        assertTrue("Missing TIFF" in result.missing[1].reason)
        assertTrue("expected 32x24" in result.missing[2].reason)
        assertEquals(listOf("f000.tif", "f001.tif", "f002.tif"), sequences.single().all.map { it.fileName.toString() })
        assertTrue(Files.exists(result.file!!))
        assertFalse(Files.exists(output))
    }

    @Test fun allMissingSkipsEncoding() = runBlocking {
        faults = mapOf(1 to FakeEngine.Fault.NO_FILE)
        assertNull(assertIs<RenderEvent.Incomplete>(render(1).last()).file)
        assertTrue(sequences.isEmpty())
        assertFalse(Files.exists(output))
    }

    @Test fun badCountKeepsTiffsAndStops() = runBlocking {
        countError = -1
        assertTrue("frame count" in assertIs<RenderEvent.Failed>(render(26).last()).reason)
        assertTrue(sequences.single().all.all { Files.exists(it) })
        assertEquals(1, calls.size)
        assertFalse(Files.exists(output))
    }

    @Test fun preflightChecksWholeBudgetAndProtectsSources() = runBlocking {
        free = 40L * 30 * (6 * 25 + 2 * 51) - 1
        val error = assertIs<RenderEvent.Failed>(render(51).last())
        assertTrue("need ${free + 1} bytes" in error.reason)
        free = Long.MAX_VALUE
        assertIs<RenderEvent.Failed>(render(1, source.resolve("out.mov")).last())
        assertEquals(0L, Files.list(source).use { it.count() })
        assertTrue(calls.isEmpty())
    }

    @Test fun cancellationStopsStalledEngineWithoutRetry() = runBlocking {
        faults = mapOf(1 to FakeEngine.Fault.STALL)
        val job = launch(start = CoroutineStart.UNDISPATCHED) { render(2).collect() }
        assertTrue(job.isActive)
        job.cancelAndJoin()
        assertEquals(1, fake.attemptsFor(1))
        assertEquals(0, fake.attemptsFor(2))
        assertFalse(Files.exists(output))
    }

    @Test fun cancellationDuringJoinNeverPublishes() = runBlocking {
        onJoin = { awaitCancellation() }
        val job = launch(start = CoroutineStart.UNDISPATCHED) { render(1).collect() }
        assertTrue(job.isActive)
        job.cancelAndJoin()
        assertFalse(Files.exists(output))
    }
}
