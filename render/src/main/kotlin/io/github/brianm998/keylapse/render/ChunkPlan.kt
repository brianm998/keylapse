package io.github.brianm998.keylapse.render

import io.github.brianm998.keylapse.engine.FrameJob

/** Metadata dimensions are for budgeting only. The first usable TIFF sets the video size. */
data class ChunkPlan(
    val jobs: List<FrameJob>,
    val estimatedWidth: Int,
    val estimatedHeight: Int,
    val chunkSize: Int = 25,
) {
    init {
        require(jobs.isNotEmpty()) { "No frames to render" }
        require(jobs.distinctBy { it.index }.size == jobs.size) { "Duplicate frame index" }
        require(estimatedWidth > 0 && estimatedHeight > 0)
        require(chunkSize in 25..50)
    }

    val chunks get() = jobs.chunked(chunkSize)
}
