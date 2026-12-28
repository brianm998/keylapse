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

    private companion object { const val EDGE = 320 }
}
