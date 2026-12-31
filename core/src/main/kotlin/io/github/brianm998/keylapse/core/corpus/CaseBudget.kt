package io.github.brianm998.keylapse.core.corpus

/** A pack as the catalogue lists it: its size and the frames (1-based, inclusive) it holds. */
data class BudgetPack(val size: Long, val firstFrame: Int, val lastFrame: Int)

/**
 * Disk space a corpus case needs on a small runner [DESIGN]. Pure arithmetic on the numbers in `sequence.json` and `packs.json`,
 * so it can be worked out before anything is downloaded.
 */
object CaseBudget {
    /** Kept free besides what a case needs: the same margin as the corpus runner. */
    const val MARGIN: Long = 256L * 1024 * 1024

    /** Bytes per pixel of a developed 16-bit RGB image. */
    const val DEVELOPED_BYTES_PER_PIXEL: Long = 6

    /** Only sequences of this size class are run on a runner. */
    val RUNNER_SIZE = SizeClass.SMALL

    /** The packs that hold at least one of frames [start]..[end]. */
    fun packsFor(start: Int, end: Int, packs: List<BudgetPack>): List<BudgetPack> =
        packs.filter { it.lastFrame >= start && it.firstFrame <= end }

    /** Bytes of the packs of the case. They are downloaded, then deleted once the frames are unpacked. */
    fun packBytes(start: Int, end: Int, packs: List<BudgetPack>): Long = packsFor(start, end, packs).sumOf { it.size }

    /** Bytes of the unpacked frames of the case; [frameSizes] is in sequence order. */
    fun frameBytes(start: Int, end: Int, frameSizes: List<Long>): Long {
        require(start >= 1 && end >= start && end <= frameSizes.size) { "case $start-$end is outside the ${frameSizes.size} frames" }
        return (start..end).sumOf { frameSizes[it - 1] }
    }

    /** Bytes of the developed images, doubled with a video (the corpus runner's rule). */
    fun developedBytes(start: Int, end: Int, width: Int, height: Int, video: Boolean): Long {
        val frames = (end - start + 1).toLong()
        return frames * width.toLong() * height.toLong() * DEVELOPED_BYTES_PER_PIXEL * (if (video) 2 else 1)
    }

    /** Everything a case needs at its peak: packs, unpacked frames, developed images (and video) and the margin. */
    fun needed(
        start: Int,
        end: Int,
        frameSizes: List<Long>,
        width: Int,
        height: Int,
        packs: List<BudgetPack>,
        video: Boolean = true,
    ): Long = packBytes(start, end, packs) + frameBytes(start, end, frameSizes) + developedBytes(start, end, width, height, video) + MARGIN

    /** True when [needed] fits in [free]; exactly equal fits. */
    fun fits(needed: Long, free: Long): Boolean = needed <= free

    /** True for a sequence small enough for a runner. */
    fun isSmall(frameCount: Int): Boolean = SizeClass.of(frameCount) == RUNNER_SIZE
}
