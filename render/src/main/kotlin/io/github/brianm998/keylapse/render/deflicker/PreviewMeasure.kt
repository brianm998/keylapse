package io.github.brianm998.keylapse.render.deflicker

import io.github.brianm998.keylapse.core.deflicker.Area
import io.github.brianm998.keylapse.core.deflicker.RelativeArea
import io.github.brianm998.keylapse.core.deflicker.Luminance
import io.github.brianm998.keylapse.core.deflicker.measureLuminance
import io.github.brianm998.keylapse.core.deflicker.measureRegions
import io.github.brianm998.keylapse.engine.FrameJob
import io.github.brianm998.keylapse.render.preview.PreviewQueue
import io.github.brianm998.keylapse.render.preview.ProxyRunFailed
import io.github.brianm998.keylapse.render.preview.RunInputs
import io.github.brianm998.keylapse.render.preview.PreviewStatus
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import java.io.IOException
import java.nio.file.Path
import javax.imageio.ImageIO

/** Only engine JPEGs from the queue are eligible. Pin a bounded batch until decoded. */
internal class PreviewMeasure(
    private val queue: PreviewQueue,
    private val edge: Int,
    private val options: DeflickerOptions,
    /** Set when previews come from proxies: any frame that was not, or any failed render, ends the attempt. */
    private val proxies: RunInputs? = null,
) {
    /** [report] gets frames done and the total of [jobs]: once at the start and after each batch of [BATCH] frames. */
    suspend fun read(
        jobs: List<FrameJob>,
        failures: MutableMap<Int, String>,
        report: suspend (done: Int, total: Int) -> Unit = { _, _ -> },
        /** Gets each measured frame's region values (see [measureRegions]) from the same decode. */
        regions: MutableMap<Int, DoubleArray>? = null,
    ): Map<Int, Double> {
        val values = mutableMapOf<Int, Double>()
        var done = 0
        report(0, jobs.size)
        for (batch in jobs.chunked(BATCH)) {
            currentCoroutineContext().ensureActive()
            // The queue starts rendering at once, so a frame without a proxy must end the attempt before it is queued.
            proxies?.checkBefore(batch)
            queue.setViewport(null, batch.map { it.index }.toSet())
            try {
                queue.setFrames(batch)
                proxies?.check()
                val statuses = queue.statuses.first { all ->
                    all.values.all { it is PreviewStatus.Ready || it is PreviewStatus.Failed }
                }
                proxies?.check()
                for ((index, status) in statuses) {
                    currentCoroutineContext().ensureActive()
                    if (proxies != null && status is PreviewStatus.Failed) throw ProxyRunFailed("render from a proxy failed: " + status.reason)
                    when (status) {
                        is PreviewStatus.Failed -> failures[index] = status.reason
                        is PreviewStatus.Ready -> try {
                            val p = decodePreview(status.file, edge)
                            val whole = options.reference?.pixels(p.width, p.height) ?: options.area
                            when (val value = measureLuminance(p.samples, p.width, p.height, whole)) {
                                is Luminance.Value -> {
                                    values[index] = value.ev
                                    if (regions != null) regions[index] = measureRegions(p.samples, p.width, p.height, whole)
                                }
                                is Luminance.Insufficient -> failures[index] = "too few usable pixels (" + value.usablePixels + ")"
                            }
                        } catch (e: IOException) {
                            if (proxies != null) throw ProxyRunFailed("cannot read preview from a proxy: " + e.message)
                            failures[index] = "cannot read preview: " + e.message
                        }
                        else -> error("unfinished preview")
                    }
                }
            } finally {
                queue.setFrames(emptyList())
            }
            done += batch.size
            report(done, jobs.size)
        }
        return values
    }

    companion object {
        /** Frames rendered and measured together; progress is reported after each. */
        const val BATCH = 12
    }
}

/** A preview decoded to sRGB samples in 0..1, three per pixel, row by row. */
internal class DecodedPreview(val samples: FloatArray, val width: Int, val height: Int)

/** Decode only engine previews (8-bit, at most [edge] on the long side). */
internal fun decodePreview(file: Path, edge: Int): DecodedPreview {
    val image = ImageIO.read(file.toFile()) ?: throw IOException("invalid JPEG")
    val w = image.width
    val h = image.height
    if (maxOf(w, h) > edge || image.colorModel.componentSize.any { it != 8 }) {
        throw IOException("unexpected preview format or size ($w x $h)")
    }
    val samples = FloatArray(w * h * 3)
    var i = 0
    for (y in 0 until h) for (x in 0 until w) {
        val rgb = image.getRGB(x, y)
        samples[i++] = ((rgb shr 16) and 255) / 255f
        samples[i++] = ((rgb shr 8) and 255) / 255f
        samples[i++] = (rgb and 255) / 255f
    }
    return DecodedPreview(samples, w, h)
}

/** Decode only engine previews. Convert the reference using each file's actual dimensions. */
fun measurePreview(file: Path, edge: Int, reference: RelativeArea? = null, area: Area? = null): Luminance {
    val p = decodePreview(file, edge)
    return measureLuminance(p.samples, p.width, p.height, reference?.pixels(p.width, p.height) ?: area)
}
