package io.github.brianm998.keylapse.app.thumbs

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import io.github.brianm998.keylapse.render.preview.PreviewCache
import io.github.brianm998.keylapse.render.preview.PreviewKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.awt.image.BufferedImage
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO

/** Input is a content-addressed Ready JPEG in the queue's app-owned cache. */
internal class ThumbnailCache(private val capacity: Int = 96) {
    private val memory = LinkedHashMap<Path, ImageBitmap>(capacity, 0.75f, true)
    private val worker = Dispatchers.IO.limitedParallelism(1)
    private var disk: PreviewCache? = null

    private val large = LinkedHashMap<Pair<Path, Int>, ImageBitmap>(16, 0.75f, true)
    private var largeBytes = 0L
    private val largeWorker = Dispatchers.IO.limitedParallelism(1)

    /**
     * A picture of at least [edge] pixels on the long side, as far as the preview has them, for the few large
     * photos of the Keyframes view. [edge] is rounded up to a step of 320 so that resizing the window does not
     * decode again for every pixel. Kept in memory only, within [LARGE_BYTES]; it never touches the strip's
     * thumbnails or their worker.
     */
    suspend fun load(preview: Path, edge: Int): ImageBitmap? {
        if (edge <= EDGE) return load(preview)
        val bucket = (edge + EDGE - 1) / EDGE * EDGE
        return withContext(largeWorker) {
            val key = preview to bucket
            synchronized(large) { large[key] }?.let { return@withContext it }
            try {
                val image = readAtLeast(preview, bucket).toComposeImageBitmap()
                synchronized(large) {
                    large[key] = image
                    largeBytes += image.width.toLong() * image.height * 4
                    while (largeBytes > LARGE_BYTES && large.size > 1) {
                        val oldest = large.entries.first()
                        largeBytes -= oldest.value.width.toLong() * oldest.value.height * 4
                        large.remove(oldest.key)
                    }
                }
                image
            } catch (_: IOException) {
                null
            }
        }
    }

    private fun readAtLeast(preview: Path, edge: Int): BufferedImage {
        val reader = ImageIO.getImageReadersByFormatName("JPEG").next()
        try {
            val input = ImageIO.createImageInputStream(preview.toFile()) ?: throw IOException("Preview missing")
            input.use {
                reader.input = it
                val step = maxOf(1, maxOf(reader.getWidth(0), reader.getHeight(0)) / edge)
                return reader.read(0, reader.defaultReadParam.apply { setSourceSubsampling(step, step, 0, 0) })
            }
        } finally {
            reader.dispose()
        }
    }

    suspend fun load(preview: Path): ImageBitmap? = withContext(worker) {
        memory[preview]?.let { return@withContext it }
        try {
            val cache = disk ?: PreviewCache(preview.resolveSibling("thumbs"), 256L * 1024 * 1024)
                .also { disk = it }
            val key = PreviewKey(preview.fileName.toString(), 0, 0, "thumbnail", "1", emptyMap(), EDGE)
            val hit = cache.lookup(key)?.let { file ->
                try { ImageIO.read(file.toFile())?.takeIf { maxOf(it.width, it.height) <= EDGE } }
                catch (_: IOException) { null }
            }
            val small = hit ?: create(preview, cache, key)
            small.toComposeImageBitmap().also {
                memory[preview] = it
                if (memory.size > capacity) memory.remove(memory.keys.first())
            }
        } catch (_: IOException) {
            null // Evicted or unreadable preview.
        }
    }

    private fun create(preview: Path, cache: PreviewCache, key: PreviewKey): BufferedImage {
        val reader = ImageIO.getImageReadersByFormatName("JPEG").next()
        val image = try {
            ImageIO.createImageInputStream(preview.toFile())?.use { input ->
                reader.input = input
                val step = (maxOf(reader.getWidth(0), reader.getHeight(0)) + EDGE - 1) / EDGE
                reader.read(0, reader.defaultReadParam.apply { setSourceSubsampling(step, step, 0, 0) })
            } ?: throw IOException("Preview missing")
        } finally {
            reader.dispose()
        }
        val tmp = Files.createTempFile(cache.dir, "thumb", ".tmp")
        try {
            if (!ImageIO.write(image, "jpg", tmp.toFile())) throw IOException("JPEG encoder unavailable")
            val check = ImageIO.read(tmp.toFile())
            if (check?.width != image.width || check.height != image.height) throw IOException("Invalid thumbnail")
            cache.put(key, tmp)
        } finally {
            Files.deleteIfExists(tmp)
        }
        return image
    }

    private companion object {
        const val EDGE = 320
        const val LARGE_BYTES = 128L * 1024 * 1024
    }
}
