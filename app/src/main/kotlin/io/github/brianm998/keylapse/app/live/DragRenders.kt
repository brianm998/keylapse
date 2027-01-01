package io.github.brianm998.keylapse.app.live

import io.github.brianm998.keylapse.core.SettingValue
import io.github.brianm998.keylapse.engine.FrameJob
import io.github.brianm998.keylapse.render.preview.PreviewQueue
import io.github.brianm998.keylapse.render.preview.PreviewStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The real renders of one frame while a slider is dragged, from the frame's 4x proxy. They come from a
 * [PreviewQueue] (decision 4531), one render at a time: a request that arrives while a render runs does not cancel
 * it, it waits, and only the newest waiting one is kept. So a fast drag still shows real pictures, and the last
 * value is always rendered. Results come out in the order the renders finished, which is the order they were
 * started, so an older result never follows a newer one.
 *
 * [queue] must ask for the 4x proxy and must not fall back to the original: a picture that was not rendered from
 * a proxy is dropped, not shown. [published] is called on [scope]'s thread (the UI's) with each decoded picture and the
 * settings it was made from. Pictures stay in the preview cache under their own (proxy) key; they never reach
 * deflicker or finals.
 */
internal class DragRenders(
    scope: CoroutineScope,
    private val queue: PreviewQueue,
    /** The frame being dragged. */
    private val frame: Int,
    /** True when [job] can be rendered from a proxy for the control values it holds. */
    private val usesProxy: (FrameJob) -> Boolean,
    private val decode: (java.nio.file.Path) -> Argb = LiveImages::decode,
    private val published: (Argb, Map<String, SettingValue>) -> Unit,
) {
    private class Request(val job: FrameJob)

    private val requests = Channel<Request>(Channel.CONFLATED)
    private val worker: Job = scope.launch {
        try {
            queue.setViewport(frame, setOf(frame))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            System.err.println("DragRenders: setViewport for frame $frame failed: ${e::class.qualifiedName}: ${e.message}")
        }
        for (request in requests) {
            try {
                render(request.job)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // A render that fails shows nothing new; the next request tries again. It is reported, not lost.
                System.err.println("DragRenders: render of frame $frame failed: ${e::class.qualifiedName}: ${e.message}")
            }
        }
    }

    /** Asks for the frame with [job]'s settings. Replaces a request that has not started; a running render goes on. */
    fun request(job: FrameJob) {
        if (!usesProxy(job)) return
        requests.trySend(Request(job))
    }

    private suspend fun render(job: FrameJob) {
        queue.setFrames(listOf(job))
        val status = queue.statuses.map { it[frame] }.first { it is PreviewStatus.Ready || it is PreviewStatus.Failed }
        if (status !is PreviewStatus.Ready || !status.draft) return
        // Decoded before the next request replaces the entry and lets go of the file.
        val picture = withContext(Dispatchers.Default) { decode(status.file) }
        published(picture, job.settings)
    }

    /** Ends the drag renders: a running render is cancelled and the queue lets go of its file. */
    fun close() {
        requests.close()
        worker.cancel()
        queue.setFrames(emptyList())
    }
}
