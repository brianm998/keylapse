package io.github.brianm998.keylapse.corpus

import io.github.brianm998.keylapse.core.corpus.CorpusCase
import io.github.brianm998.keylapse.core.corpus.ResolutionClass
import io.github.brianm998.keylapse.core.corpus.SequenceId
import io.github.brianm998.keylapse.core.corpus.SizeClass
import io.github.brianm998.keylapse.corpus.github.GithubCorpus
import io.github.brianm998.keylapse.corpus.github.GithubRefused
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.security.MessageDigest

/** Where a sequence is stored. */
enum class Stored { LOCAL, GITHUB, BOTH }

/** One line of the list: a case and whether it runs. */
data class CaseRow(val start: Int, val end: Int, val active: Boolean)

/** One sequence as `corpus list` shows it. [problem] is set when the local copy cannot be used as it is. */
data class SequenceRow(
    val id: String,
    val label: String?,
    val sizeClass: SizeClass?,
    val resolution: ResolutionClass?,
    val width: Int?,
    val height: Int?,
    val frames: Int?,
    val engines: List<String>,
    val cases: List<CaseRow>,
    val stored: Stored,
    val problem: String?,
)

/** What `corpus list` found. [githubNote] says why GitHub is not part of the list, when it is not. */
class CorpusOverview(val rows: List<SequenceRow>, val githubNote: String?)

/** What a removal would delete on one side. Nothing is deleted when this is only shown. */
class SideRemoval(
    /** True when the whole sequence, photos included, goes; false when only a case is dropped from the manifest. */
    val dropsSequence: Boolean,
    /** What is deleted, as text for the user. */
    val items: List<String>,
    /** Files in the sequence folder that the manifest does not name. They are never deleted. */
    val keptUnknown: List<String> = emptyList(),
    internal val manifestAfter: CorpusSequence? = null,
    internal val files: List<Path> = emptyList(),
    internal val note: String? = null,
)

/** What `corpus remove` would do, shown before it asks. */
class RemovalPlan(
    val id: String,
    val label: String?,
    val case: CorpusCase?,
    val local: SideRemoval?,
    val github: SideRemoval?,
) {
    val isEmpty: Boolean get() = local == null && github == null
}

/** What `corpus sync` did. */
class SyncReport(val lines: List<String>, val sent: Int, val received: Int, val conflicts: Int, val unchanged: Int)

/** What `corpus fetch` did. */
class FetchReport(val lines: List<String>, val framesFetched: Int)

/**
 * The commands that manage the corpus: list, add-case, activate and deactivate, remove, fetch and sync [DESIGN].
 * Deletion touches only files the manifest names, inside the corpus folder. [remote] is null when GitHub is not set up.
 */
class CorpusManager(
    private val store: CorpusStore,
    private val remote: GithubCorpus? = null,
) {
    private val root: Path get() = store.root

    // ---- list ----

    fun overview(includeGithub: Boolean = true): CorpusOverview {
        var note: String? = null
        val remoteIds: Set<String> = if (!includeGithub) {
            note = "GitHub was not asked."
            emptySet()
        } else if (remote == null) {
            note = "GitHub is not set up, so only the local corpus is listed."
            emptySet()
        } else {
            try {
                remote.remoteIds().toSet()
            } catch (e: GithubRefused) {
                note = "GitHub could not be read, so only the local corpus is listed: ${e.message}"
                emptySet()
            }
        }
        val localIds = localIds().toSet()
        val rows = ArrayList<SequenceRow>()
        for (id in (localIds + remoteIds).sorted()) {
            val local = if (id in localIds) loadLocal(id) else null
            val remoteSeq = if (id in remoteIds && local == null) {
                try { remote?.remoteManifest(id) } catch (_: GithubRefused) { null }
            } else {
                null
            }
            val stored = when {
                id in localIds && id in remoteIds -> Stored.BOTH
                id in localIds -> Stored.LOCAL
                else -> Stored.GITHUB
            }
            val seq = local?.first ?: remoteSeq
            val problem = when {
                local?.second != null -> local.second
                id in localIds && local?.first != null -> localProblem(local.first!!)
                seq == null && id in remoteIds -> "The catalogue entry is unfinished or being removed."
                else -> null
            }
            rows += if (seq == null) {
                SequenceRow(id, null, null, null, null, null, null, emptyList(), emptyList(), stored, problem)
            } else {
                SequenceRow(
                    id, seq.label, seq.sizeClass, seq.resolutionClass, seq.width, seq.height, seq.frames.size,
                    seq.engines.map { "${it.engine.id} ${it.engine.version}" },
                    seq.cases.map { CaseRow(it.start, it.end, it.active) }, stored, problem,
                )
            }
        }
        return CorpusOverview(rows, note)
    }

    /** Every case that may run, from the complete local sequences. Inactive cases are never in it. */
    fun runnable(): List<Pair<CorpusSequence, CorpusCase>> =
        store.list(deep = false).usable.flatMap { s -> s.cases.filter { it.active }.map { s to it } }

    // ---- add-case, activate, deactivate ----

    fun addCase(ref: String, from: Int, to: Int): CorpusSequence {
        val seq = localSequence(ref)
        if (seq.cases.any { it.start == from && it.end == to }) throw CorpusRefused("The case $from-$to already exists.")
        val updated = rebuild(seq, seq.cases + CorpusCase(from, to, true))
        save(updated)
        return updated
    }

    /** Switches a case ([from] and [to] given) or the whole sequence on or off. Returns how many cases changed. */
    fun setActive(ref: String, from: Int?, to: Int?, active: Boolean): Int {
        val seq = localSequence(ref)
        if ((from == null) != (to == null)) throw CorpusRefused("Give both the first and the last keypoint of the case, or neither.")
        if (from != null && seq.cases.none { it.start == from && it.end == to }) {
            throw CorpusRefused("The sequence has no case $from-$to. Cases: ${seq.cases.joinToString { "${it.start}-${it.end}" }}.")
        }
        var changed = 0
        val cases = seq.cases.map { c ->
            if ((from == null || (c.start == from && c.end == to)) && c.active != active) {
                changed++
                c.copy(active = active)
            } else {
                c
            }
        }
        if (changed > 0) save(rebuild(seq, cases))
        return changed
    }

    private fun rebuild(seq: CorpusSequence, cases: List<CorpusCase>) =
        try {
            CorpusSequence(seq.id, seq.label, seq.width, seq.height, seq.frames, seq.engines, cases)
        } catch (e: CorpusFormatException) {
            throw CorpusRefused(e.message ?: "The case is refused.")
        }

    private fun save(seq: CorpusSequence) = CorpusFile.save(store.manifestFile(seq.id), seq)

    // ---- remove ----

    /** Works out what would be deleted. Changes nothing. [case] limits it to one case; the last case takes the photos with it. */
    fun planRemoval(ref: String, case: Pair<Int, Int>?, includeLocal: Boolean, includeGithub: Boolean): RemovalPlan {
        if (!includeLocal && !includeGithub) throw CorpusRefused("Nothing to remove: both --local and --github were switched off.")
        if (includeGithub && remote == null && !includeLocal) throw CorpusRefused("GitHub is not set up (see the token in the user guide).")
        val id = resolveId(ref, includeGithub)
        val localHas = id in localIds()
        val remoteIds = if (includeGithub && remote != null) remote.remoteIds().toSet() else emptySet()
        val remoteHas = id in remoteIds
        if (!(includeLocal && localHas) && !(includeGithub && remoteHas)) {
            throw CorpusRefused("Sequence ${id.take(12)} is not stored where you asked.")
        }
        val localSeq = if (includeLocal && localHas) loadLocal(id).first else null
        val remoteSeq = if (includeGithub && remoteHas) remote?.remoteManifest(id) else null
        val label = (localSeq ?: remoteSeq)?.label
        val wanted = case?.let { CorpusCase(it.first, it.second) }
        if (wanted != null) {
            val found = listOfNotNull(localSeq, remoteSeq).any { s -> s.cases.any { it.start == wanted.start && it.end == wanted.end } }
            if (!found) throw CorpusRefused("The sequence has no case ${wanted.start}-${wanted.end}.")
        }
        val local = if (includeLocal && localHas) planLocal(id, localSeq, wanted) else null
        val github = if (includeGithub && remoteHas) planGithub(id, remoteSeq, wanted) else null
        return RemovalPlan(id, label, wanted, local, github)
    }

    private fun planLocal(id: String, seq: CorpusSequence?, case: CorpusCase?): SideRemoval {
        val dir = store.sequenceDir(id)
        if (seq == null) {
            return SideRemoval(
                true, listOf("the empty folders of ${id.take(12)} (the manifest is gone or unreadable, so no file is named)"),
                unknownIn(dir, emptySet()), files = emptyList(), note = "manifest",
            )
        }
        val rest = if (case == null) emptyList() else seq.cases.filterNot { it.start == case.start && it.end == case.end }
        if (case != null && rest.size == seq.cases.size) return SideRemoval(false, listOf("nothing: this side has no case ${case.start}-${case.end}"))
        if (case != null && rest.isNotEmpty()) {
            return SideRemoval(
                false, listOf("case ${case.start}-${case.end} from ${store.manifestFile(id).fileName} (the photos stay: ${rest.size} case(s) still use them)"),
                manifestAfter = rebuild(seq, rest),
            )
        }
        val frames = store.frameFiles(seq).filter { Files.exists(it, LinkOption.NOFOLLOW_LINKS) }
        val named = seq.frames.map { it.name }.toSet() + MANIFEST_NAMES
        val unknown = unknownIn(dir, named)
        val files = frames + listOfNotNull(store.manifestFile(id).takeIf { Files.exists(it, LinkOption.NOFOLLOW_LINKS) })
        val items = files.map { root.relativize(it).toString() }
        return SideRemoval(true, items, unknown, files = files)
    }

    private fun planGithub(id: String, seq: CorpusSequence?, case: CorpusCase?): SideRemoval {
        val r = remote ?: throw CorpusRefused("GitHub is not set up.")
        if (seq != null && case != null) {
            val rest = seq.cases.filterNot { it.start == case.start && it.end == case.end }
            if (rest.size == seq.cases.size) return SideRemoval(false, listOf("nothing: this side has no case ${case.start}-${case.end}"))
            if (rest.isNotEmpty()) {
                return SideRemoval(false, listOf("case ${case.start}-${case.end} from the catalogue's manifest (the packs stay)"), manifestAfter = rebuild(seq, rest))
            }
        }
        return SideRemoval(true, r.removalList(id))
    }

    /** Deletes what [plan] lists. Photos go only with the last case; a sequence stays listed until every file named is gone. */
    fun remove(plan: RemovalPlan, progress: (String) -> Unit = {}) {
        plan.local?.let { side ->
            val id = plan.id
            when {
                side.manifestAfter != null -> save(side.manifestAfter)
                side.dropsSequence -> {
                    for (f in side.files) deleteNamed(f)
                    cleanFolders(id)
                    Files.deleteIfExists(syncRecord(id))
                    progress("Deleted the local copy of ${id.take(12)}.")
                }
            }
        }
        plan.github?.let { side ->
            val r = remote ?: throw CorpusRefused("GitHub is not set up.")
            when {
                side.manifestAfter != null -> r.updateManifest(side.manifestAfter)
                side.dropsSequence -> {
                    r.deleteSequence(plan.id, progress)
                    Files.deleteIfExists(syncRecord(plan.id))
                }
            }
        }
    }

    /** Deletes one file the manifest names, only inside the corpus folder and never through a link. */
    private fun deleteNamed(file: Path) {
        val real = root.toAbsolutePath().normalize()
        val target = file.toAbsolutePath().normalize()
        if (!target.startsWith(real) || target == real) throw CorpusRefused("Refused to delete $file: it is outside the corpus folder.")
        if (Files.isSymbolicLink(target)) return
        if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) return
        try {
            Files.deleteIfExists(target)
        } catch (e: IOException) {
            throw CorpusRefused("Could not delete $file: ${e.message}. Run the removal again to finish it.")
        }
    }

    /** Removes the sequence folder and its `frames` folder when they are empty. Any other content is left. */
    private fun cleanFolders(id: String) {
        if (!SequenceId.isHash(id)) return
        val dir = store.sequenceDir(id)
        removeIfEmpty(dir.resolve(CorpusStore.FRAMES))
        removeIfEmpty(dir)
    }

    private fun removeIfEmpty(dir: Path) {
        if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) return
        val empty = Files.list(dir).use { it.findAny().isEmpty }
        if (empty) Files.deleteIfExists(dir)
    }

    private fun unknownIn(dir: Path, named: Set<String>): List<String> {
        if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) return emptyList()
        val out = ArrayList<String>()
        Files.list(dir).use { s ->
            for (p in s.toList()) {
                val name = p.fileName.toString()
                if (name == CorpusStore.FRAMES && Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) {
                    Files.list(p).use { f -> f.toList().filter { it.fileName.toString() !in named }.forEach { out += root.relativize(it).toString() } }
                } else if (name !in MANIFEST_NAMES) {
                    out += root.relativize(p).toString()
                }
            }
        }
        return out.sorted()
    }

    // ---- fetch ----

    /** Downloads the frames that are missing locally. [ref] null means every sequence on GitHub; without [from] and [to] every frame of it is wanted, otherwise only that case's. */
    fun fetch(ref: String?, from: Int?, to: Int?, progress: (String) -> Unit = {}): FetchReport {
        val r = remote ?: throw CorpusRefused("GitHub is not set up (see the token in the user guide).")
        if ((from == null) != (to == null)) throw CorpusRefused("Give both the first and the last keypoint of the case, or neither.")
        if (from != null && ref == null) throw CorpusRefused("A case needs its sequence: corpus fetch <sequence> <from> <to>.")
        val ids = if (ref == null) r.remoteIds() else listOf(resolveId(ref, true))
        val lines = ArrayList<String>()
        var total = 0
        for (id in ids) {
            val manifest = try {
                r.remoteManifest(id)
            } catch (e: GithubRefused) {
                if (ref != null) throw e
                lines += "${id.take(12)}: skipped (${e.message})"
                continue
            }
            if (manifest == null) {
                if (ref != null) throw CorpusRefused("Sequence ${id.take(12)} is not complete in the catalogue.")
                lines += "${id.take(12)}: skipped (not complete in the catalogue)"
                continue
            }
            val local = loadLocal(id).first
            val basis = local ?: manifest
            val cases = if (from == null) listOf(CorpusCase(1, basis.frames.size)) else {
                val c = basis.cases.firstOrNull { it.start == from && it.end == to }
                    ?: throw CorpusRefused("The sequence has no case $from-$to.")
                listOf(c)
            }
            val missing = missingFrames(manifest, cases)
            if (local == null) {
                // The manifest comes first, so a stopped fetch can be finished or removed.
                CorpusFile.save(store.manifestFile(id), manifest)
            }
            if (missing.isEmpty()) {
                lines += "${manifest.label} (${id.take(12)}): nothing missing."
                continue
            }
            val packDir = root.resolve(FETCHING).resolve(id)
            val result = r.fetchCase(
                id, missing.min(), missing.max(), packDir, store.sequenceDir(id).resolve(CorpusStore.FRAMES),
                progress = progress,
            )
            deleteWorkFolder(packDir)
            total += result.frames.size
            lines += "${manifest.label} (${id.take(12)}): fetched ${result.frames.size} frame(s) from ${result.packsDownloaded + result.packsReused} pack(s)."
        }
        return FetchReport(lines, total)
    }

    private fun missingFrames(seq: CorpusSequence, cases: List<CorpusCase>): Set<Int> {
        val out = sortedSetOf<Int>()
        for (c in cases) {
            for (n in c.start..c.end) {
                val f = seq.frames[n - 1]
                val file = store.sequenceDir(seq.id).resolve(CorpusStore.FRAMES).resolve(f.name)
                val ok = Files.isRegularFile(file) && try { Files.size(file) == f.size } catch (_: IOException) { false }
                if (!ok) out += n
            }
        }
        return out
    }

    private fun deleteWorkFolder(dir: Path) {
        if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) return
        Files.walk(dir).use { s -> s.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) } }
        removeIfEmpty(root.resolve(FETCHING))
    }

    // ---- sync ----

    /**
     * Compares the two catalogues. A sequence on one side only is sent or received with its photos. A changed manifest
     * (cases, settings) goes to the side that did not change it since the last sync. When both changed, or when there is
     * no record of a common state and they differ, it is a conflict: nothing is written and it is reported.
     */
    fun sync(progress: (String) -> Unit = {}): SyncReport {
        val r = remote ?: throw CorpusRefused("GitHub is not set up (see the token in the user guide).")
        val remoteIds = r.remoteIds().toSet()
        val localIds = localIds().toSet()
        val lines = ArrayList<String>()
        var sent = 0
        var received = 0
        var conflicts = 0
        var same = 0
        for (id in (localIds + remoteIds).sorted()) {
            val short = id.take(12)
            val local = if (id in localIds) loadLocal(id) else null
            if (local != null && local.first == null) {
                lines += "$short: skipped, the local manifest is not usable (${local.second})."
                continue
            }
            val remoteSeq = if (id in remoteIds) r.remoteManifest(id) else null
            if (id in remoteIds && remoteSeq == null) {
                if (local?.first == null) {
                    lines += "$short: skipped, it is unfinished or being removed on GitHub."
                    continue
                }
            }
            val l = local?.first
            when {
                l != null && remoteSeq == null -> {
                    val usable = store.open(id, deep = true)
                        ?: run { lines += "$short: skipped, the local copy is incomplete (${store.checkSequence(id, true)})"; null }
                    if (usable != null) {
                        val staging = root.resolve(UPLOADING).resolve(id)
                        try {
                            r.upload(usable, store.frameFiles(usable), staging, null) { progress(it) }
                        } finally {
                            deleteWorkFolder(staging)
                        }
                        writeRecord(id, usable)
                        sent++
                        lines += "${l.label} ($short): sent to GitHub."
                    }
                }
                l == null && remoteSeq != null -> {
                    val report = fetch(id, null, null, progress)
                    writeRecord(id, remoteSeq)
                    received++
                    lines += "${remoteSeq.label} ($short): received. ${report.lines.joinToString(" ")}"
                }
                l != null && remoteSeq != null -> {
                    val hl = digest(l)
                    val hr = digest(remoteSeq)
                    val base = readRecord(id)
                    when {
                        hl == hr -> {
                            writeRecord(id, l)
                            same++
                            lines += "${l.label} ($short): the same on both sides."
                        }
                        base == hr -> {
                            r.updateManifest(l)
                            writeRecord(id, l)
                            sent++
                            lines += "${l.label} ($short): your changes to the cases and settings were sent."
                        }
                        base == hl -> {
                            save(remoteSeq)
                            writeRecord(id, remoteSeq)
                            received++
                            lines += "${l.label} ($short): the changes on GitHub were received."
                        }
                        else -> {
                            conflicts++
                            lines += "${l.label} ($short): CONFLICT. The cases or settings differ " +
                                (if (base == null) "and there is no record of an earlier sync" else "and both sides changed since the last sync") +
                                ". Nothing was written. Remove one side's copy of the manifest or make them match, then sync again."
                        }
                    }
                }
            }
        }
        return SyncReport(lines, sent, received, conflicts, same)
    }

    private fun digest(seq: CorpusSequence): String =
        MessageDigest.getInstance("SHA-256").digest(CorpusFile.encode(seq).toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    private fun syncRecord(id: String): Path = root.resolve(SYNC).resolve(id)

    private fun readRecord(id: String): String? = try {
        Files.readString(syncRecord(id)).trim().takeIf { it.isNotEmpty() }
    } catch (_: IOException) {
        null
    }

    private fun writeRecord(id: String, seq: CorpusSequence) {
        val file = syncRecord(id)
        Files.createDirectories(file.parent)
        Files.writeString(file, digest(seq) + "\n")
    }

    // ---- helpers ----

    private fun localIds(): List<String> {
        if (!Files.isDirectory(root)) return emptyList()
        return Files.list(root).use { s ->
            s.filter { Files.isDirectory(it, LinkOption.NOFOLLOW_LINKS) && !it.fileName.toString().startsWith(".") }
                .map { it.fileName.toString() }.filter { SequenceId.isHash(it) }.sorted().toList()
        }
    }

    /** The manifest of a local folder, or the reason it cannot be read. */
    private fun loadLocal(id: String): Pair<CorpusSequence?, String?> {
        val file = store.manifestFile(id)
        if (!Files.isRegularFile(file)) return null to "The manifest is missing."
        return try {
            val s = CorpusFile.load(file)
            if (s.id != id) null to "The manifest belongs to another sequence." else s to null
        } catch (e: CorpusFormatException) {
            null to "The manifest is not usable: ${e.message}"
        } catch (e: IOException) {
            null to "The manifest cannot be read."
        }
    }

    /** A quick check (sizes only) of the frames of a local sequence. */
    private fun localProblem(seq: CorpusSequence): String? {
        val missing = missingFrames(seq, listOf(CorpusCase(1, seq.frames.size)))
        return if (missing.isEmpty()) null else "${missing.size} of ${seq.frames.size} frames are missing locally (corpus fetch gets them)."
    }

    private fun localSequence(ref: String): CorpusSequence {
        val id = resolveId(ref, false)
        return loadLocal(id).first ?: throw CorpusRefused(
            if (id in localIds()) "The local manifest of ${id.take(12)} is not usable: ${loadLocal(id).second}" else
                "Sequence ${id.take(12)} is not stored locally; run corpus fetch first.",
        )
    }

    /** [ref] is a full ID, the start of one (at least 4 characters) or a label. It must match exactly one sequence. */
    fun resolveId(ref: String, includeGithub: Boolean): String {
        val local = localIds()
        val remoteIds = if (includeGithub && remote != null) try { remote.remoteIds() } catch (_: GithubRefused) { emptyList() } else emptyList()
        val ids = (local + remoteIds).distinct()
        val byId = ids.filter { it == ref || (ref.length >= MIN_PREFIX && it.startsWith(ref.lowercase())) }
        if (byId.size == 1) return byId[0]
        if (byId.size > 1) throw CorpusRefused("'$ref' matches ${byId.size} sequences; write more of the ID.")
        val byLabel = ids.filter { id -> loadLocal(id).first?.label == ref }
        if (byLabel.size == 1) return byLabel[0]
        if (byLabel.size > 1) throw CorpusRefused("The label '$ref' is used by ${byLabel.size} sequences; use the ID.")
        throw CorpusRefused("No sequence matches '$ref'. Run corpus list.")
    }

    companion object {
        private const val SYNC = ".sync"
        private const val FETCHING = ".fetching"
        private const val UPLOADING = ".uploading"
        private const val MIN_PREFIX = 4
        private val MANIFEST_NAMES = setOf(CorpusStore.MANIFEST)
    }
}
