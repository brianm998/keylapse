package io.github.brianm998.keylapse.render

import io.github.brianm998.keylapse.engine.*
import io.github.brianm998.keylapse.video.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flow
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

/**
 * Collect on an IO dispatcher. The factory binds one engine to a fresh output directory
 * for this collection. It must write its finals there, including on individual retries.
 */
class FinalRender(
    private val engineFor: (Path) -> RawEngine,
    private val encoder: RenderEncoder,
    private val disk: DiskSpace = DiskSpace.SYSTEM,
    /** The engine version the render started with. When set, it is checked before every chunk. */
    private val lockedVersion: String? = null,
    /** 16 normally; 8 only for an engine whose output is labelled "8-bit final". */
    private val finalBits: Int = 16,
) {
    init {
        require(finalBits == 16 || finalBits == 8) { "finalBits must be 16 or 8" }
    }

    fun render(plan: ChunkPlan, rate: FrameRate, output: Path): Flow<RenderEvent> = flow {
        val parent = output.toAbsolutePath().parent.toRealPath()
        val target = parent.resolve(output.fileName)
        for (source in plan.jobs.map { it.source.toAbsolutePath().parent }.distinct()) {
            require(!parent.startsWith(source.toRealPath())) { "Choose an output outside the source folder: $source" }
        }
        require(Files.notExists(target, NOFOLLOW_LINKS)) { "Cannot replace $target" }
        val required = DiskSpace.requiredBytes(plan)
        val free = disk.availableBytes(parent)
        require(free >= required) {
            "Insufficient disk space in $parent: need $required bytes for one TIFF chunk, segments and movie, $free available"
        }

        val run = Files.createTempDirectory(parent, ".keylapse-")
        emit(RenderEvent.Started(run, plan.jobs.size, required))
        val rawOutput = Files.createDirectory(run.resolve("engine"))
        val engine = engineFor(rawOutput)
        val missing = mutableListOf<MissingFrame>()
        val segments = mutableListOf<Segment>()
        var reference: ImageInfo? = null
        for ((number, jobs) in plan.chunks.withIndex()) {
            lockedVersion?.let { checkVersion(engine, it) }
            val name = "segment" + number.toString().padStart(4, '0')
            val directory = Files.createDirectory(run.resolve(name))
            val batch = attempt(engine, jobs)
            val numbering = ImageSequence(directory, "f%03d.tif", 0, jobs.size)
            var accepted = 0
            for (job in jobs) {
                currentCoroutineContext().ensureActive()
                var frame = inspect(batch.getValue(job.index), rawOutput, reference)
                if (frame is Rejected) {
                    emit(RenderEvent.Retrying(job.source, frame.reason))
                    val retry = attempt(engine, listOf(job))
                    frame = inspect(retry.getValue(job.index), rawOutput, reference)
                }
                when (frame) {
                    is Rejected -> {
                        val problem = MissingFrame(job.index, job.source, frame.reason)
                        missing.add(problem)
                        emit(RenderEvent.Skipped(problem))
                    }
                    is Valid -> {
                        if (reference == null) reference = frame.info
                        Files.move(frame.file, numbering.file(accepted++))
                    }
                }
            }
            if (accepted == 0) continue
            val images = numbering.copy(count = accepted)
            val file = run.resolve("$name.mov")
            val expected = checkNotNull(reference).video(rate, images.count)
            verify(encoder.encode(images, expected, file), file, expected)
            currentCoroutineContext().ensureActive()
            images.all.forEach(Files::delete)
            segments.add(Segment(file, images.count))
            emit(RenderEvent.SegmentReady(file, images.count))
        }

        if (segments.isEmpty()) {
            emit(RenderEvent.Incomplete(null, missing))
            return@flow
        }
        val movie = run.resolve(if (missing.isEmpty()) "joined.mov" else "incomplete.mov")
        val expected = checkNotNull(reference).video(rate, segments.sumOf { it.frames })
        verify(encoder.join(segments, expected, movie), movie, expected)
        currentCoroutineContext().ensureActive()
        if (missing.isEmpty()) {
            Files.move(movie, target)
            emit(RenderEvent.Complete(output))
        } else {
            emit(RenderEvent.Incomplete(movie, missing))
        }
    }.catch { error ->
        if (error is CancellationException || error !is Exception) throw error
        emit(RenderEvent.Failed(error.message ?: error.javaClass.simpleName))
    }

    /** Stops the render when the installed engine is no longer the version it started with. */
    private suspend fun checkVersion(engine: RawEngine, locked: String) {
        val now = when (val d = engine.detect()) {
            is Detection.Installed -> d.version
            Detection.NotInstalled -> "not installed"
            is Detection.Broken -> "not working (${d.reason})"
        }
        check(now == locked) {
            "The ${engine.id} engine changed from version $locked to $now during the render. " +
                "Frames from two versions are never mixed, so the render was stopped. Render again from the start."
        }
    }

    private fun ImageInfo.video(rate: FrameRate, count: Int) =
        ExpectedVideo(VideoProfile.PRORES_422_HQ, width, height, rate, count)

    private fun verify(outcome: VideoOutcome, file: Path, expected: ExpectedVideo) {
        when (outcome) {
            is VideoOutcome.Failed -> throw IOException(outcome.reason)
            is VideoOutcome.Done -> {
                check(outcome.file == file && Files.isRegularFile(file, NOFOLLOW_LINKS) && Files.size(file) > 0) {
                    "Missing or empty video: $file"
                }
                val errors = ProbeParser.mismatches(outcome.info, expected)
                check(errors.isEmpty()) { "$file failed verification: ${errors.joinToString()}" }
            }
        }
    }

    /** Preserve results already received if the engine stops partway through a batch. */
    private suspend fun attempt(engine: RawEngine, jobs: List<FrameJob>): Map<Int, FrameResult> {
        val results = mutableMapOf<Int, FrameResult>()
        val reason = try {
            currentCoroutineContext().ensureActive()
            engine.renderFinals(jobs).collect { results[it.index] = it }
            "Engine returned no result"
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            e.message ?: e.javaClass.simpleName
        }
        return results.withDefault { FrameResult.Failed(it, reason, retryable = true) }
    }

    private sealed interface Inspection
    private data class Rejected(val reason: String) : Inspection
    private data class Valid(val file: Path, val info: ImageInfo) : Inspection

    private fun inspect(result: FrameResult, directory: Path, reference: ImageInfo?): Inspection {
        if (result is FrameResult.Failed) return Rejected(result.reason)
        val file = (result as FrameResult.Ok).file
        if (!Files.isRegularFile(file, NOFOLLOW_LINKS)) return Rejected("Missing TIFF: ${file.fileName}")
        val real = try {
            file.toRealPath()
        } catch (e: IOException) {
            return Rejected("Cannot open TIFF: ${e.message}")
        }
        if (!real.startsWith(directory)) return Rejected("TIFF outside engine directory")
        val probe = OutputProbe.probe(real)
        if (probe is ProbeResult.Invalid) return Rejected(probe.reason)
        val info = (probe as ProbeResult.Ok).info
        if (info.format != ImageFormat.TIFF || info.channels != 3 || info.bitsPerSample != finalBits) {
            return Rejected("Expected a $finalBits-bit RGB TIFF, got $info")
        }
        if (reference != null && info != reference) {
            return Rejected("Size ${info.width}x${info.height}, expected ${reference.width}x${reference.height}")
        }
        return Valid(real, info)
    }
}
