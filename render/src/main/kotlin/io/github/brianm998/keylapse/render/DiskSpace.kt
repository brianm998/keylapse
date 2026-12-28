package io.github.brianm998.keylapse.render

import java.lang.Math.addExact
import java.lang.Math.multiplyExact
import java.nio.file.Files
import java.nio.file.Path

fun interface DiskSpace {
    fun availableBytes(directory: Path): Long

    companion object {
        val SYSTEM = DiskSpace { Files.getFileStore(it).usableSpace }

        /** RGB16 TIFFs, plus one byte/pixel each for ProRes segments and the joined copy. */
        fun requiredBytes(plan: ChunkPlan): Long {
            val pixels = plan.estimatedWidth.toLong() * plan.estimatedHeight
            val frames = plan.jobs.size
            val tiffs = multiplyExact(pixels, 6L * minOf(plan.chunkSize, frames))
            return addExact(tiffs, multiplyExact(pixels, 2L * frames))
        }
    }
}
