package io.github.brianm998.keylapse.render

import io.github.brianm998.keylapse.engine.PhotoFormat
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

        /** One chunk of finals (6, 3 or 1.5 bytes/pixel), both ProRes copies (one byte/pixel for HQ, two for 4444), and any HEVC output. */
        fun requiredBytes(
            plan: ChunkPlan,
            export: ExportSettings = ExportSettings(),
            format: PhotoFormat = PhotoFormat.TIFF16,
            save: SaveMode = SaveMode.VIDEO,
        ): Long {
            val pixels = plan.estimatedWidth.toLong() * plan.estimatedHeight
            val frames = plan.jobs.size
            val perFrame = when (format) {
                PhotoFormat.TIFF16 -> 6.0
                PhotoFormat.TIFF8 -> 3.0
                // [DESIGN] about twice the 0.6 to 0.75 bytes per pixel measured at quality 95.
                PhotoFormat.JPEG -> 1.5
            }
            val tiffs = Math.ceil(multiplyExact(pixels, minOf(plan.chunkSize, frames).toLong()) * perFrame).toLong()
            if (!save.video) return tiffs
            val master = export.masterSize(plan.estimatedWidth, plan.estimatedHeight)
            val copies = if (export.masterProfile == VideoProfile.PRORES_4444) 4L else 2L
            val budget = addExact(tiffs, multiplyExact(master.pixels, copies * frames))
            if (!export.hevc) return budget
            val output = export.outputSize(master.width, master.height)
            return addExact(budget, multiplyExact(output.pixels, frames.toLong()))
        }

        /**
         * All the photos of the render, kept in the photo folder. TIFFs are 6 or 3 bytes per pixel; JPEG is 0.75,
         * the top of the 0.6 to 0.75 measured at quality 95 [DESIGN].
         */
        fun photoBytes(plan: ChunkPlan, format: PhotoFormat = PhotoFormat.TIFF16): Long {
            val perPixel = when (format) {
                PhotoFormat.TIFF16 -> 6.0
                PhotoFormat.TIFF8 -> 3.0
                PhotoFormat.JPEG -> 0.75
            }
            val pixels = plan.estimatedWidth.toLong() * plan.estimatedHeight
            return Math.ceil(multiplyExact(pixels, plan.jobs.size.toLong()) * perPixel).toLong()
        }
    }
}
