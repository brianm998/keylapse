package io.github.brianm998.keylapse.app.playback

import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asComposeImageBitmap
import io.github.brianm998.keylapse.render.preview.PreviewStatus
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.Image
import java.nio.file.Files
import java.nio.file.Path

/** [boost] is the label of a boosted picture, or "Boost paused" while playback shows the normal ones; null otherwise. */
internal data class Picture(val bitmap: ImageBitmap?, val mark: String?, val boost: String? = null)

/** Positive slots are resolved frames, negative slots are their base versions.
 * Only the worker reads files. The UI owns the ring and its eviction order. */
internal class ImageRing(private val limit: Long = 96L * 1024 * 1024) {
    private data class Entry(val file: Path, val image: ImageBitmap?, val error: String?) {
        val bytes = if (image == null) 0L else 4L * image.width * image.height
    }

    private val entries = mutableStateMapOf<Int, Entry>()
    private val lastFiles = mutableMapOf<Int, Path>()
    private val order = linkedSetOf<Int>()
    private val requests = Channel<Map<Int, Path?>>(Channel.CONFLATED)
    var bytes = 0L
        private set

    fun picture(slot: Int, status: PreviewStatus?): Picture {
        val entry = entries[slot]
        val mark = when (status) {
            is PreviewStatus.Failed -> status.reason
            is PreviewStatus.Ready -> if (entry?.file == status.file) entry.error else "Loading…"
            PreviewStatus.Rendering -> "Rendering…"
            PreviewStatus.Waiting -> "Queued"
            null -> "Missing preview"
        }
        return Picture(entry?.image, mark)
    }

    /** The loaded picture of [slot], whatever file it came from; null when none is loaded. */
    fun peek(slot: Int): ImageBitmap? = entries[slot]?.image

    fun request(window: Map<Int, PreviewStatus?>) {
        // Keep visible pictures, including stale ones, ahead of speculative reads.
        window.keys.reversed().forEach { if (order.remove(it)) order.add(it) }
        requests.trySend(buildMap {
            for ((slot, status) in window) {
                if (status is PreviewStatus.Ready) lastFiles[slot] = status.file
                put(slot, lastFiles[slot])
            }
        })
    }

    suspend fun run(edge: Int) {
        var window = requests.receive()
        while (true) {
            val next = window.entries.firstOrNull { it.value != null && entries[it.key]?.file != it.value }
            if (next == null) {
                window = requests.receive()
                continue
            }
            val slot = next.key
            val path = checkNotNull(next.value)
            val entry = withContext(Dispatchers.IO) {
                try {
                    Image.makeFromEncoded(Files.readAllBytes(path)).use { source ->
                        require(maxOf(source.width, source.height) <= edge) { "Unexpected preview size" }
                        require(4L * source.width * source.height <= limit) { "Preview exceeds memory limit" }
                        // Force JPEG decompression here, before Compose draws on the frame clock.
                        val bitmap = Bitmap.makeFromImage(source)
                        bitmap.setImmutable()
                        Entry(path, bitmap.asComposeImageBitmap(), null)
                    }
                } catch (e: Exception) {
                    Entry(path, null, "Cannot read preview: ${e.message}")
                }
            }
            window = requests.tryReceive().getOrNull() ?: window
            if (window[slot] != path) continue
            val protected = window.keys.takeWhile { it != slot }
            remove(slot)
            while (order.size >= 12 || bytes + entry.bytes > limit) {
                val victim = order.firstOrNull { it !in protected } ?: break
                remove(victim)
            }
            if (bytes + entry.bytes > limit || order.size >= 12) {
                window = requests.receive()
                continue
            }
            entries[slot] = entry
            bytes += entry.bytes
            order.add(slot)
        }
    }

    private fun remove(slot: Int) {
        bytes -= entries.remove(slot)?.bytes ?: 0
        order.remove(slot)
    }
}
