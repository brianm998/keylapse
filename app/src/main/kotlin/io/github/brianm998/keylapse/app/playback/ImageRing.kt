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
internal data class Picture(
    val bitmap: ImageBitmap?, val mark: String?, val boost: String? = null,
    /** A draft (from a proxy) is on screen and its full preview is coming. Never set during playback or in the strip and grid. */
    val draft: Boolean = false,
    /** The width over height to lay the picture out with: the draft's, so that the full picture swapped in does not move. */
    val aspect: Float? = null,
    /** A live drag step the graphics card draws instead of [bitmap] (then [bitmap] is null). */
    val live: io.github.brianm998.keylapse.app.live.LiveDraw? = null,
)

/** Positive slots are resolved frames, negative slots are their base versions.
 * Only the worker reads files. The UI owns the ring and its eviction order. */
internal class ImageRing(private val limit: Long = 96L * 1024 * 1024) {
    private data class Entry(
        val file: Path, val image: ImageBitmap?, val error: String?,
        val draft: Boolean = false, val identity: String? = null, val aspect: Float? = null,
    ) {
        val bytes = if (image == null) 0L else 4L * image.width * image.height
    }

    private val entries = mutableStateMapOf<Int, Entry>()
    private val lastFiles = mutableMapOf<Int, PreviewStatus.Ready>()
    private val order = linkedSetOf<Int>()
    private val requests = Channel<Map<Int, PreviewStatus.Ready?>>(Channel.CONFLATED)
    private var lastWindow: Map<Int, PreviewStatus.Ready?> = emptyMap()
    var bytes = 0L
        private set

    /** The ring holds a picture of the same frame and settings as [status] that is at least as good (a full one for a draft). */
    private fun covers(entry: Entry?, status: PreviewStatus.Ready) =
        entry != null && entry.image != null && !entry.draft && status.draft && status.picture != null && entry.identity == status.picture

    fun picture(slot: Int, status: PreviewStatus?): Picture {
        val entry = entries[slot]
        var draft = false
        val mark = when (status) {
            is PreviewStatus.Failed -> status.reason
            is PreviewStatus.Ready -> when {
                entry?.file == status.file -> entry.error.also { draft = entry.draft && status.fullComing }
                // Never back from full to draft for the same settings.
                covers(entry, status) -> entry!!.error
                // The full picture is being loaded: the draft stays until it is, with no "Loading…" in between.
                !status.draft && entry != null && entry.draft && entry.image != null && entry.identity != null && entry.identity == status.picture -> null.also { draft = true }
                else -> "Loading…"
            }
            PreviewStatus.Rendering -> "Rendering…"
            PreviewStatus.Waiting -> "Queued"
            null -> "Missing preview"
        }
        return Picture(entry?.image, mark, draft = draft, aspect = entry?.aspect)
    }

    /** The loaded picture of [slot], whatever file it came from; null when none is loaded. */
    fun peek(slot: Int): ImageBitmap? = entries[slot]?.image

    fun request(window: Map<Int, PreviewStatus?>) {
        // Keep visible pictures, including stale ones, ahead of speculative reads.
        window.keys.reversed().forEach { if (order.remove(it)) order.add(it) }
        val wanted = buildMap {
            for ((slot, status) in window) {
                if (status is PreviewStatus.Ready) lastFiles[slot] = status
                put(slot, lastFiles[slot])
            }
        }
        lastWindow = wanted
        requests.trySend(wanted)
    }

    /**
     * Forgets the pictures of the slots [matches] picks: loaded ones, remembered files and a load still running (its
     * result is thrown away). Nothing of them comes back until the slot is asked for with a new status.
     */
    fun drop(matches: (Int) -> Boolean) {
        for (slot in entries.keys.toList()) if (matches(slot)) remove(slot)
        lastFiles.keys.removeAll(matches)
        lastWindow = lastWindow.mapValues { (slot, want) -> if (matches(slot)) null else want }
        requests.trySend(lastWindow)
    }

    suspend fun run(edge: Int) {
        var window = requests.receive()
        while (true) {
            val next = window.entries.firstOrNull { (slot, want) -> want != null && entries[slot]?.file != want.file && !covers(entries[slot], want) }
            if (next == null) {
                window = requests.receive()
                continue
            }
            val slot = next.key
            val wanted = checkNotNull(next.value)
            val path = wanted.file
            val entry = withContext(Dispatchers.IO) {
                try {
                    Image.makeFromEncoded(Files.readAllBytes(path)).use { source ->
                        require(maxOf(source.width, source.height) <= edge) { "Unexpected preview size" }
                        require(4L * source.width * source.height <= limit) { "Preview exceeds memory limit" }
                        // Force JPEG decompression here, before Compose draws on the frame clock.
                        val bitmap = Bitmap.makeFromImage(source)
                        bitmap.setImmutable()
                        Entry(path, bitmap.asComposeImageBitmap(), null, wanted.draft, wanted.picture)
                    }
                } catch (e: Exception) {
                    Entry(path, null, "Cannot read preview: ${e.message}", wanted.draft, wanted.picture)
                }
            }
            window = requests.tryReceive().getOrNull() ?: window
            if (window[slot]?.file != path) continue
            val protected = window.keys.takeWhile { it != slot }
            val old = entries[slot]
            remove(slot)
            while (order.size >= 12 || bytes + entry.bytes > limit) {
                val victim = order.firstOrNull { it !in protected } ?: break
                remove(victim)
            }
            if (bytes + entry.bytes > limit || order.size >= 12) {
                window = requests.receive()
                continue
            }
            // The full picture takes the draft's layout, so that swapping it in moves nothing.
            val laidOut = if (!entry.draft && old != null && old.draft && old.identity != null && old.identity == entry.identity && old.image != null) {
                entry.copy(aspect = old.aspect ?: (old.image.width.toFloat() / old.image.height))
            } else entry
            entries[slot] = laidOut
            bytes += entry.bytes
            order.add(slot)
        }
    }

    private fun remove(slot: Int) {
        bytes -= entries.remove(slot)?.bytes ?: 0
        order.remove(slot)
    }
}
