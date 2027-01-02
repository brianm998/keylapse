package io.github.brianm998.keylapse.engine.rawtherapee

import io.github.brianm998.keylapse.engine.*
import io.github.brianm998.keylapse.platform.*
import io.github.brianm998.keylapse.process.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.single
import kotlinx.coroutines.withContext
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import javax.imageio.ImageIO
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.io.path.extension
import kotlin.time.Duration.Companion.minutes

/** Each collection owns its scratch space. Checked outputs and render logs remain in [workDir]. */
@OptIn(ExperimentalPathApi::class)
class RawTherapeeEngine internal constructor(
    private val workDir: Path,
    private val executable: Path?,
    private val platform: Platform,
    private val program: (Path) -> List<String>,
    private val batchSize: Int,
) : RawEngine {
    constructor(
        workDir: Path = Platform.current().appDirs.cacheDir.resolve("rawtherapee"),
        executable: Path? = null,
    ) : this(workDir, executable, Platform.current(), { listOf(it.toString()) }, 24)

    override val id = "rawtherapee"

    override fun controls(version: String) = RawTherapeeControls.entries.forVersion(version)

    /** RawTherapee's exposure compensation is linear light, so the gain is 1.0; green is a multiplier. */
    override fun boostControls() = BoostControls("Vibrance/Pastels", "Exposure/Saturation")

    /** Fitted against real renders by `scripts/real-checks.sh --gain-fit`; Green is a multiplier, so its axis is a log. */
    override fun approximatePreview(): ApproximatePreview = LinearGainApproximation(
        "Compensation", "Temperature", "Green",
        mapOf("Compensation" to 0.0, "Temperature" to 5500.0, "Green" to 1.0),
        exposureGain = 1.0,
        tintAxis = { Math.log(it) },
        temperature = ColourResponse(LogSlopes(-0.0037, -0.0011, 0.0052), LogSlopes(-0.0047, -0.0006, 0.0043)),
        tint = ColourResponse(LogSlopes(-0.79, 0.39, -0.73), LogSlopes(-0.84, 0.34, -0.77)),
    )

    override fun whiteBalanceScale(): WhiteBalanceScale = RawTherapeeWhiteBalance()

    override fun candidateControls(version: String) = RawTherapeeControls.entries.forVersion(version, includeUntested = true)

    override suspend fun detect(): Detection = withContext(Dispatchers.IO) {
        try {
            val temp = Files.createTempDirectory("keylapse-rt-")
            try {
                discover(RawTherapeeCommand(temp, program))
            } finally {
                temp.deleteRecursively()
            }
        } catch (e: IOException) {
            Detection.Broken(e.toString())
        }
    }

    private fun discover(command: RawTherapeeCommand): Detection {
        val discovery = ToolDiscovery(platform.os, platform.tools, command.probe)
        return when (val result = discovery.find(Tool.RAWTHERAPEE, executable, System.getenv("PATH"))) {
            is ToolResult.Missing -> Detection.NotInstalled
            is ToolResult.Broken -> Detection.Broken("${result.path}: ${result.reason}")
            is ToolResult.Found -> Detection.Installed(result.version, result.path.toAbsolutePath())
        }
    }

    /** The program's file as it was when its version was read. A change to any part means a new look. */
    private data class Fingerprint(val path: Path, val size: Long, val modified: Long)

    private val cacheLock = Any()
    private var cached: Pair<Fingerprint, Detection.Installed>? = null

    /**
     * The version of one program file is read once per engine. Only a working result is kept, and it is
     * dropped when the file's path, size or modified time changes. Concurrent callers wait for one check.
     */
    private fun discoverCached(command: RawTherapeeCommand): Detection {
        val key = fingerprint() ?: return discover(command)
        synchronized(cacheLock) {
            cached?.let { (known, detection) -> if (known == key) return detection }
            val detection = discover(command)
            // Look again if the file changed while the check ran.
            cached = if (detection is Detection.Installed && detection.path == key.path && fingerprint() == key) key to detection else null
            return detection
        }
    }

    /** Finds the program without starting it. Null when there is nothing working to key on. */
    private fun fingerprint(): Fingerprint? = try {
        val locate = object : ToolEnvironment by RealToolEnvironment {
            override fun run(path: Path, args: List<String>) = ProbeOutput(0, "0")
        }
        val found = ToolDiscovery(platform.os, platform.tools, locate)
            .find(Tool.RAWTHERAPEE, executable, System.getenv("PATH")) as? ToolResult.Found
        found?.path?.toAbsolutePath()?.let {
            Fingerprint(it, Files.size(it), Files.getLastModifiedTime(it).toMillis())
        }
    } catch (e: IOException) {
        null
    }

    override suspend fun canOpen(sample: Path): OpenResult =
        when (val result = renderPreviews(listOf(FrameJob(sample, 0, emptyMap())), 512).single()) {
            is FrameResult.Failed -> OpenResult.Unsupported(result.reason)
            is FrameResult.Ok -> {
                Files.deleteIfExists(result.file)
                OpenResult.Ok
            }
        }

    override suspend fun renderPreviews(jobs: List<FrameJob>, longEdge: Int): Flow<FrameResult> {
        require(longEdge > 0)
        return render(jobs, longEdge, null)
    }

    override suspend fun renderFinals(jobs: List<FrameJob>, format: PhotoFormat) = render(jobs, null, format)

    override fun supportedFormats(): Set<PhotoFormat> = PhotoFormat.entries.toSet()

    private fun workingRoot(jobs: List<FrameJob>): Path {
        val root = workDir.toAbsolutePath().normalize()
        val existing = generateSequence(root) { it.parent }.first { Files.exists(it, NOFOLLOW_LINKS) }
        val real = existing.toRealPath().resolve(existing.relativize(root))
        val guard = SourceFolderGuard()
        guard.check(root.resolve("render"))
        guard.check(real.resolve("render"))
        val folders = jobs.flatMap { job ->
            val path = job.source.toAbsolutePath()
            listOfNotNull(path.parent, if (Files.isSymbolicLink(path)) path.toRealPath().parent else null)
        }
        for (folder in folders.distinct()) {
            if (Files.exists(folder) && real.startsWith(folder.toRealPath())) {
                throw SourceFolderViolation("Working directory inside source folder: $root")
            }
        }
        return Files.createDirectories(real)
    }

    private data class Input(val job: FrameJob, val raw: Path, val output: Path) {
        val sidecar: Path = raw.resolveSibling("${raw.fileName}.pp3")
    }

    /** [format] is null for previews, which are JPEGs no larger than [edge]. */
    private fun render(jobs: List<FrameJob>, edge: Int?, format: PhotoFormat?): Flow<FrameResult> = flow {
        if (jobs.isEmpty()) return@flow
        var completed = 0
        val tally = FinalsTally.current()
        try {
            val run = Files.createTempDirectory(workingRoot(jobs), "render-")
            val scratch = Files.createDirectory(run.resolve("scratch"))
            try {
                val command = RawTherapeeCommand(scratch, program)
                val detection = discoverCached(command)
                if (detection !is Detection.Installed) {
                    val reason = (detection as? Detection.Broken)?.reason ?: "RawTherapee is not installed"
                    for (job in jobs) emit(FrameResult.Failed(job.index, reason, false))
                    return@flow
                }
                val output = Files.createDirectory(scratch.resolve("out"))
                val fixed = command.arguments(detection.path, output, format)
                val inputs = jobs.mapIndexed { position, job ->
                    val stem = "frame-$position"
                    val raw = scratch.resolve("$stem.${job.source.extension}")
                    Input(job, raw, output.resolve(stem + "." + (format?.extension ?: "jpg")))
                }
                val dimensions = Dimensions(edge, format)
                val batches = batchArguments(inputs, { it.raw.toString() }, fixed, maxCount = batchSize)
                for ((number, batch) in batches.withIndex()) {
                    val results = renderBatch(batch, detection.version, edge, command, fixed, run, number, dimensions, tally)
                    for (result in results) {
                        emit(result)
                        completed++
                    }
                }
            } finally {
                scratch.deleteRecursively()
            }
        } catch (e: IOException) {
            for (job in jobs.drop(completed)) emit(FrameResult.Failed(job.index, e.toString(), true))
        } catch (e: IllegalArgumentException) {
            for (job in jobs.drop(completed)) emit(FrameResult.Failed(job.index, e.toString(), false))
        }
    }.flowOn(Dispatchers.IO)

    private suspend fun renderBatch(
        batch: List<Input>,
        version: String,
        edge: Int?,
        command: RawTherapeeCommand,
        fixed: List<String>,
        run: Path,
        number: Int,
        dimensions: Dimensions,
        tally: FinalsTally,
    ): List<FrameResult> {
        val results = mutableMapOf<Input, FrameResult>()
        for (input in batch) {
            currentCoroutineContext().ensureActive()
            try {
                val pp3 = Pp3Writer.write(version, input.job.settings, edge)
                platform.cloner.clone(input.job.source.toAbsolutePath(), input.raw)
                Files.writeString(input.sidecar, pp3)
            } catch (e: IOException) {
                results[input] = FrameResult.Failed(input.job.index, e.toString(), true)
            } catch (e: IllegalArgumentException) {
                results[input] = FrameResult.Failed(input.job.index, e.toString(), false)
            }
        }
        val ready = batch.filterNot { it in results }
        if (ready.isNotEmpty()) {
            val spec = ProcessSpec(
                fixed + ready.map { it.raw.toString() }, command.directory, command.environment,
                totalTimeout = 30.minutes, stallTimeout = 3.minutes,
                progressProbe = {
                    tally.finished(FinalsTally.behindNewest(ready) { outputTime(it.output) }.map { it.job.index })
                    ready.sumOf { it.output.toFile().length() }
                },
            )
            val result = JobLog(run.resolve("batch-$number.log")).use { log ->
                ProcessRunner().run(spec, log) {
                    for (input in ready) {
                        results[input] = dimensions.check(input, run)
                    }
                    tally.finished(results.values.filterIsInstance<FrameResult.Ok>().map { it.index })
                    val failed = results.values.filterIsInstance<FrameResult.Failed>()
                    if (failed.isEmpty()) Verdict.Accepted else Verdict.Rejected(failed.first().reason)
                }
            }
            if (result.ending != Ending.EXITED) {
                for (input in ready) {
                    results[input] = FrameResult.Failed(input.job.index, result.startError ?: result.ending.name, true)
                }
            }
        }
        for (input in batch) {
            Files.deleteIfExists(input.sidecar)
            Files.deleteIfExists(input.raw)
        }
        return batch.map { results.getValue(it) }
    }

    private fun outputTime(file: Path): Long? = try {
        if (Files.isRegularFile(file, NOFOLLOW_LINKS)) Files.getLastModifiedTime(file).toMillis() else null
    } catch (e: IOException) {
        null
    }

    /** The first valid output establishes the size for this collection, including later batches. */
    private class Dimensions(private val edge: Int?, private val format: PhotoFormat?) {
        private var expected: ImageInfo? = null

        fun check(input: Input, run: Path): FrameResult {
            val index = input.job.index
            val file = input.output
            fun failed(reason: String) = FrameResult.Failed(index, reason, true)
            if (!Files.isRegularFile(file, NOFOLLOW_LINKS)) return failed("Missing output: ${file.fileName}")
            try {
                val info = if (format?.imageFormat == ImageFormat.TIFF) {
                    // -t requests uncompressed, interleaved RGB. Check each strip without decoding pixels.
                    val tiff = TiffReader.readInfo(file)
                    if (tiff.bitsPerSample != format.bitsPerSample || tiff.channels != 3 || tiff.compression != 1 || tiff.planar) {
                        return failed("Expected an uncompressed ${format.bitsPerSample}-bit RGB TIFF")
                    }
                    val bytesPerPixel = 3 * format.bitsPerSample / 8
                    var remaining = tiff.height
                    for (bytes in tiff.stripByteCounts) {
                        val rows = minOf(remaining, tiff.rowsPerStrip)
                        if (bytes / bytesPerPixel / tiff.width < rows) return failed("Incomplete TIFF strip")
                        remaining -= rows
                    }
                    ImageInfo(ImageFormat.TIFF, tiff.width, tiff.height, format.bitsPerSample, 3)
                } else {
                    val jpeg = when (val probe = OutputProbe.probe(file)) {
                        is ProbeResult.Invalid -> return failed(probe.reason)
                        is ProbeResult.Ok -> probe.info
                    }
                    if (jpeg.format != ImageFormat.JPEG || jpeg.bitsPerSample != 8 || jpeg.channels != 3 ||
                        (edge != null && maxOf(jpeg.width, jpeg.height) > edge) || ImageIO.read(file.toFile()) == null
                    ) return failed("Expected an 8-bit RGB JPEG" + (edge?.let { " within $it pixels" } ?: "") + ": $jpeg")
                    jpeg
                }
                if (minOf(info.width, info.height) < 2 || maxOf(info.width, info.height) > 65535) {
                    return failed("Implausible image: $info")
                }
                if (expected != null && info != expected) return failed("Inconsistent size: $info, expected $expected")
                val saved = Files.move(file, run.resolve(file.fileName))
                expected = info
                return FrameResult.Ok(index, saved, bitsVerified = false)
            } catch (e: IOException) {
                return failed(e.toString())
            }
        }
    }
}
