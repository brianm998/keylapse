package io.github.brianm998.keylapse.corpus.github

import io.github.brianm998.keylapse.corpus.CorpusFrame

/** One pack of an upload plan. Frames are 1-based, [firstFrame] to [lastFrame] inclusive. */
data class PlannedPack(
    val number: Int,
    val name: String,
    val release: String,
    val firstFrame: Int,
    val lastFrame: Int,
    val size: Long,
)

/** What an upload would do, worked out from the manifest alone (no photo is read). It may be shown before anything is sent. */
class UploadPlan(
    val sequenceId: String,
    val packs: List<PlannedPack>,
    val totalBytes: Long,
    /** Why the upload is refused; empty when it fits the limits and the cap. */
    val problems: List<String>,
) {
    val packCount: Int get() = packs.size
    val releaseTags: List<String> get() = packs.map { it.release }.distinct()
    val releaseCount: Int get() = releaseTags.size
    val fits: Boolean get() = problems.isEmpty()
}

/**
 * Cuts a sequence into packs of consecutive frames and the packs into releases [DESIGN]. GitHub limits
 * [DOCUMENTED: docs.github.com, About releases, read 2026-12-29]: each release file under 2 GiB, up to 1000 files per release.
 * A pack stays at or below [maxPackBytes] unless one frame alone is bigger; a frame that cannot fit under 2 GiB is refused.
 */
class PackPlanner(
    private val maxPackBytes: Long = GIB,
    private val maxAssetBytes: Long = 2 * GIB,
    private val maxAssetsPerRelease: Int = 1000,
) {
    /** [capBytes] is the most this upload may add; null means no cap. */
    fun plan(sequenceId: String, frames: List<CorpusFrame>, capBytes: Long?): UploadPlan {
        val problems = ArrayList<String>()
        val packs = ArrayList<PlannedPack>()
        var first = 0
        var bytes = 0L
        var count = 0
        fun close(endExclusive: Int) {
            if (count == 0) return
            val group = frames.subList(first, endExclusive)
            val number = packs.size + 1
            packs += PlannedPack(
                number,
                packName(number),
                releaseTag(sequenceId, (number - 1) / maxAssetsPerRelease + 1),
                first + 1,
                endExclusive,
                PackFormat.packSize(group),
            )
            first = endExclusive
            bytes = 0
            count = 0
        }
        frames.forEachIndexed { i, f ->
            val cost = f.size + entryBound(f)
            if (PackFormat.HEADER_BYTES + INDEX_WRAPPER + cost >= maxAssetBytes) {
                problems += "The frame ${f.name} is too big: a release file must stay under ${maxAssetBytes / GIB} GiB."
            }
            if (count > 0 && PackFormat.HEADER_BYTES + INDEX_WRAPPER + bytes + cost > maxPackBytes) close(i)
            bytes += cost
            count++
        }
        close(frames.size)
        val total = packs.sumOf { it.size }
        if (capBytes != null && total > capBytes) {
            problems += "The upload needs ${gib(total)} but the cap leaves ${gib(maxOf(capBytes, 0))}."
        }
        return UploadPlan(sequenceId, packs, total, problems)
    }

    companion object {
        const val GIB = 1L shl 30
        private const val INDEX_WRAPPER = 64L

        /** An upper bound of one index entry: the name may be escaped to 6 characters per character. */
        private fun entryBound(f: CorpusFrame) = f.name.length * 6L + 200

        fun packName(number: Int) = "pack-%04d.klpk".format(number)

        fun releaseTag(sequenceId: String, n: Int) = "$sequenceId-r$n"

        private fun gib(bytes: Long) = "%.2f GiB".format(bytes.toDouble() / GIB)
    }
}
