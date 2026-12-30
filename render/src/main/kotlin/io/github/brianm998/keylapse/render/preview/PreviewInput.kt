package io.github.brianm998.keylapse.render.preview

import io.github.brianm998.keylapse.engine.FrameJob
import io.github.brianm998.keylapse.render.proxy.ProxyKey
import java.nio.file.Path

/** What a preview is rendered from. */
sealed interface PreviewInput {
    /** The original raw. The only input a final ever has. */
    data object Full : PreviewInput

    /** A proxy DNG, [factor] times smaller per side, made by proxy format [formatVersion]. */
    data class Proxy(val factor: Int, val formatVersion: Int = ProxyKey.FORMAT_VERSION) : PreviewInput {
        init { require(factor > 1) { "a proxy is smaller than the original" } }
    }
}

/** How much detail a preview wants: the original, or a proxy 4x or 8x smaller per side. */
enum class PreviewDetail(val factor: Int) {
    FULL(1), QUARTER(4), EIGHTH(8);

    fun input(): PreviewInput = if (this == FULL) PreviewInput.Full else PreviewInput.Proxy(factor)
}

/** The file to render from, what it is, and the lease that keeps it in use until [close]. */
class PreviewSource(val file: Path, val input: PreviewInput, private val lease: AutoCloseable? = null) : AutoCloseable {
    override fun close() { lease?.close() }
}

/** Chooses the file a preview is rendered from. Without one, [PreviewQueue] always uses the original. */
interface PreviewInputProvider {
    /**
     * The input wanted for [job] at [detail]: [PreviewInput.Full] when no proxy of that detail exists.
     * Must not hold anything; the queue calls it when keys are made.
     */
    fun inputFor(job: FrameJob, detail: PreviewDetail): PreviewInput

    /** Opens the file for [input] of [job], held in use until closed, or null if it has gone (the original is then used). */
    fun open(job: FrameJob, input: PreviewInput): PreviewSource?
}
