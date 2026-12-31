package io.github.brianm998.keylapse.corpus

import io.github.brianm998.keylapse.core.corpus.CorpusCase
import io.github.brianm998.keylapse.platform.AppDirs
import io.github.brianm998.keylapse.platform.DiskSpace
import io.github.brianm998.keylapse.platform.FileCloner
import io.github.brianm998.keylapse.platform.SourceFolderGuard
import io.github.brianm998.keylapse.platform.SourceFolderViolation
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.security.MessageDigest

/** Where the corpus lives: the folder on the one line of [configFile], otherwise `test-corpus` in the data folder [DESIGN]. */
object CorpusLocation {
    const val DEFAULT_FOLDER = "test-corpus"

    fun resolve(configFile: Path, appDirs: AppDirs): Path {
        val configured = try {
            if (Files.isRegularFile(configFile)) {
                Files.readAllLines(configFile).firstOrNull()?.trim()?.takeIf { it.isNotEmpty() }
            } else {
                null
            }
        } catch (e: IOException) {
            null
        }
        return configured?.let { Path.of(it) } ?: appDirs.dataDir.resolve(DEFAULT_FOLDER)
    }
}

/** Thrown before anything is copied when the add must not start. The message is meant for the user. */
class CorpusRefused(message: String) : Exception(message)

/** Free space and what an add needs, for the export dialog. [needed] excludes frames already verified from an earlier try. */
data class CorpusSpace(val free: Long?, val needed: Long, val margin: Long) {
    val enough: Boolean get() = free == null || free >= needed + margin
}

/** Why a stored sequence is not usable. */
data class CorpusProblem(val id: String, val reason: String)

/** What the store knows about its folders. [usable] are complete and verified; [problems] must not be offered. */
class CorpusListing(val usable: List<CorpusSequence>, val problems: List<CorpusProblem>)

class AddResult(val sequence: CorpusSequence, val alreadyStored: Boolean, val framesCopied: Int, val framesReused: Int)

/**
 * The local corpus folder [DESIGN]. Layout: `<root>/<id>/sequence.json` and `<root>/<id>/frames/<name>`, plus
 * `<root>/.adding/<key>/frames` for an add in progress (a frame appears there only after its copy is verified). A sequence folder appears with one rename, after its manifest is
 * written, so a folder without a complete manifest and all frames is never usable. The source files are only read.
 */
class CorpusStore(
    val root: Path,
    private val diskSpace: DiskSpace,
    private val cloner: FileCloner,
    private val guard: SourceFolderGuard = SourceFolderGuard(),
    private val margin: Long = DEFAULT_MARGIN,
) {
    private val adding: Path get() = root.resolve(ADDING)

    fun sequenceDir(id: String): Path = root.resolve(id)

    fun manifestFile(id: String): Path = sequenceDir(id).resolve(MANIFEST)

    /** The frame files of a stored sequence, in sequence order. */
    fun frameFiles(sequence: CorpusSequence): List<Path> =
        sequence.frames.map { sequenceDir(sequence.id).resolve(FRAMES).resolve(it.name) }

    /** Free space on the corpus volume and what adding [files] needs now. Reads sizes only. */
    fun space(files: List<Path>): CorpusSpace {
        val plan = plan(files)
        val needed = plan.files.sumOf { f ->
            val staged = plan.stage.resolve(FRAMES).resolve(f.fileName.toString())
            if (Files.isRegularFile(staged) && Files.size(staged) == Files.size(f)) 0L else Files.size(f)
        }
        return CorpusSpace(diskSpace.freeBytes(root), needed, margin)
    }

    /**
     * Stores the photos [files] (in sequence order) and their settings. A sequence already stored is not copied again;
     * only its settings and cases are replaced. [isCancelled] is checked between frames. An add that stops goes on
     * from the frames already verified when it is run again with the same files.
     */
    fun add(
        files: List<Path>,
        label: String,
        width: Int,
        height: Int,
        engines: List<EngineSettings>,
        cases: List<CorpusCase> = emptyList(),
        isCancelled: () -> Boolean = { false },
        progress: (done: Int, total: Int) -> Unit = { _, _ -> },
    ): AddResult {
        val plan = plan(files)
        val created = try {
            CorpusSequence.create(label, width, height, describe(plan.files), engines, cases)
        } catch (e: IOException) {
            throw CorpusRefused("Could not read the photos: ${e.message}")
        }
        if (checkSequence(created.id, deep = true) == null) {
            val existing = CorpusFile.load(manifestFile(created.id))
            val updated = CorpusSequence(created.id, existing.label, existing.width, existing.height, existing.frames, engines, cases)
            CorpusFile.save(manifestFile(created.id), updated)
            return AddResult(updated, true, 0, plan.files.size)
        }
        val stage = plan.stage
        val staged = stage.resolve(FRAMES)
        Files.createDirectories(staged)
        val reuse = created.frames.withIndex().filter { (_, f) -> verified(staged.resolve(f.name), f) }.map { it.index }.toSet()
        val needed = created.frames.withIndex().filter { it.index !in reuse }.sumOf { it.value.size }
        val free = diskSpace.freeBytes(root)
        if (free != null && free < needed + margin) {
            throw CorpusRefused(
                "Not enough space for the corpus: ${free / MIB} MiB free, ${needed / MIB} MiB to copy " +
                    "plus a ${margin / MIB} MiB margin.",
            )
        }
        var copied = 0
        created.frames.forEachIndexed { i, frame ->
            if (isCancelled()) throw CorpusRefused("Cancelled; the frames copied so far are kept.")
            if (i !in reuse) {
                copyFrame(plan.files[i], staged.resolve(frame.name), frame)
                copied++
            }
            progress(i + 1, plan.files.size)
        }
        deleteTree(sequenceDir(created.id)) // a damaged or partial folder of the same ID is replaced
        CorpusFile.save(stage.resolve(MANIFEST), created)
        Files.move(stage, sequenceDir(created.id))
        return AddResult(created, false, copied, reuse.size)
    }

    private fun describe(files: List<Path>) = FrameHashing.describe(files)

    private fun verified(file: Path, frame: CorpusFrame): Boolean = try {
        Files.isRegularFile(file) && Files.size(file) == frame.size && FrameHashing.sha256(file) == frame.sha256
    } catch (_: IOException) {
        false
    }

    /** Lists the sequences. A sequence is usable only when its manifest loads and every frame has the stored size and hash. */
    fun list(deep: Boolean = true): CorpusListing {
        val usable = ArrayList<CorpusSequence>()
        val problems = ArrayList<CorpusProblem>()
        if (!Files.isDirectory(root)) return CorpusListing(usable, problems)
        val ids = Files.list(root).use { s ->
            s.filter { Files.isDirectory(it, LinkOption.NOFOLLOW_LINKS) && !it.fileName.toString().startsWith(".") }
                .map { it.fileName.toString() }.sorted().toList()
        }
        for (id in ids) {
            val reason = checkSequence(id, deep)
            if (reason == null) usable += CorpusFile.load(manifestFile(id)) else problems += CorpusProblem(id, reason)
        }
        return CorpusListing(usable, problems)
    }

    /** The sequence [id] if it is usable, else null. */
    fun open(id: String, deep: Boolean = true): CorpusSequence? =
        if (checkSequence(id, deep) == null) CorpusFile.load(manifestFile(id)) else null

    /** Null when the sequence is complete and intact, else the reason it is not. */
    fun checkSequence(id: String, deep: Boolean): String? {
        val manifest = manifestFile(id)
        if (!Files.isRegularFile(manifest)) return "The manifest is missing."
        val seq = try {
            CorpusFile.load(manifest)
        } catch (e: CorpusFormatException) {
            return "The manifest is not complete: ${e.message}"
        } catch (e: IOException) {
            return "The manifest cannot be read: ${e.message}"
        }
        if (seq.id != id) return "The manifest belongs to another sequence (${seq.id})."
        for (f in seq.frames) {
            val file = sequenceDir(id).resolve(FRAMES).resolve(f.name)
            if (!Files.isRegularFile(file)) return "Frame ${f.name} is missing."
            val size = try {
                Files.size(file)
            } catch (e: IOException) {
                return "Frame ${f.name} cannot be read."
            }
            if (size != f.size) return "Frame ${f.name} has $size bytes, expected ${f.size}."
            if (deep) {
                val hash = try {
                    FrameHashing.sha256(file)
                } catch (e: IOException) {
                    return "Frame ${f.name} cannot be read."
                }
                if (hash != f.sha256) return "Frame ${f.name} has changed (SHA-256 differs)."
            }
        }
        return null
    }

    // ---- the state last known to be the same here and on GitHub ----

    /** Identifies the manifest of [sequence]: the same text gives the same digest. */
    fun digest(sequence: CorpusSequence): String =
        MessageDigest.getInstance("SHA-256").digest(CorpusFile.encode(sequence).toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    /**
     * Remembers that GitHub now holds exactly [sequence]. Whoever sends or receives a manifest must call it: without the
     * record, `corpus sync` cannot tell which side changed later and reports a conflict.
     */
    fun markSynced(sequence: CorpusSequence) {
        val file = syncRecord(sequence.id)
        Files.createDirectories(file.parent)
        Files.writeString(file, digest(sequence) + "\n")
    }

    /** The [digest] of the last [markSynced], or null when there is no record. */
    fun syncedDigest(id: String): String? = try {
        Files.readString(syncRecord(id)).trim().takeIf { it.isNotEmpty() }
    } catch (_: IOException) {
        null
    }

    fun forgetSynced(id: String) {
        Files.deleteIfExists(syncRecord(id))
    }

    private fun syncRecord(id: String): Path = root.resolve(SYNC).resolve(id)

    /** Removes unfinished adds. Finished sequences are not touched. */
    fun discardUnfinished() = deleteTree(adding)

    private class Plan(val files: List<Path>, val stage: Path)

    private fun plan(files: List<Path>): Plan {
        if (files.size < 2) throw CorpusRefused("A sequence needs at least 2 photos, got ${files.size}.")
        val names = files.map { it.fileName.toString() }
        if (names.toSet().size != names.size) throw CorpusRefused("Two photos have the same file name.")
        val realRoot = realPath(root)
        val realFiles = files.map { f ->
            if (!Files.isRegularFile(f)) throw CorpusRefused("Not a photo file: $f")
            f.toRealPath()
        }
        val sourceDirs = (files.map { it.toAbsolutePath().normalize().parent } + realFiles.map { it.parent })
            .filterNotNull().map { realPath(it) }.toSet()
        for (dir in sourceDirs) {
            if (realRoot == dir || realRoot.startsWith(dir)) {
                throw CorpusRefused("The corpus folder $root is inside the source folder $dir.")
            }
            if (dir.startsWith(realRoot)) throw CorpusRefused("The source folder $dir is inside the corpus folder $root.")
        }
        try {
            guard.check(root.resolve("x"))
        } catch (e: SourceFolderViolation) {
            throw CorpusRefused(e.message ?: "The corpus folder is inside a source folder.")
        }
        val key = MessageDigest.getInstance("SHA-256").let { d ->
            for ((i, f) in realFiles.withIndex()) {
                d.update("${names[i]}\t$f\t${Files.size(f)}\t${Files.getLastModifiedTime(f).toMillis()}\n".toByteArray())
            }
            d.digest().joinToString("") { "%02x".format(it) }.take(32)
        }
        return Plan(files, adding.resolve(key))
    }

    /** Copies [source] to [target] under a temporary name, checks size and hash of the copy against [frame], renames. */
    private fun copyFrame(source: Path, target: Path, frame: CorpusFrame) {
        val part = target.resolveSibling(".${target.fileName}.part")
        Files.deleteIfExists(part)
        Files.deleteIfExists(target)
        try {
            val mtime = Files.getLastModifiedTime(source)
            cloner.clone(source, part)
            val size = Files.size(part)
            if (size != frame.size) throw CorpusRefused("The copy of ${source.fileName} has $size bytes, expected ${frame.size}.")
            if (FrameHashing.sha256(part) != frame.sha256) {
                throw CorpusRefused("The copy of ${source.fileName} does not match what was read (SHA-256 differs).")
            }
            Files.setLastModifiedTime(part, FileTime.from(mtime.toInstant()))
            Files.move(part, target)
        } catch (e: IOException) {
            throw CorpusRefused("Could not copy ${source.fileName}: ${e.message}")
        } finally {
            Files.deleteIfExists(part)
        }
    }

    private fun deleteTree(dir: Path) {
        if (!Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) return
        Files.walk(dir).use { s -> s.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) } }
    }

    /** The real path, following symbolic links, also when the end of the path does not exist yet. */
    private fun realPath(p: Path): Path {
        val abs = p.toAbsolutePath().normalize()
        var existing: Path? = abs
        while (existing != null && !Files.exists(existing)) existing = existing.parent
        if (existing == null) return abs
        return existing.toRealPath().resolve(existing.relativize(abs).toString()).normalize()
    }

    companion object {
        const val MANIFEST = "sequence.json"
        const val FRAMES = "frames"
        private const val ADDING = ".adding"
        private const val SYNC = ".sync"
        const val MIB = 1024L * 1024
        const val DEFAULT_MARGIN = 256L * MIB
    }
}
