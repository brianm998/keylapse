package io.github.brianm998.keylapse.render

import io.github.brianm998.keylapse.video.ExportSettings
import io.github.brianm998.keylapse.video.VideoProfile
import java.lang.Math.addExact
import java.lang.Math.multiplyExact
import java.nio.file.Files
import java.nio.file.Path

fun interface DiskSpace {
    fun availableBytes(directory: Path): Long

    companion object {
        val SYSTEM = DiskSpace { Files.getFileStore(it).usableSpace }

        /** One TIFF chunk, both ProRes copies (one byte/pixel for HQ, two for 4444), and any HEVC output. */
        fun requiredBytes(plan: ChunkPlan, export: ExportSettings = ExportSettings()): Long {
            val pixels = plan.estimatedWidth.toLong() * plan.estimatedHeight
            val frames = plan.jobs.size
            val tiffs = multiplyExact(pixels, 6L * minOf(plan.chunkSize, frames))
            val master = export.masterSize(plan.estimatedWidth, plan.estimatedHeight)
            val copies = if (export.masterProfile == VideoProfile.PRORES_4444) 4L else 2L
            val budget = addExact(tiffs, multiplyExact(master.pixels, copies * frames))
            if (!export.hevc) return budget
            val output = export.outputSize(master.width, master.height)
            return addExact(budget, multiplyExact(output.pixels, frames.toLong()))
        }
    }
}
