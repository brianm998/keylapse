package io.github.brianm998.keylapse.corpus

import io.github.brianm998.keylapse.core.corpus.BudgetPack
import io.github.brianm998.keylapse.core.corpus.CaseBudget
import io.github.brianm998.keylapse.corpus.github.GithubCorpus
import io.github.brianm998.keylapse.corpus.github.GithubRefused
import io.github.brianm998.keylapse.platform.DiskSpace
import java.io.IOException
import java.nio.file.Path

/** A case that fits: the neutral label of its sequence and its frame range. */
data class PlannedCase(val label: String, val start: Int, val end: Int) {
    /** The selector `corpus run` takes. */
    val selector get() = "$label:$start-$end"
}

/** What to fetch and run, and why the rest was left out. [complete] is false when the catalogue could not be read in full. */
class CorpusPlanResult(val cases: List<PlannedCase>, val warnings: List<String>, val complete: Boolean)

/**
 * Chooses the small active cases of the remote catalogue that fit the free disk space [DESIGN]. It reads only the manifests
 * and the pack lists: no frame and no pack is requested. Warnings carry neutral labels and numbers only.
 */
class CorpusPlan(private val remote: GithubCorpus, private val disk: DiskSpace, private val video: Boolean = true) {
    fun plan(corpusRoot: Path): CorpusPlanResult {
        val cases = ArrayList<PlannedCase>()
        val warnings = ArrayList<String>()
        var complete = true
        var free = try {
            disk.freeBytes(corpusRoot.toAbsolutePath())
        } catch (_: IOException) {
            null
        }
        for (id in remote.remoteIds()) {
            val name = id.take(12)
            val sequence = try {
                remote.remoteManifest(id)
            } catch (e: GithubRefused) {
                null
            }
            val packs = if (sequence == null) null else try {
                remote.remotePacks(id)
            } catch (e: GithubRefused) {
                null
            }
            if (sequence == null || packs == null) {
                warnings += "warning: sequence $name is not complete in the catalogue and is left out."
                complete = false
                continue
            }
            if (!CaseBudget.isSmall(sequence.frames.size)) {
                warnings += "warning: ${sequence.label} has ${sequence.frames.size} frames, which is not small; it is left out."
                continue
            }
            val budgetPacks = packs.packs.map { BudgetPack(it.size, it.firstFrame, it.lastFrame) }
            val frameSizes = sequence.frames.map { it.size }
            for (c in sequence.cases.filter { it.active }) {
                val needed = CaseBudget.needed(c.start, c.end, frameSizes, sequence.width, sequence.height, budgetPacks, video)
                val mb = needed / (1024 * 1024)
                if (free == null || !CaseBudget.fits(needed, free)) {
                    val has = free?.let { "${it / (1024 * 1024)} MB" } ?: "unknown"
                    warnings += "warning: ${sequence.label} case ${c.start}-${c.end} needs about $mb MB and the disk has $has; it is left out before any download."
                    continue
                }
                cases += PlannedCase(sequence.label, c.start, c.end)
                // The unpacked frames stay on disk while later cases run; the packs and the developed images do not.
                free -= CaseBudget.frameBytes(c.start, c.end, frameSizes)
            }
        }
        return CorpusPlanResult(cases, warnings, complete)
    }
}
