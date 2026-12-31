package io.github.brianm998.keylapse.render.proxy

import io.github.brianm998.keylapse.engine.FrameJob
import io.github.brianm998.keylapse.render.preview.PreviewDetail
import io.github.brianm998.keylapse.render.preview.PreviewInput
import io.github.brianm998.keylapse.render.preview.PreviewInputProvider
import io.github.brianm998.keylapse.render.preview.PreviewSource
import java.io.IOException

/**
 * Gives a [io.github.brianm998.keylapse.render.preview.PreviewQueue] the proxies in [store]. A frame gets a proxy
 * only when [allows] says the accuracy check passed for it at that size (for the engine, version and camera in use)
 * and the proxy exists; otherwise it gets the full raw. The wanted detail is tried first; when that size is not
 * allowed for the frame, the next larger proxy is tried, then the full raw. A provider whose [allows] always says yes
 * (the drag renders, decision 4607) skips the accuracy check; it never gives a size larger than the one asked for.
 */
class ProxyInputProvider(
    private val store: ProxyStore,
    private val converterVersion: String,
    private val allows: (job: FrameJob, factor: Int) -> Boolean,
) : PreviewInputProvider {
    private fun keyOf(job: FrameJob, factor: Int) = ProxyKey.of(job.source, converterVersion, factor)

    override fun inputFor(job: FrameJob, detail: PreviewDetail): PreviewInput {
        if (detail == PreviewDetail.FULL) return PreviewInput.Full
        for (factor in SIZES.filter { it <= detail.factor }) {
            if (!allows(job, factor)) continue
            val there = try { store.has(keyOf(job, factor)) } catch (_: IOException) { false }
            if (there) return PreviewInput.Proxy(factor)
        }
        return PreviewInput.Full
    }

    override fun open(job: FrameJob, input: PreviewInput): PreviewSource? {
        if (input !is PreviewInput.Proxy) return null
        val lease = try { store.acquire(keyOf(job, input.factor)) } catch (_: IOException) { null } ?: return null
        return PreviewSource(lease.path, input, lease)
    }

    private companion object {
        /** The proxy sizes, largest factor first. */
        val SIZES = listOf(8, 4)
    }
}
