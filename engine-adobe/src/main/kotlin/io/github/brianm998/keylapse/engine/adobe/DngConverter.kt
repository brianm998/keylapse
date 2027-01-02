package io.github.brianm998.keylapse.engine.adobe

import io.github.brianm998.keylapse.engine.FinalsTally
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
import java.nio.file.StandardCopyOption
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageTypeSpecifier
import javax.imageio.ImageWriteParam
import javax.imageio.ImageWriter
import javax.imageio.metadata.IIOMetadata
import javax.imageio.metadata.IIOMetadataNode
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * One staged raw copy for the converter. [raw] is a file in the working folder, never the user's file.
 * [fromProxy] is true when it is a copy of a proxy DNG: only then may a preview be taken from `PreviewImage`.
 */
data class DngFrame(val index: Int, val raw: Path, val fromProxy: Boolean = false)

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

    /**
     * The converter's own full-size JPEG, labelled [DngConverter.EIGHT_BIT_LABEL]. It is moved into place unchanged,
     * unless the camera was turned: then it has to be turned upright and compressed once more.
     */
    data object JpegFinal : DngOutput
}

/**
 * Runs Adobe DNG Converter in chunks and turns its previews into JPEGs or 8-bit TIFFs
 * (docs/technical-guide.md section 4) [TESTED].
 *
 * The converter exits with 0 on failure and can hang, so the exit code is never believed: a frame is
 * good only when its DNG exists, the output has no `Failed to convert` line for it, and the full-size
 * JPEG extracted with ExifTool opens and has plausible size. A converter without progress (no output
 * and no growing files) for [stallTimeout] is ended by the process runner, which only ends processes it
 * started. Frames left unfinished are retried once, each on its own, so a bad frame cannot fail its neighbours.
 *
 * A source the converter rejects outright (unsupported type, or missing) makes it exit before converting
 * anything in the batch [TESTED: 19.1, Apple silicon, macOS 27.2]. That frame fails and the rest run again.
 * A damaged file of a supported type fails alone [TESTED: same].
 *
 * The JPEG inside the DNG ignores the camera's orientation, so every output is turned upright here ([DngOrientation]).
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
        val tally = FinalsTally.current()
        val results = LinkedHashMap<DngFrame, FrameResult>()
        val unfinished = ArrayList<DngFrame>()
        val batches = batchArguments(frames, { it.raw.toString() }, converter + FIXED_FLAGS + listOf("-d", work.toString()), maxCount = batchSize)
        for ((number, batch) in batches.withIndex()) {
            for ((frame, result) in runBatch(batch, output, work, resultDir, "attempt1-batch$number", tally).results) {
                // Only a frame the converter never reported on is worth another go.
                if (result is FrameResult.Failed && result.retryable) unfinished += frame
                results[frame] = result
            }
        }
        var stallsInARow = 0
        for ((number, frame) in unfinished.withIndex()) {
            // A converter that hangs on every frame would otherwise cost one stall timeout per frame.
            if (stallsInARow == MAX_STALLS_IN_A_ROW) break
            val run = runBatch(listOf(frame), output, work, resultDir, "attempt2-batch$number", tally)
            results += run.results
            stallsInARow = if (run.stalled) stallsInARow + 1 else 0
        }
        return frames.map { results.getValue(it) }
    }

    private class BatchRun(val results: Map<DngFrame, FrameResult>, val stalled: Boolean)

    /** Runs [batch], and again without each source the converter refuses, because one refusal stops the whole batch. */
    private suspend fun runBatch(batch: List<DngFrame>, output: DngOutput, work: Path, resultDir: Path, name: String, tally: FinalsTally): BatchRun {
        val refused = LinkedHashMap<DngFrame, FrameResult>()
        while (true) {
            currentCoroutineContext().ensureActive()
            val rest = batch - refused.keys
            if (rest.isEmpty()) return BatchRun(refused, false)
            val log = if (refused.isEmpty()) name else "$name-without${refused.size}"
            val run = runOnce(rest, output, work, resultDir, log, tally)
            val names = refusedNames(work.resolve("$log.log"))
            val bad = rest.filter { it.raw.fileName.toString() in names && run.results[it] !is FrameResult.Ok }
            if (bad.isEmpty()) return BatchRun(refused + run.results, run.stalled)
            for (frame in bad) {
                refused[frame] = FrameResult.Failed(frame.index, "DNG Converter does not accept the file ${frame.raw.fileName}", false)
            }
        }
    }

    private suspend fun runOnce(batch: List<DngFrame>, output: DngOutput, work: Path, resultDir: Path, name: String, tally: FinalsTally): BatchRun {
        val dngDir = Files.createDirectories(work.resolve("dng"))
        for (frame in batch) Files.deleteIfExists(dngOf(frame, dngDir))
        val spec = ProcessSpec(
            converter + FIXED_FLAGS + listOf("-d", dngDir.toString()) + batch.map { it.raw.toString() },
            work, totalTimeout = totalTimeout, stallTimeout = stallTimeout,
            progressProbe = {
                tally.finished(FinalsTally.behindNewest(batch) { dngTime(dngOf(it, dngDir)) }.map { it.index })
                batch.map { sizeOf(dngOf(it, dngDir)) }
            },
        )
        val result = JobLog(work.resolve("$name.log")).use { log ->
            runner.run(spec, log) { Verdict.Accepted }.also { log.flush() }
        }
        // Read the whole log: the tail keeps only the last lines.
        val errors = failedNames(work.resolve("$name.log"))
        val out = LinkedHashMap<DngFrame, FrameResult>()
        val rejected = result.startError
        if (rejected != null) {
            return BatchRun(batch.associateWith { FrameResult.Failed(it.index, "Could not start DNG Converter: $rejected", false) }, false)
        }
        val ready = batch.filter { frame ->
            val dng = dngOf(frame, dngDir)
            frame.raw.fileName.toString() !in errors && Files.isRegularFile(dng, NOFOLLOW_LINKS) && Files.size(dng) > 0L
        }
        // Extraction follows, so the display count may reach the batch size a little early.
        tally.finished(ready.map { it.index })
        // One ExifTool start for the whole batch; a frame without a JPEG afterwards gets a call of its own in finish.
        val jpgDir = Files.createDirectories(work.resolve("jpg"))
        extractJpegs(ready.map { dngOf(it, dngDir) }, jpgDir, work, "$name-exiftool")
        // From an 8x proxy the converter writes no JpgFromRaw; the picture is in PreviewImage [TESTED: 19.1, see the guide].
        // Only a proxy preview may use it: for a full raw PreviewImage is a 1024 px picture, so that frame must fail.
        // One more call for all such frames, not one each.
        if (output is DngOutput.Preview) {
            val missing = ready.filter { it.fromProxy && !Files.isRegularFile(jpgOf(dngOf(it, dngDir), jpgDir), NOFOLLOW_LINKS) }
            if (missing.isNotEmpty()) {
                extractJpegs(missing.map { dngOf(it, dngDir) }, jpgDir, work, "$name-exiftool-preview", tag = "PreviewImage")
            }
        }
        for (frame in batch) {
            val dng = dngOf(frame, dngDir)
            val raw = frame.raw.fileName.toString()
            out[frame] = when {
                raw in errors -> FrameResult.Failed(frame.index, "DNG Converter reported: Failed to convert '$raw'", false)
                frame !in ready ->
                    FrameResult.Failed(frame.index, "No DNG for $raw" + if (result.ending != Ending.EXITED) " (${result.ending})" else "", true)
                else -> finish(frame, dng, output, work, resultDir, name)
            }
        }
        return BatchRun(out, result.ending == Ending.STALLED)
    }

    private fun dngTime(dng: Path): Long? = try {
        if (Files.isRegularFile(dng, NOFOLLOW_LINKS)) Files.getLastModifiedTime(dng).toMillis() else null
    } catch (e: IOException) {
        null
    }

    private fun jpgOf(dng: Path, jpgDir: Path) = jpgDir.resolve(dng.fileName.toString().substringBeforeLast('.') + ".jpg")

    /**
     * Runs ExifTool over [dngs], as few starts as the command length and count allow. The result is not
     * believed: callers look for each JPEG. Returns whether every call finished.
     */
    private suspend fun extractJpegs(dngs: List<Path>, jpgDir: Path, work: Path, logName: String, tag: String = "JpgFromRaw"): Boolean {
        if (dngs.isEmpty()) return true
        for (dng in dngs) Files.deleteIfExists(jpgOf(dng, jpgDir))
        val fixed = exiftool + listOf("-b", "-$tag", "-w", jpgDir.resolve("%f.jpg").toString())
        var finished = true
        for ((number, group) in batchArguments(dngs, { it.toString() }, fixed).withIndex()) {
            val spec = ProcessSpec(
                fixed + group.map { it.toString() }, work,
                totalTimeout = 2.minutes + 10.seconds * group.size, stallTimeout = 1.minutes + 10.seconds * group.size,
            )
            val suffix = if (dngs.size == 1 && group.size == 1) "" else "-$number"
            val run = JobLog(work.resolve("$logName$suffix.log")).use { log -> runner.run(spec, log) { Verdict.Accepted } }
            if (!run.accepted) finished = false
        }
        return finished
    }

    /** Extracts the full-size JPEG, checks it, makes the output, then deletes the DNG (only after the checks). */
    private suspend fun finish(frame: DngFrame, dng: Path, output: DngOutput, work: Path, resultDir: Path, name: String): FrameResult {
        fun failed(reason: String, retryable: Boolean = false) = FrameResult.Failed(frame.index, reason, retryable)
        val jpgDir = Files.createDirectories(work.resolve("jpg"))
        val jpg = jpgOf(dng, jpgDir)
        if (!Files.isRegularFile(jpg, NOFOLLOW_LINKS)) {
            // The shared call left nothing for this frame: try it alone, so one bad DNG cannot fail its neighbours.
            if (!extractJpegs(listOf(dng), jpgDir, work, "$name-exiftool-${frame.index}")) {
                return failed("ExifTool did not finish for ${dng.fileName}", true)
            }
        }
        try {
            val info = when (val probe = OutputProbe.probe(jpg)) {
                is ProbeResult.Invalid -> return failed("No usable preview in ${dng.fileName}: ${probe.reason}")
                is ProbeResult.Ok -> probe.info
            }
            if (info.format != ImageFormat.JPEG || info.bitsPerSample != 8 || info.channels != 3) return failed("Preview is not an 8-bit RGB JPEG: $info")
            val image = ImageIO.read(jpg.toFile()) ?: return failed("The preview JPEG cannot be decoded")
            if (image.width != info.width || image.height != info.height) return failed("The preview JPEG does not match its header")
            val orientation = try {
                DngOrientation.read(dng)
            } catch (e: IOException) {
                return failed("Cannot read the orientation in ${dng.fileName}: ${e.message}")
            }
            val target = when (output) {
                is DngOutput.Preview -> resultDir.resolve("frame-${frame.index}.jpg").also {
                    writeJpeg(DngOrientation.upright(shrink(image, output.longEdge), orientation), it)
                }
                DngOutput.EightBitFinal -> resultDir.resolve("frame-${frame.index}.tif").also {
                    writeTiff(DngOrientation.upright(toRgb(image), orientation), it)
                }
                DngOutput.JpegFinal -> resultDir.resolve("frame-${frame.index}.jpg").also {
                    // An upright photo is never compressed again: the extracted file itself is the final.
                    if (orientation == DngOrientation.UPRIGHT) Files.move(jpg, it, StandardCopyOption.REPLACE_EXISTING)
                    else writeJpeg(DngOrientation.upright(toRgb(image), orientation), it, FINAL_JPEG_QUALITY, fullColour = true)
                }
            }
            val check = OutputProbe.probe(target)
            if (check is ProbeResult.Invalid) return failed("Output failed its check: ${check.reason}")
            Files.deleteIfExists(dng)
            Files.deleteIfExists(jpg)
            return FrameResult.Ok(frame.index, target, bitsVerified = false, label = if (output is DngOutput.Preview) null else EIGHT_BIT_LABEL)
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
        private val REFUSAL = Regex("""\*\*\* Error: (?:Not a supported|Invalid) source file: "(.*)" \*\*\*""")
        private const val MAX_STALLS_IN_A_ROW = 3
        private const val PREVIEW_JPEG_QUALITY = 0.92f

        /** For a turned JPEG final, which is compressed a second time: high enough that it does not show. */
        private const val FINAL_JPEG_QUALITY = 0.98f

        /** Names the converter said it failed on. The GPU warning and other lines are ignored. */
        fun failedNames(log: Path): Set<String> =
            Files.readAllLines(log).mapNotNull { FAILURE.find(it)?.groupValues?.get(1) }.toSet()

        /** File names of the sources the converter refused before converting anything. It names the first one only. */
        fun refusedNames(log: Path): Set<String> =
            Files.readAllLines(log).mapNotNull { REFUSAL.find(it)?.groupValues?.get(1)?.substringAfterLast('/') }.toSet()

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

        /** [fullColour] keeps the colour at full resolution (4:4:4), as the converter's own JPEG does; Java's default halves it. */
        private fun writeJpeg(image: BufferedImage, target: Path, quality: Float = PREVIEW_JPEG_QUALITY, fullColour: Boolean = false) {
            val writer = ImageIO.getImageWritersByFormatName("jpg").next()
            val param = writer.defaultWriteParam.apply {
                compressionMode = ImageWriteParam.MODE_EXPLICIT
                compressionQuality = quality
            }
            val rgb = toRgb(image)
            val metadata = if (fullColour) fullColourMetadata(writer, rgb, param) else null
            Files.newOutputStream(target).use { stream ->
                ImageIO.createImageOutputStream(stream).use { out ->
                    writer.output = out
                    writer.write(null, IIOImage(rgb, null, metadata), param)
                }
            }
            writer.dispose()
        }

        private fun fullColourMetadata(writer: ImageWriter, image: BufferedImage, param: ImageWriteParam): IIOMetadata {
            val metadata = writer.getDefaultImageMetadata(ImageTypeSpecifier(image), param)
            val root = metadata.getAsTree(metadata.nativeMetadataFormatName) as IIOMetadataNode
            val components = root.getElementsByTagName("componentSpec")
            for (i in 0 until components.length) (components.item(i) as IIOMetadataNode).run {
                setAttribute("HsamplingFactor", "1")
                setAttribute("VsamplingFactor", "1")
            }
            metadata.setFromTree(metadata.nativeMetadataFormatName, root)
            return metadata
        }

        /** A full-size 8-bit TIFF. The 8-bit class is allowed here only because this route is labelled 8-bit. */
        private fun writeTiff(image: BufferedImage, target: Path) {
            if (!ImageIO.write(toRgb(image), "tiff", target.toFile())) throw IOException("No TIFF writer available")
        }
    }
}
