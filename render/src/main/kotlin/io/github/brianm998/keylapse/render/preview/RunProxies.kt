package io.github.brianm998.keylapse.render.preview

import io.github.brianm998.keylapse.engine.FrameJob

/**
 * Lets one Deflicker or Suggest Keyframes run measure small previews from proxies. A run uses one kind of source
 * only: mixing full raws and proxies in one brightness curve could add steps that look like flicker.
 */
interface RunProxies {
    /** Chooses proxies for the run; the provider must serve every frame of the run at the detail [prepare] returned. */
    val provider: PreviewInputProvider

    /**
     * Builds any proxy the frames [jobs] are missing and says which detail the whole run may use (the 8x proxy, or the
     * 4x one when 8x would be smaller than [edge]). Null when any frame cannot have its proxy or the accuracy check
     * does not allow it: the run then uses full raws for every frame.
     */
    suspend fun prepare(jobs: List<FrameJob>, edge: Int): PreviewDetail?
}

/** A run that started on proxies cannot finish on them; it is started again on full raws. */
internal class ProxyRunFailed(message: String) : Exception(message)

/** Wraps a provider for one run on proxies, and notes the first frame that would not come from a proxy. */
internal class RunInputs(private val base: PreviewInputProvider, val detail: PreviewDetail) : PreviewInputProvider {
    init { require(detail != PreviewDetail.FULL) }

    @Volatile var mixed: String? = null
        private set

    override fun inputFor(job: FrameJob, detail: PreviewDetail): PreviewInput {
        val input = base.inputFor(job, this.detail)
        if (input !is PreviewInput.Proxy) mixed = mixed ?: "frame ${job.index} has no usable proxy"
        return input
    }

    override fun open(job: FrameJob, input: PreviewInput): PreviewSource? {
        val source = base.open(job, input)
        if (source == null) mixed = mixed ?: "the proxy of frame ${job.index} has gone"
        return source
    }

    /** Throws [ProxyRunFailed] when a frame was served from the full raw. */
    fun check() { mixed?.let { throw ProxyRunFailed(it) } }

    /** Like [check], but asks for the inputs of [jobs] first, so a missing proxy is found before anything is queued. */
    fun checkBefore(jobs: List<FrameJob>) {
        for (job in jobs) inputFor(job, detail)
        check()
    }
}
