package io.github.brianm998.keylapse.engine.adobe

import io.github.brianm998.keylapse.engine.FrameResult
import io.github.brianm998.keylapse.engine.ImageFormat
import io.github.brianm998.keylapse.engine.OutputProbe
import io.github.brianm998.keylapse.engine.ProbeResult
import io.github.brianm998.keylapse.process.Ending
import io.github.brianm998.keylapse.process.JobLog
import io.github.brianm998.keylapse.process.ProcessRunner
import io.github.brianm998.keylapse.process.ProcessSpec
import io.github.brianm998.keylapse.process.Verdict
import io.github.brianm998.keylapse.process.batchArguments
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageWriteParam
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/** One staged raw copy for the converter. [raw] is a file in the working folder, never the user's file. */
data class DngFrame(val index: Int, val raw: Path)

/** What to make from the converter's full-size JPEG. */
sealed interface DngOutput {
    /** A JPEG with the long side at most [longEdge]. */
    data class Preview(val longEdge: Int) : DngOutput {
        init {
            require(longEdge > 0) { "longEdge must be positive" }
        }
    }

    /** A full-size 8-bit RGB TIFF, labelled [DngConverter.EIGHT_BIT_LABEL]. */
    data object EightBitFinal : DngOutput
}

/**
 * Runs Adobe DNG Converter in chunks and turns its previews into JPEGs or 8-bit TIFFs
 * (docs/technical-guide.md section 4) [TESTED].
 *
 * The converter exits with 0 on failure and can hang, so the exit code is never believed: a frame is
 * good only when its DNG exists, the output has no `Failed to convert` line for it, and the full-size
 * JPEG extracted with ExifTool opens and has plausible size. A converter without progress (no output
 * and no growing files) for [stallTimeout] is ended by the process runner, which only ends processes it
 * started. Frames left unfinished are retried once, in one batch.
 */
class DngConverter(
    private val converter: List<String>,
    private val exiftool: List<String>,
    private val runner: ProcessRunner = ProcessRunner(),
    private val batchSize: Int = 25,
    private val stallTimeout: Duration = 3.minutes,
    private val totalTimeout: Duration = 60.minutes,
) {
    init {
        require(converter.isNotEmpty() && exiftool.isNotEmpty())
        require(batchSize > 0)
    }

    /** Renders [frames] into [resultDir], returning one result per frame in the order given. */
    suspend fun render(frames: List<DngFrame>, output: DngOutput, work: Path, resultDir: Path): List<FrameResult> {
        Files.createDirectories(resultDir)
        val results = LinkedHashMap<DngFrame, FrameResult>()
        var pending = frames
        for (attempt in 1..2) {
            if (pending.isEmpty()) break
            val unfinished = ArrayList<DngFrame>()
            val batches = batchArguments(pending, { it.raw.toString() }, converter + FIXED_FLAGS + listOf("-d", work.toString()), maxCount = batchSize)
            for ((number, batch) in batches.withIndex()) {
                currentCoroutineContext().ensureActive()
                for ((frame, result) in runBatch(batch, output, work, resultDir, "attempt$attempt-batch$number")) {
                    // Only a frame the converter never reported on is worth another go.
                    if (result is FrameResult.Failed && result.retryable && attempt == 1) unfinished += frame else results[frame] = result
                }
            }
            pending = unfinished
        }
        return frames.map { results[it] ?: FrameResult.Failed(it.index, "DNG Converter did not finish the frame", true) }
    }

    private suspend fun runBatch(batch: List<DngFrame>, output: DngOutput, work: Path, resultDir: Path, name: String): Map<DngFrame, FrameResult> {
        val dngDir = Files.createDirectories(work.resolve("dng"))
        for (frame in batch) Files.deleteIfExists(dngOf(frame, dngDir))
        val spec = ProcessSpec(
            converter + FIXED_FLAGS + listOf("-d", dngDir.toString()) + batch.map { it.raw.toString() },
            work, totalTimeout = totalTimeout, stallTimeout = stallTimeout,
            progressProbe = { batch.map { sizeOf(dngOf(it, dngDir)) } },
        )
        val result = JobLog(work.resolve("$name.log")).use { log ->
            runner.run(spec, log) { Verdict.Accepted }.also { log.flush() }
        }
        // Read the whole log: the tail keeps only the last lines.
        val errors = failedNames(work.resolve("$name.log"))
        val out = LinkedHashMap<DngFrame, FrameResult>()
        val rejected = result.startError
        if (rejected != null) return batch.associateWith { FrameResult.Failed(it.index, "Could not start DNG Converter: $rejected", false) }
        for (frame in batch) {
            val dng = dngOf(frame, dngDir)
            val raw = frame.raw.fileName.toString()
            out[frame] = when {
                raw in errors -> FrameResult.Failed(frame.index, "DNG Converter reported: Failed to convert '$raw'", false)
                !Files.isRegularFile(dng, NOFOLLOW_LINKS) || Files.size(dng) == 0L ->
                    FrameResult.Failed(frame.index, "No DNG for $raw" + if (result.ending != Ending.EXITED) " (${result.ending})" else "", true)
                else -> finish(frame, dng, output, work, resultDir, name)
            }
        }
        return out
    }

    /** Extracts the full-size JPEG, checks it, makes the output, then deletes the DNG (only after the checks). */
    private suspend fun finish(frame: DngFrame, dng: Path, output: DngOutput, work: Path, resultDir: Path, name: String): FrameResult {
        fun failed(reason: String, retryable: Boolean = false) = FrameResult.Failed(frame.index, reason, retryable)
        val jpgDir = Files.createDirectories(work.resolve("jpg"))
        val jpg = jpgDir.resolve(dng.fileName.toString().substringBeforeLast('.') + ".jpg")
        Files.deleteIfExists(jpg)
        val spec = ProcessSpec(
            exiftool + listOf("-b", "-JpgFromRaw", "-w", jpgDir.resolve("%f.jpg").toString(), dng.toString()),
            work, totalTimeout = 2.minutes, stallTimeout = 1.minutes,
        )
        val run = JobLog(work.resolve("$name-exiftool-${frame.index}.log")).use { log -> runner.run(spec, log) { Verdict.Accepted } }
        if (!run.accepted) return failed("ExifTool did not finish for ${dng.fileName}: ${run.ending}", true)
        try {
            val info = when (val probe = OutputProbe.probe(jpg)) {
                is ProbeResult.Invalid -> return failed("No usable preview in ${dng.fileName}: ${probe.reason}")
                is ProbeResult.Ok -> probe.info
            }
            if (info.format != ImageFormat.JPEG || info.bitsPerSample != 8 || info.channels != 3) return failed("Preview is not an 8-bit RGB JPEG: $info")
            val image = ImageIO.read(jpg.toFile()) ?: return failed("The preview JPEG cannot be decoded")
            if (image.width != info.width || image.height != info.height) return failed("The preview JPEG does not match its header")
            val target = when (output) {
                is DngOutput.Preview -> resultDir.resolve("frame-${frame.index}.jpg").also { writeJpeg(shrink(image, output.longEdge), it) }
                DngOutput.EightBitFinal -> resultDir.resolve("frame-${frame.index}.tif").also { writeTiff(image, it) }
            }
            val check = OutputProbe.probe(target)
            if (check is ProbeResult.Invalid) return failed("Output failed its check: ${check.reason}")
            Files.deleteIfExists(dng)
            Files.deleteIfExists(jpg)
            return FrameResult.Ok(frame.index, target, bitsVerified = false, label = if (output == DngOutput.EightBitFinal) EIGHT_BIT_LABEL else null)
        } catch (e: IOException) {
            return failed(e.toString(), true)
        }
    }

    private fun dngOf(frame: DngFrame, dir: Path) = dir.resolve(frame.raw.fileName.toString().substringBeforeLast('.') + ".dng")

    private fun sizeOf(path: Path): Long = try { Files.size(path) } catch (e: IOException) { -1L }

    companion object {
        const val EIGHT_BIT_LABEL = "8-bit final"
        private val FIXED_FLAGS = listOf("-mp", "-c", "-p2")
        private val FAILURE = Regex("""\*\*\* Error: Failed to convert '([^']*)'""")

        /** Names the converter said it failed on. The GPU warning and other lines are ignored. */
        fun failedNames(log: Path): Set<String> =
            Files.readAllLines(log).mapNotNull { FAILURE.find(it)?.groupValues?.get(1) }.toSet()

        /** Scales down so the long side is at most [longEdge]; never scales up. */
        fun shrink(image: BufferedImage, longEdge: Int): BufferedImage {
            val long = maxOf(image.width, image.height)
            if (long <= longEdge) return toRgb(image)
            val factor = longEdge.toDouble() / long
            val w = maxOf(1, Math.round(image.width * factor).toInt())
            val h = maxOf(1, Math.round(image.height * factor).toInt())
            var current = toRgb(image)
            // Halve while far above the target, so the result is smooth.
            while (current.width / 2 >= w && current.height / 2 >= h) current = scale(current, current.width / 2, current.height / 2)
            return scale(current, w, h)
        }

        private fun toRgb(image: BufferedImage): BufferedImage =
            if (image.type == BufferedImage.TYPE_INT_RGB) image else scale(image, image.width, image.height)

        private fun scale(image: BufferedImage, w: Int, h: Int): BufferedImage {
            val out = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
            val g = out.createGraphics()
            try {
                g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC)
                g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
                g.drawImage(image, 0, 0, w, h, null)
            } finally {
                g.dispose()
            }
            return out
        }

        private fun writeJpeg(image: BufferedImage, target: Path) {
            val writer = ImageIO.getImageWritersByFormatName("jpg").next()
            val param = writer.defaultWriteParam.apply {
                compressionMode = ImageWriteParam.MODE_EXPLICIT
                compressionQuality = 0.92f
            }
            Files.newOutputStream(target).use { stream ->
                ImageIO.createImageOutputStream(stream).use { out ->
                    writer.output = out
                    writer.write(null, IIOImage(toRgb(image), null, null), param)
                }
            }
            writer.dispose()
        }

        /** A full-size 8-bit TIFF. The 8-bit class is allowed here only because this route is labelled 8-bit. */
        private fun writeTiff(image: BufferedImage, target: Path) {
            if (!ImageIO.write(toRgb(image), "tiff", target.toFile())) throw IOException("No TIFF writer available")
        }
    }
}
