package io.github.brianm998.keylapse.engine

import io.github.brianm998.keylapse.core.InterpolationKind
import io.github.brianm998.keylapse.core.SettingValue
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import java.awt.image.BufferedImage
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import javax.imageio.ImageIO
import kotlin.math.pow

/**
 * An engine for tests. It writes small real files into [outputDir] that respond to the
 * `exposure` (EV) and `temperature` (kelvin) settings, and misbehaves on request per frame index.
 * Finals are RGB files of the requested [PhotoFormat] (16-bit TIFF by default) of [FINAL_WIDTH] x [FINAL_HEIGHT]; previews are JPEGs.
 */
class FakeEngine(
    private val outputDir: Path,
    override val id: String = "fake",
    private val detection: Detection = Detection.Installed("1.0", Path.of("fake-engine")),
    /** Also exposes vibrance and saturation, named as the controls Boost raises. */
    private val boostable: Boolean = false,
) : RawEngine {
    enum class Fault {
        /** Fails the first attempt with a retryable error, then works. */
        FAIL_ONCE,

        /** Always fails with a retryable error. */
        FAIL_ALWAYS,

        /** Reports success (and a verified 16-bit claim) but writes nothing. */
        NO_FILE,

        /** Writes 8-bit data padded to 16 bits (multiples of 257) and still claims it is verified. */
        PADDED_8BIT,

        /** Never produces a result for the frame; waits until cancelled. */
        STALL,

        /** Renders normally but ignores the exposure setting, like a clipped raw whose preview does not respond. */
        UNRESPONSIVE,
    }

    private val faults = ConcurrentHashMap<Int, Fault>()
    private val attempts = ConcurrentHashMap<Int, Int>()

    fun inject(index: Int, fault: Fault) { faults[index] = fault }
    fun clearFaults() { faults.clear(); attempts.clear() }

    /** How many times a frame has been attempted, finals and previews together. */
    fun attemptsFor(index: Int): Int = attempts[index] ?: 0

    override suspend fun detect(): Detection = detection

    override fun boostControls() = if (boostable) BoostControls(VIBRANCE_KEY, SATURATION_KEY) else null

    override fun controls(version: String): List<ControlSpec> = listOf(
        ControlSpec(EXPOSURE_KEY, SharedControl.EXPOSURE, "Exposure", -5.0, 5.0, 0.0, 0.01, InterpolationKind.LINEAR),
        ControlSpec(TEMPERATURE_KEY, SharedControl.TEMPERATURE, "Temperature", 2000.0, 12000.0, 5500.0, 50.0, InterpolationKind.MIRED),
        ControlSpec(TINT_KEY, SharedControl.TINT, "Tint", -50.0, 50.0, 0.0, 1.0, InterpolationKind.LINEAR),
    ) + if (!boostable) emptyList() else listOf(
        ControlSpec(VIBRANCE_KEY, null, "Vibrance", -100.0, 100.0, 0.0, 1.0, InterpolationKind.LINEAR),
        ControlSpec(SATURATION_KEY, null, "Saturation", -100.0, 100.0, 0.0, 1.0, InterpolationKind.LINEAR),
    )

    override suspend fun canOpen(sample: Path): OpenResult =
        if (Files.isRegularFile(sample)) OpenResult.Ok else OpenResult.Unsupported("no such file: ${sample.fileName}")

    override suspend fun renderPreviews(jobs: List<FrameJob>, longEdge: Int): Flow<FrameResult> {
        require(longEdge in 1..MAX_PREVIEW_EDGE) { "longEdge out of range: $longEdge" }
        return render(jobs, preview = true, longEdge = longEdge)
    }

    override suspend fun renderFinals(jobs: List<FrameJob>, format: PhotoFormat): Flow<FrameResult> =
        render(jobs, preview = false, longEdge = 0, format = format)

    override fun supportedFormats(): Set<PhotoFormat> = PhotoFormat.entries.toSet()

    private fun render(
        jobs: List<FrameJob>,
        preview: Boolean,
        longEdge: Int,
        format: PhotoFormat = PhotoFormat.TIFF16,
    ): Flow<FrameResult> = flow {
        Files.createDirectories(outputDir)
        for (job in jobs) {
            val n = attempts.merge(job.index, 1, Int::plus)!!
            emit(
                when (faults[job.index]) {
                    Fault.FAIL_ONCE ->
                        if (n == 1) FrameResult.Failed(job.index, "injected one-off failure", retryable = true) else draw(job, preview, longEdge, false, format)
                    Fault.FAIL_ALWAYS -> FrameResult.Failed(job.index, "injected permanent failure", retryable = true)
                    Fault.NO_FILE -> FrameResult.Ok(job.index, outputDir.resolve(name(job.index, preview, format)), bitsVerified = true)
                    Fault.PADDED_8BIT -> draw(job, preview, longEdge, padded = true, format = format)
                    Fault.UNRESPONSIVE -> draw(job, preview, longEdge, false, format)
                    Fault.STALL -> { delay(Long.MAX_VALUE); error("unreachable") }
                    null -> draw(job, preview, longEdge, false, format)
                },
            )
        }
    }

    private fun name(index: Int, preview: Boolean, format: PhotoFormat) =
        "frame-%05d.%s".format(index, if (preview) "jpg" else format.extension)

    private fun draw(job: FrameJob, preview: Boolean, longEdge: Int, padded: Boolean, format: PhotoFormat): FrameResult {
        val ev = if (faults[job.index] == Fault.UNRESPONSIVE) 0.0 else (job.settings[EXPOSURE_KEY] as? SettingValue.Numeric)?.value ?: 0.0
        val kelvin = (job.settings[TEMPERATURE_KEY] as? SettingValue.Numeric)?.value ?: 5500.0
        val gain = 2.0.pow(ev)
        // Warmer (higher kelvin setting) lifts red and lowers blue, as a white balance control does.
        val warm = (kelvin / 5500.0).pow(0.5)
        val gains = doubleArrayOf(gain * warm, gain, gain / warm)
        val w = if (preview) longEdge else FINAL_WIDTH
        val h = if (preview) maxOf(1, longEdge * 3 / 4) else FINAL_HEIGHT
        val file = outputDir.resolve(name(job.index, preview, format))
        val sample = { x: Int, y: Int, c: Int ->
            val base = 0.25 + 0.25 * (x.toDouble() / w) + 0.1 * (y.toDouble() / h)
            (base * gains[c]).coerceIn(0.0, 1.0)
        }
        if (preview || format == PhotoFormat.JPEG) {
            val img = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
            for (y in 0 until h) for (x in 0 until w) {
                val rgb = (0..2).fold(0) { acc, c -> (acc shl 8) or Math.round(sample(x, y, c) * 255).toInt() }
                img.setRGB(x, y, rgb)
            }
            check(ImageIO.write(img, "jpg", file.toFile())) { "no JPEG writer" }
            return FrameResult.Ok(job.index, file, bitsVerified = false)
        }
        if (format == PhotoFormat.TIFF8) {
            val data8 = IntArray(w * h * 3)
            for (y in 0 until h) for (x in 0 until w) for (c in 0..2) {
                data8[(y * w + x) * 3 + c] = Math.round(sample(x, y, c) * 255).toInt()
            }
            TiffWriter.write8(file, w, h, 3, data8, rowsPerStrip = 8)
            return FrameResult.Ok(job.index, file, bitsVerified = false)
        }
        val data = IntArray(w * h * 3)
        for (y in 0 until h) for (x in 0 until w) for (c in 0..2) {
            val v = sample(x, y, c)
            data[(y * w + x) * 3 + c] =
                if (padded) Math.round(v * 255).toInt() * 257 else Math.round(v * 65535).toInt()
        }
        TiffWriter.write16(file, w, h, 3, data, rowsPerStrip = 8)
        return FrameResult.Ok(job.index, file, bitsVerified = true)
    }

    companion object {
        const val EXPOSURE_KEY = "exposure"
        const val TEMPERATURE_KEY = "temperature"
        const val TINT_KEY = "tint"
        const val VIBRANCE_KEY = "vibrance"
        const val SATURATION_KEY = "saturation"
        const val FINAL_WIDTH = 32
        const val FINAL_HEIGHT = 24
        const val MAX_PREVIEW_EDGE = 4096
    }
}
