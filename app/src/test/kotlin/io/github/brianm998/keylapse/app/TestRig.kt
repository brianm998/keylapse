package io.github.brianm998.keylapse.app

import io.github.brianm998.keylapse.app.state.AppState
import io.github.brianm998.keylapse.app.state.EngineController
import io.github.brianm998.keylapse.app.state.Session
import io.github.brianm998.keylapse.core.SettingValue
import io.github.brianm998.keylapse.engine.ApproximatePreview
import io.github.brianm998.keylapse.engine.LinearGainApproximation
import io.github.brianm998.keylapse.engine.Detection
import io.github.brianm998.keylapse.engine.FakeEngine
import io.github.brianm998.keylapse.engine.FrameJob
import io.github.brianm998.keylapse.engine.FrameResult
import io.github.brianm998.keylapse.engine.HostSystem
import io.github.brianm998.keylapse.engine.PhotoFormat
import io.github.brianm998.keylapse.engine.RawEngine
import io.github.brianm998.keylapse.engine.TiffWriter
import io.github.brianm998.keylapse.metadata.ExifRecord
import io.github.brianm998.keylapse.metadata.MetadataSource
import io.github.brianm998.keylapse.metadata.Shutter
import io.github.brianm998.keylapse.verify.EngineFacts
import io.github.brianm998.keylapse.render.DiskSpace
import io.github.brianm998.keylapse.render.RenderEncoder
import io.github.brianm998.keylapse.verify.EngineVerifier
import io.github.brianm998.keylapse.video.ExpectedVideo
import io.github.brianm998.keylapse.video.ImageSequence
import io.github.brianm998.keylapse.video.Segment
import io.github.brianm998.keylapse.video.StreamInfo
import io.github.brianm998.keylapse.video.VideoOutcome
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.io.path.writeText

/** Invented metadata: [ExifRecord]s for made-up cameras. No real photo and no ExifTool is involved. */
fun invented(name: String, n: Int, camera: String = "One", width: Int = 6000, height: Int = 4000) = ExifRecord(
    fileName = name,
    dateTime = "2024:05:01 20:%02d:00".format(n),
    make = "Acme",
    model = "Cam $camera",
    width = width,
    height = height,
    iso = 100 * (n + 1),
    shutter = Shutter(1, 100),
    aperture = 2.8,
)

/** The fake engine, whose first four finals are gradients with enough levels for the 16-bit check. */
class CheckableEngine(private val dir: Path, private val fake: FakeEngine) : RawEngine by fake {
    override suspend fun renderFinals(jobs: List<FrameJob>, format: PhotoFormat): Flow<FrameResult> {
        if (jobs.first().index != 0) return fake.renderFinals(jobs, format)
        Files.createDirectories(dir)
        return flowOf(
            *jobs.map { job ->
                val ev = (job.settings[FakeEngine.EXPOSURE_KEY] as SettingValue.Numeric).value
                val k = (job.settings[FakeEngine.TEMPERATURE_KEY] as SettingValue.Numeric).value
                val gain = Math.pow(2.0, ev)
                val warm = Math.sqrt(k / 5500.0)
                val g = doubleArrayOf(gain * warm, gain, gain / warm)
                val w = 2000
                val h = 100
                val s = IntArray(w * h * 3)
                for (y in 0 until h) for (x in 0 until w) for (c in 0..2) {
                    s[(y * w + x) * 3 + c] = ((6000.0 + x * 8.0 + y) * g[c]).toInt().coerceIn(1, 65534)
                }
                val f = dir.resolve("check${job.index}.tif")
                TiffWriter.write16(f, w, h, 3, s, rowsPerStrip = 10)
                FrameResult.Ok(job.index, f, true) as FrameResult
            }.toTypedArray(),
        )
    }
}

/** An encoder that writes a small text "video" and reports exactly what was asked for, so no FFmpeg is needed. */
class FakeEncoder(var beforeEncode: suspend (ImageSequence) -> Unit = {}) : RenderEncoder {
    /** Called as the segments are about to be joined, and as the joined video is about to be compressed. */
    var beforeJoin: suspend () -> Unit = {}
    var beforeTranscode: suspend () -> Unit = {}

    override suspend fun hevcUnavailableReason(): String? = null

    override suspend fun encode(images: ImageSequence, expected: ExpectedVideo, target: Path, sourceFormats: Set<String>): VideoOutcome {
        beforeEncode(images)
        return done(target, expected, images.count)
    }

    override suspend fun join(segments: List<Segment>, expected: ExpectedVideo, target: Path): VideoOutcome {
        beforeJoin()
        return done(target, expected, segments.sumOf { it.frames })
    }

    override suspend fun transcode(master: Path, expected: ExpectedVideo, target: Path): VideoOutcome {
        beforeTranscode()
        return done(target, expected, expected.frames)
    }

    private fun done(target: Path, expected: ExpectedVideo, frames: Int): VideoOutcome {
        Files.writeString(target, "video of $frames frames")
        val t = expected.profile.tags
        return VideoOutcome.Done(
            target,
            StreamInfo(
                expected.profile.codecName, expected.profile.pixelFormat, expected.width, expected.height, expected.rate, frames,
                t.primaries, t.transfer, t.matrix, t.range, if (expected.profile.codecName == "hevc") "hvc1" else null,
            ),
        )
    }
}

/** A whole app wired to the fake engine and invented metadata, in temporary folders. */
class TestRig(
    var facts: EngineFacts = EngineFacts(HostSystem.LINUX, rawTherapeeInstalled = true, dngConverterInstalled = false, photoshopInstalled = false, photoshopWorking = false),
    var version: String = "1.0",
    val batchSize: Int = 50,
    /** Writes the status file on the calling thread, so a test can delete or read it without racing a write. */
    val synchronousStatus: Boolean = false,
    /** Called for every batch the metadata reader is asked for. */
    var onRead: suspend (List<Path>) -> Unit = {},
    var records: (Path, Int) -> ExifRecord? = { f, i -> invented(f.fileName.toString(), i) },
    val encoder: FakeEncoder = FakeEncoder(),
    /** Free bytes the disk reports to the export. */
    var freeBytes: Long = Long.MAX_VALUE,
    /** Called with every engine made, to inject faults. */
    var onEngine: (FakeEngine) -> Unit = {},
    /** Called with the jobs of every batch of finals. */
    var onJobs: (List<FrameJob>) -> Unit = {},
    /** Called with the engine id and the jobs of every batch of finals. */
    var onJobsBy: (String, List<FrameJob>) -> Unit = { _, _ -> },
    /** Called before every batch of previews is rendered; a test can hold the render here. */
    var onPreviews: suspend (List<FrameJob>) -> Unit = {},
    /** Gives the engine an approximation of exposure and white balance, but none of tint. */
    var approximate: Boolean = false,
    /** What the volume lookup of the card import finds. */
    var mountedVolumes: () -> List<Path> = { emptyList() },
    /** The photo formats the engine of an option can make; null means every format. */
    var onFinals: (PhotoFormat) -> Unit = {},
    /** The white balance scale of the engine with this id; null (the default) means the engine has none. */
    var scaleFor: (String) -> io.github.brianm998.keylapse.engine.WhiteBalanceScale? = { null },
    /** The camera colour lookup Re-create runs; may change the project or throw. */
    var cameraColour: suspend () -> io.github.brianm998.keylapse.core.whitebalance.CameraColour? = { null },
    /** Another program that makes the finals, when it is not the engine itself. */
    var finalsMaker: io.github.brianm998.keylapse.engine.FinalsMaker? = null,
    var formats: (io.github.brianm998.keylapse.verify.EngineOption) -> Set<PhotoFormat>? = { null },
) {
    val root: Path = createTempDirectory("keylapse-app-test")
    val source: Path = Files.createDirectories(root.resolve("photos"))
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    val reads = ArrayList<Int>()

    /** Stands in for Lightroom; it only counts how it is used. */
    val lightroom = FakeLightroomHost()
    var lightroomVersion = "16.1"

    /** Records what the end view asks to open; nothing real is ever opened. */
    val opener = RecordingOpener()

    val wiring = Wiring(
        opener = opener,
        lightroom = lightroom,
        metadata = {
            MetadataSource { files ->
                reads += files.size
                onRead(files)
                files.mapIndexedNotNull { i, f -> records(f, i) }
            }
        },
        facts = { facts },
        engineFor = { option, dir ->
            val inner = CheckableEngine(dir, FakeEngine(dir, id = option.engine.id, detection = Detection.Installed(version, Path.of("fake-engine"))).also(onEngine))
            object : RawEngine by inner {
                override suspend fun separateFinalsMaker() =
                    if (option.finalsProgram == io.github.brianm998.keylapse.verify.FinalsProgram.LIGHTROOM)
                        io.github.brianm998.keylapse.engine.FinalsMaker("adobe-lightroom", Detection.Installed(lightroomVersion, Path.of("fake-lightroom")))
                    else finalsMaker

                override fun whiteBalanceScale() = scaleFor(option.engine.id)

                override fun supportedFormats(): Set<PhotoFormat> = formats(option) ?: PhotoFormat.entries.toSet()

                override fun approximatePreview(): ApproximatePreview? = if (!approximate) null else {
                    val gains = LinearGainApproximation(
                        FakeEngine.EXPOSURE_KEY, FakeEngine.TEMPERATURE_KEY, FakeEngine.TINT_KEY,
                        mapOf(FakeEngine.EXPOSURE_KEY to 0.0, FakeEngine.TEMPERATURE_KEY to 5500.0, FakeEngine.TINT_KEY to 0.0),
                        1.0,
                    )
                    object : ApproximatePreview by gains {
                        override fun approximates(key: String) = key != FakeEngine.TINT_KEY && gains.approximates(key)
                    }
                }

                override suspend fun renderPreviews(jobs: List<FrameJob>, longEdge: Int): Flow<FrameResult> {
                    onPreviews(jobs)
                    return inner.renderPreviews(jobs, longEdge)
                }

                override suspend fun renderFinals(jobs: List<FrameJob>, format: PhotoFormat): Flow<FrameResult> {
                    onJobs(jobs)
                    onJobsBy(option.engine.id, jobs)
                    onFinals(format)
                    return inner.renderFinals(jobs, format)
                }
            }
        },
        verificationFolder = root.resolve("verification"),
        workBase = root.resolve("work"),
        recentFile = root.resolve("recent.txt"),
        projectBase = root.resolve("projects"),
        toolProblems = listOf(ToolProblem("RawTherapee", "RawTherapee was not found. It develops the raw photos.", "download it from rawtherapee.com")),
        verifier = { EngineVerifier(it, bitDepthBorder = 2) },
        encoder = encoder,
        disk = DiskSpace { freeBytes },
        volumes = object : io.github.brianm998.keylapse.platform.Volumes {
            override fun mounted(): List<Path> = mountedVolumes()
        },
    )
    val app = AppState(scope, saveFile = { file, p -> io.github.brianm998.keylapse.project.ProjectFile.save(file, p) })
    /** One refresh at a time: side by side, a newer one can replace the one a test waited for, and publish only later. */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val engines = EngineController(scope, wiring, app, Dispatchers.IO.limitedParallelism(1), cameraColour = { cameraColour() })
    val session = Session(scope, wiring, app, engines, batchSize = batchSize,
        ioContext = if (synchronousStatus) Dispatchers.Unconfined else Dispatchers.IO,
        statusDelayMillis = if (synchronousStatus) 0L else 3_000L)

    fun photos(vararg names: String) {
        for (n in names) source.resolve(n).writeText("raw $n")
    }

    /** A snapshot of names, sizes and times of the source folder, to prove nothing in it changed. */
    fun sourceSnapshot(): List<String> = Files.list(source).use { s ->
        s.map { "${it.fileName} ${Files.size(it)} ${Files.getLastModifiedTime(it).toMillis()} ${Files.isDirectory(it)}" }.sorted().toList()
    }

    fun close() {
        scope.cancelAndWait()
        root.toFile().deleteRecursively()
    }
}

class FakeLightroomHost : LightroomHost {
    override val messages = ProgramMessages()
    val runs = java.util.concurrent.atomic.AtomicInteger()
    val ended = java.util.concurrent.atomic.AtomicInteger()
    @Volatile var leftCatalog: Path? = null
    val opened = java.util.concurrent.CopyOnWriteArrayList<Path>()

    override suspend fun asOneRun(work: suspend () -> Unit) {
        runs.incrementAndGet()
        try { work() } finally { ended.incrementAndGet() }
    }

    override suspend fun cleanUpAfterCrash() = leftCatalog

    override suspend fun openCatalog(catalog: Path) { opened.add(catalog) }
}

/** A [io.github.brianm998.keylapse.platform.FileOpener] that only records, and fails with [problem] when that is set. */
class RecordingOpener : io.github.brianm998.keylapse.platform.FileOpener {
    val opened = java.util.concurrent.CopyOnWriteArrayList<Path>()
    val revealed = java.util.concurrent.CopyOnWriteArrayList<Path>()
    @Volatile var problem: String? = null

    override fun open(path: Path): String? { opened.add(path); return problem }

    override fun reveal(path: Path): String? { revealed.add(path); return problem }

    override val revealLabel = "Show in Finder"
}
