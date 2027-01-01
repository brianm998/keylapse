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
    private var finishedReports: List<Int>? = null
    private var callsWithProgress = 0

    @AfterTest fun cleanup() { root.toFile().deleteRecursively() }

    private fun engine(dir: Path): RawEngine {
        fake = FakeEngine(dir)
        faults.forEach { (index, fault) -> fake.inject(index, fault) }
        return object : RawEngine by fake {
            override suspend fun renderFinals(jobs: List<FrameJob>, format: PhotoFormat): Flow<FrameResult> {
                calls.add(jobs.map { it.index })
                currentCoroutineContext()[FinalsProgress]?.let { progress ->
                    callsWithProgress++
                    finishedReports?.forEach { progress.onFinished(it); delay(60) }
                }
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

    private fun developCounts(events: List<RenderEvent>) =
        events.filterIsInstance<RenderEvent.StageProgress>().filter { it.stage == RenderStage.DEVELOP }

    @Test fun theDevelopCountMovesWithTheEngineAndEndsAtTheSettledCount() = runBlocking {
        // The engine reports too much; a failing photo still counts once inspected, and nothing passes the total.
        faults = mapOf(2 to FakeEngine.Fault.FAIL_ALWAYS)
        finishedReports = listOf(1, 2, 3, 9)
        val events = render(3).toList()
        assertEquals(RenderEvent.Complete(output), events.last())
        val counts = developCounts(events).map { it.done }
        assertEquals(counts.sorted(), counts, counts.toString())
        assertTrue(counts.all { it <= 3 }, counts.toString())
        assertTrue(counts.any { it in 1..2 }, "no count within the chunk: $counts")
        assertEquals(3, counts.last())
        assertTrue(events.any { it is RenderEvent.Skipped })
        // Only the chunk's own call carries the element; the single-photo retry does not.
        assertEquals(1, callsWithProgress)
        assertEquals(listOf(listOf(1, 2, 3), listOf(2)), calls)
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

    // ---- the stages of an export ----

    /** Every event and every call of the encoder, in the order they happen. */
    private val timeline = mutableListOf<Any>()

    private val recordingCodec = object : RenderEncoder {
        override suspend fun hevcUnavailableReason(): String? = null

        private fun done(expected: ExpectedVideo, target: Path, text: String, @Suppress("UNUSED_PARAMETER") codec: String): VideoOutcome {
            val t = expected.profile.tags
            return VideoOutcome.Done(
                Files.writeString(target, text),
                StreamInfo(
                    expected.profile.codecName, expected.profile.pixelFormat, expected.width, expected.height, expected.rate, expected.frames,
                    t.primaries, t.transfer, t.matrix, t.range, if (expected.profile.codecName == "hevc") "hvc1" else null,
                ),
            )
        }

        override suspend fun encode(images: ImageSequence, expected: ExpectedVideo, target: Path, sourceFormats: Set<String>): VideoOutcome {
            timeline += "encode"
            return done(expected, target, "segment", "prores")
        }

        override suspend fun join(segments: List<Segment>, expected: ExpectedVideo, target: Path): VideoOutcome {
            timeline += "join"
            return done(expected, target, "master", "prores")
        }

        override suspend fun transcode(master: Path, expected: ExpectedVideo, target: Path): VideoOutcome {
            timeline += "transcode"
            return done(expected, target, "hevc", "hevc")
        }
    }

    private fun stageRun(
        count: Int, save: SaveMode, export: ExportSettings = ExportSettings(), journal: Path? = null,
        photosDir: Path? = root.resolve("stage-photos"), video: Path? = root.resolve("stage.mov"),
    ): List<RenderEvent> = runBlocking {
        val jobs = (1..count).map { FrameJob(source.resolve("$it.raw"), it, emptyMap()) }
        val out = mutableListOf<RenderEvent>()
        FinalRender(::engine, recordingCodec, DiskSpace { free }, export = export, save = save)
            .render(ChunkPlan(jobs, 32, 24), FrameRate(24), video?.takeIf { save.video }, journal, false, photosDir?.takeIf { save.photos })
            .collect { timeline += it; out += it }
        out
    }

    private fun planned(events: List<RenderEvent>) = events.filterIsInstance<RenderEvent.StagesPlanned>().single().stages
    private fun progress(events: List<RenderEvent>, stage: RenderStage) =
        events.filterIsInstance<RenderEvent.StageProgress>().filter { it.stage == stage }

    @Test fun announcesExactlyTheStagesThatAreUsed() {
        val hevc = ExportSettings(VideoProfile.HEVC, 64)
        val expected = mapOf(
            "video prores" to (stageRun(3, SaveMode.VIDEO) to listOf(RenderStage.DEVELOP, RenderStage.ENCODE, RenderStage.JOIN)),
            "video hevc" to (stageRun(3, SaveMode.VIDEO, hevc, video = root.resolve("h.mov")) to
                listOf(RenderStage.DEVELOP, RenderStage.ENCODE, RenderStage.JOIN, RenderStage.COMPRESS)),
            "photos" to (stageRun(3, SaveMode.PHOTOS, photosDir = root.resolve("p1")) to listOf(RenderStage.DEVELOP, RenderStage.SAVE_PHOTOS)),
            "both prores" to (stageRun(3, SaveMode.BOTH, photosDir = root.resolve("p2"), video = root.resolve("b.mov")) to
                listOf(RenderStage.DEVELOP, RenderStage.ENCODE, RenderStage.SAVE_PHOTOS, RenderStage.JOIN)),
            "both hevc" to (stageRun(3, SaveMode.BOTH, hevc, photosDir = root.resolve("p3"), video = root.resolve("bh.mov")) to
                listOf(RenderStage.DEVELOP, RenderStage.ENCODE, RenderStage.SAVE_PHOTOS, RenderStage.JOIN, RenderStage.COMPRESS)),
        )
        for ((name, pair) in expected) {
            val (events, stages) = pair
            assertIs<RenderEvent.Complete>(events.last(), name)
            assertEquals(stages, planned(events), name)
            // Only announced stages report progress, and each announced stage reports.
            assertEquals(stages.toSet(), events.filterIsInstance<RenderEvent.StageProgress>().map { it.stage }.toSet(), name)
            for (stage in listOf(RenderStage.DEVELOP, RenderStage.ENCODE, RenderStage.SAVE_PHOTOS).filter { it in stages }) {
                assertEquals(RenderEvent.StageProgress(stage, 3, 3), progress(events, stage).last(), "$name $stage")
            }
        }
    }

    @Test fun joiningIsReportedBeforeJoinAndCompressingBeforeTranscode() {
        val events = stageRun(3, SaveMode.VIDEO, ExportSettings(VideoProfile.HEVC, 64))
        assertIs<RenderEvent.Complete>(events.last())
        fun at(item: Any) = timeline.indexOf(item).also { assertTrue(it >= 0, "$item") }
        val join = at(RenderEvent.StageProgress(RenderStage.JOIN, 0, null))
        val compress = at(RenderEvent.StageProgress(RenderStage.COMPRESS, 0, null))
        assertTrue(join < at("join"), "JOIN before join")
        assertTrue(at("join") < at(RenderEvent.StageProgress(RenderStage.JOIN, 3, 3)))
        assertTrue(at(RenderEvent.StageProgress(RenderStage.JOIN, 3, 3)) < compress)
        assertTrue(compress < at("transcode"), "COMPRESS before transcode")
        assertTrue(at("transcode") < at(RenderEvent.StageProgress(RenderStage.COMPRESS, 3, 3)))
        assertTrue(at(RenderEvent.StageProgress(RenderStage.COMPRESS, 3, 3)) < timeline.indexOf(events.last()))
    }

    /** Counts frames from another thread, the way the FFmpeg output reader does, slowly enough for each to be sent. */
    private fun reporting(counts: List<Int>, order: MutableList<Any>) = object : RenderEncoder by recordingCodec {
        private suspend fun report() {
            val sink = kotlin.coroutines.coroutineContext[EncodeProgress]
            assertNotNull(sink)
            for (n in counts) {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { sink.onFrames(n) }
                kotlinx.coroutines.delay(300)
            }
        }

        override suspend fun encode(images: ImageSequence, expected: ExpectedVideo, target: Path, sourceFormats: Set<String>): VideoOutcome {
            report()
            return recordingCodec.encode(images, expected, target, sourceFormats)
        }

        override suspend fun transcode(master: Path, expected: ExpectedVideo, target: Path): VideoOutcome {
            order += "transcode-start"
            report()
            order += "transcode-end"
            return recordingCodec.transcode(master, expected, target)
        }
    }

    @Test fun frameCountsFromTheEncoderBecomeRisingEventsAndEndAtTheTotal() = runBlocking {
        val order = mutableListOf<Any>()
        val codec = reporting(listOf(1, 1, 3, 2, 3, 3), order)
        val jobs = (1..3).map { FrameJob(source.resolve("$it.raw"), it, emptyMap()) }
        val events = mutableListOf<RenderEvent>()
        FinalRender(::engine, codec, DiskSpace { free }, export = ExportSettings(VideoProfile.HEVC, 64))
            .render(ChunkPlan(jobs, 32, 24), FrameRate(24), root.resolve("counted.mov"))
            .collect { events += it; order += it }
        assertIs<RenderEvent.Complete>(events.last())
        for (stage in listOf(RenderStage.ENCODE, RenderStage.COMPRESS)) {
            val done = progress(events, stage).map { it.done }
            assertEquals(done.sorted(), done, "$stage never goes down: $done")
            assertTrue(done.size > 2 && done.toSet().size > 2, "$stage rises within the run: $done")
            assertEquals(RenderEvent.StageProgress(stage, 3, 3), progress(events, stage).last())
        }
        // Compressing says "checking" after the last frame, before its final count, and never shows a full count before that.
        val compress = progress(events, RenderStage.COMPRESS)
        val checking = events.indexOf(RenderEvent.StageChecking(RenderStage.COMPRESS))
        assertTrue(checking >= 0)
        assertEquals(RenderEvent.StageProgress(RenderStage.COMPRESS, 3, 3), events.last { it is RenderEvent.StageProgress && it.stage == RenderStage.COMPRESS })
        assertTrue(events.indexOf(compress.last()) > checking)
        assertTrue(compress.dropLast(1).all { it.done < 3 })
        // The join is checked after it ran.
        assertTrue(events.indexOf(RenderEvent.StageChecking(RenderStage.JOIN)) in 0 until events.indexOf(RenderEvent.StageProgress(RenderStage.JOIN, 3, 3)))
    }

    @Test fun aSkippedFrameStillCompletesDevelopAndEncodeEndsAtTheGoodFrames() {
        faults = mapOf(2 to FakeEngine.Fault.FAIL_ALWAYS)
        val events = stageRun(6, SaveMode.BOTH, photosDir = root.resolve("p4"), video = root.resolve("s.mov"))
        assertIs<RenderEvent.Incomplete>(events.last())
        assertEquals(RenderEvent.StageProgress(RenderStage.DEVELOP, 6, 6), progress(events, RenderStage.DEVELOP).last())
        assertEquals(RenderEvent.StageProgress(RenderStage.ENCODE, 5, 5), progress(events, RenderStage.ENCODE).last())
        assertEquals(RenderEvent.StageProgress(RenderStage.SAVE_PHOTOS, 5, 5), progress(events, RenderStage.SAVE_PHOTOS).last())
    }

    @Test fun countsMoveOncePerChunkAndOtherEventsAreUnchanged() {
        val events = stageRun(51, SaveMode.VIDEO)
        assertEquals(listOf(0, 25, 50, 51), progress(events, RenderStage.DEVELOP).map { it.done })
        assertEquals(3, events.filterIsInstance<RenderEvent.SegmentReady>().size)
        val kinds = events.map { it::class.simpleName }.filter { it != "StageProgress" && it != "StagesPlanned" && it != "StageChecking" }
        assertEquals(listOf("Started", "SegmentReady", "SegmentReady", "SegmentReady", "Complete"), kinds)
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

    // ---- saving the photos ----

    private val photos = Files.createDirectories(root.resolve("out")).resolve("shots")
    private val partial = photos.resolveSibling("shots.unfinished")

    private fun renderSaving(
        count: Int,
        save: SaveMode,
        format: PhotoFormat = PhotoFormat.TIFF16,
        photosDir: Path? = photos,
        video: Path? = output,
        codec: RenderEncoder = encoder,
        journal: Path? = null,
    ): Flow<RenderEvent> {
        val jobs = (1..count).map { FrameJob(source.resolve("$it.raw"), it, emptyMap()) }
        return FinalRender(::engine, codec, DiskSpace { free }, format = format, save = save)
            .render(ChunkPlan(jobs, 40, 30), FrameRate(24), video?.takeIf { save.video }, journal, false, photosDir?.takeIf { save.photos })
    }

    private fun names(folder: Path) = Files.list(folder).use { s -> s.map { it.fileName.toString() }.sorted().toList() }

    @Test fun eachSaveChoiceWorksInEveryPhotoFormat() = runBlocking {
        for (format in PhotoFormat.entries) for (save in SaveMode.entries) {
            val label = "$format $save"
            val video = root.resolve("movie-$format-$save.mov")
            val dir = root.resolve("out").resolve("shots-$format-$save")
            sequences.clear()
            val events = renderSaving(3, save, format, dir, video).toList()
            val done = assertIs<RenderEvent.Complete>(events.last(), label)
            assertEquals(if (save.video) video else null, done.file, label)
            assertEquals(if (save.photos) dir else null, done.photos, label)
            assertEquals(save.video, Files.exists(video), label)
            assertEquals(save.photos, Files.exists(dir), label)
            assertFalse(Files.exists(dir.resolveSibling(dir.fileName.toString() + ".unfinished")), label)
            if (save.photos) {
                val extension = format.extension
                assertEquals((1..3).map { "shots-${format}-${save}_0000$it.$extension" }, names(dir), label)
                names(dir).forEach { assertIs<ProbeResult.Ok>(OutputProbe.probe(dir.resolve(it)), label) }
            }
            // Without a video nothing is encoded; with one the working photos are gone or moved on.
            assertEquals(save.video, sequences.isNotEmpty(), label)
            assertTrue(sequences.flatMap { it.all }.none { Files.exists(it) }, label)
        }
        assertEquals(0L, Files.list(source).use { it.count() })
    }

    @Test fun photosAloneNeedNoFfmpegNoCodecAndNoVideoSettings() = runBlocking {
        val none = object : RenderEncoder {
            override suspend fun hevcUnavailableReason(): String = fail("asked about HEVC")
            override suspend fun encode(images: ImageSequence, expected: ExpectedVideo, target: Path, sourceFormats: Set<String>): VideoOutcome = fail("encoded")
            override suspend fun join(segments: List<Segment>, expected: ExpectedVideo, target: Path): VideoOutcome = fail("joined")
        }
        val jobs = (1..51).map { FrameJob(source.resolve("$it.raw"), it, emptyMap()) }
        val events = FinalRender(::engine, none, DiskSpace { free }, export = ExportSettings(VideoProfile.HEVC, 64), save = SaveMode.PHOTOS)
            .render(ChunkPlan(jobs, 40, 30), FrameRate(24), null, photosDir = photos).toList()
        assertEquals(RenderEvent.Complete(null, photos), events.last())
        assertEquals(listOf(25, 25, 1), events.filterIsInstance<RenderEvent.PhotosReady>().map { it.frames })
        assertEquals(51, names(photos).size)
        assertEquals("shots_00051.tif", names(photos).last())
    }

    @Test fun anExistingPhotoFolderIsRefusedAndKeptAsItWas() = runBlocking {
        Files.createDirectories(photos)
        Files.writeString(photos.resolve("shots_00001.tif"), "mine")
        val failed = assertIs<RenderEvent.Failed>(renderSaving(2, SaveMode.PHOTOS).last())
        assertTrue("Cannot replace" in failed.reason, failed.reason)
        assertEquals("mine", Files.readString(photos.resolve("shots_00001.tif")))
        assertEquals(listOf("shots_00001.tif"), names(photos))
        assertTrue(calls.isEmpty())
        assertIs<RenderEvent.Failed>(renderSaving(2, SaveMode.BOTH).last())
        assertFalse(Files.exists(output))
        // An unfinished folder of the same name is not replaced either when nothing can vouch for it.
        Files.delete(photos.resolve("shots_00001.tif")); Files.delete(photos)
        Files.createDirectories(partial)
        assertTrue("in the way" in assertIs<RenderEvent.Failed>(renderSaving(2, SaveMode.PHOTOS).last()).reason)
        assertTrue(calls.isEmpty())
    }

    @Test fun aPhotoFolderInsideTheSourceFolderIsRefusedAlsoThroughALink() = runBlocking {
        val inside = source.resolve("shots")
        assertTrue("outside the source folder" in assertIs<RenderEvent.Failed>(renderSaving(2, SaveMode.PHOTOS, photosDir = inside).last()).reason)
        val link = root.resolve("link")
        val linked = try {
            Files.createSymbolicLink(link, source)
            true
        } catch (_: Exception) {
            false
        }
        if (linked) {
            val reason = assertIs<RenderEvent.Failed>(renderSaving(2, SaveMode.BOTH, photosDir = link.resolve("shots")).last()).reason
            assertTrue("outside the source folder" in reason, reason)
        }
        assertEquals(0L, Files.list(source).use { it.count() })
        assertFalse(Files.exists(output))
        assertTrue(calls.isEmpty())
    }

    @Test fun aFailedFrameLeavesAGapAndTheSetKeepsItsTemporaryName() = runBlocking {
        faults = mapOf(2 to FakeEngine.Fault.FAIL_ALWAYS)
        val photosOnly = assertIs<RenderEvent.Incomplete>(renderSaving(3, SaveMode.PHOTOS).last())
        assertEquals(listOf(2), photosOnly.missing.map { it.index })
        assertEquals(partial, photosOnly.photos)
        assertNull(photosOnly.file)
        assertEquals(listOf("shots_00001.tif", "shots_00003.tif"), names(partial))
        assertFalse(Files.exists(photos))
        // The video of a render that keeps both is partial too, and nothing is published.
        Files.delete(partial.resolve("shots_00001.tif")); Files.delete(partial.resolve("shots_00003.tif")); Files.delete(partial)
        val both = assertIs<RenderEvent.Incomplete>(renderSaving(3, SaveMode.BOTH).last())
        assertNotNull(both.file)
        assertEquals(partial, both.photos)
        assertEquals(listOf("shots_00001.tif", "shots_00003.tif"), names(partial))
        assertFalse(Files.exists(photos))
        assertFalse(Files.exists(output))
    }

    @Test fun tooLittleSpaceForThePhotosRefusesBeforeAnyRendering() = runBlocking {
        val jobs = (1..51).map { FrameJob(source.resolve("$it.raw"), it, emptyMap()) }
        val plan = ChunkPlan(jobs, 40, 30)
        for (save in listOf(SaveMode.PHOTOS, SaveMode.BOTH)) {
            calls.clear()
            val need = DiskSpace.requiredBytes(plan, ExportSettings(), PhotoFormat.TIFF16, save) + DiskSpace.photoBytes(plan, PhotoFormat.TIFF16)
            assertEquals(40L * 30 * 51 * 6, DiskSpace.photoBytes(plan, PhotoFormat.TIFF16))
            free = need - 1
            val failed = assertIs<RenderEvent.Failed>(renderSaving(51, save).last())
            assertTrue("need $need bytes" in failed.reason && "photos" in failed.reason, failed.reason)
            assertTrue(calls.isEmpty())
            assertFalse(Files.exists(partial))
            free = need
            assertIs<RenderEvent.Complete>(renderSaving(51, save, photosDir = root.resolve("out").resolve("ok-$save"), video = root.resolve("ok-$save.mov")).last())
        }
    }

    @Test fun aCopyToAnotherVolumeIsCheckedAndNeverReplacesAFile() {
        val from = root.resolve("work.tif").also { Files.write(it, ByteArray(5000) { i -> (i % 251).toByte() }) }
        val dir = Files.createDirectories(root.resolve("elsewhere"))
        val placed = PhotoFiles.place(from, dir.resolve("a_00001.tif"), sameVolume = false)
        assertFalse(Files.exists(from))
        assertEquals(5000L, placed.bytes)
        assertEquals(RenderJournal.sha256(dir.resolve("a_00001.tif")), placed.sha256)
        val second = root.resolve("work2.tif").also { Files.writeString(it, "new") }
        assertFailsWith<java.nio.file.FileAlreadyExistsException> { PhotoFiles.place(second, dir.resolve("a_00001.tif"), sameVolume = false) }
        assertFailsWith<java.nio.file.FileAlreadyExistsException> { PhotoFiles.place(second, dir.resolve("a_00001.tif"), sameVolume = true) }
        assertTrue(Files.exists(second))
        assertEquals(5000L, Files.size(dir.resolve("a_00001.tif")))
    }
}
