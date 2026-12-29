package io.github.brianm998.keylapse.transfer

import io.github.brianm998.keylapse.core.ImportNaming
import io.github.brianm998.keylapse.metadata.CardPhoto
import io.github.brianm998.keylapse.platform.DiskSpace
import io.github.brianm998.keylapse.platform.SourceFolderGuard
import io.github.brianm998.keylapse.platform.SourceFolderViolation
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.security.MessageDigest

/** Progress by files and bytes. [bytesDone] counts finished photos plus what the current one has copied. */
data class CopyProgress(
    val filesDone: Int,
    val filesTotal: Int,
    val bytesDone: Long,
    val bytesTotal: Long,
    val current: String?,
)

/** One photo that could not be copied, named by its path on the card. */
data class CopyFailure(val cardPath: String, val reason: String)

/** A photo that now exists in the destination as [target]. */
data class CopiedPhoto(val photo: CardPhoto, val target: Path)

/**
 * What an import did. [copied] holds every new file (including [renamed] and [withoutCaptureTime], which are
 * subsets of it). [stopped] is a message when the import ended early (card gone, disk full, cancelled);
 * [notAttempted] are the photos it never got to.
 */
class CopyResult(
    val copied: List<CopiedPhoto>,
    val alreadyThere: List<CopiedPhoto>,
    val renamed: List<CopiedPhoto>,
    val withoutCaptureTime: List<CopiedPhoto>,
    val failed: List<CopyFailure>,
    val notAttempted: List<CardPhoto>,
    val cancelled: Boolean,
    val stopped: String?,
    val warnings: List<String>,
) {
    /** True only when every selected photo is copied or already there. */
    val complete: Boolean get() = failed.isEmpty() && notAttempted.isEmpty() && !cancelled && stopped == null
}

/** Thrown before anything is created when the import must not start. */
class CopyRefused(message: String) : Exception(message)

/** Places where tests can inject failures. The defaults do the real thing. */
open class CopyHooks {
    /** Opens a card file for reading. */
    open fun openInput(path: Path): InputStream = Files.newInputStream(path)

    /** Wraps the stream that writes a part file. */
    open fun wrapOutput(part: Path, out: OutputStream): OutputStream = out

    /** Called just before a finished part file is renamed to [target]. */
    open fun beforeMove(target: Path) {}
}

/**
 * Copies photos from a card into a destination folder (D15). Never writes to the card, never replaces or changes
 * an existing destination file. Each copy goes to a hidden part file, is read back and compared by size and
 * SHA-256, gets the source's modification time and is renamed with `Files.move` (no replace, no atomic move,
 * which can overwrite on Unix).
 */
class CardCopy(
    private val diskSpace: DiskSpace,
    private val guard: SourceFolderGuard = SourceFolderGuard(),
    private val hooks: CopyHooks = CopyHooks(),
) {
    private class Stop(message: String) : Exception(message)
    private class Cancel : Exception()
    private class Mismatch(message: String) : Exception(message)

    private class Outcome(val target: Path, val alreadyThere: Boolean, val renamed: Boolean)

    /** Checks everything that can be checked before copying. Throws [CopyRefused]; creates nothing. */
    fun preflight(cardRoot: Path, destination: Path, photos: List<CardPhoto>, rename: Boolean = true): List<String> {
        val warnings = ArrayList<String>()
        val src = realPath(cardRoot)
        val dst = realPath(destination)
        if (dst == src) throw CopyRefused("The destination is the card itself: $destination")
        if (dst.startsWith(src)) throw CopyRefused("The destination is inside the card: $destination")
        if (src.startsWith(dst)) throw CopyRefused("The card is inside the destination folder: $destination")
        try {
            guard.check(destination.resolve("x"))
        } catch (e: SourceFolderViolation) {
            throw CopyRefused(e.message ?: "The destination is inside a source folder")
        }
        var existing: Path? = destination.toAbsolutePath().normalize()
        while (existing != null && !Files.exists(existing)) existing = existing.parent
        if (existing == null || !Files.isDirectory(existing) || !Files.isWritable(existing)) {
            throw CopyRefused("The destination is not writable: $destination")
        }
        val needed = bytesToCopy(destination, photos, rename)
        val free = diskSpace.freeBytes(destination)
        if (free == null) {
            warnings += "The free space on the destination is unknown."
        } else if (free < needed + MARGIN) {
            throw CopyRefused(
                "Not enough space on the destination: ${free / MIB} MiB free, " +
                    "${needed / MIB} MiB to copy plus a ${MARGIN / MIB} MiB margin.",
            )
        }
        return warnings
    }

    private fun bytesToCopy(destination: Path, photos: List<CardPhoto>, rename: Boolean): Long {
        var needed = 0L
        for (p in photos) {
            val t = destination.resolve(ImportNaming.fileName(p.path.fileName.toString(), p.localCaptureTime, rename))
            val there = try {
                Files.isRegularFile(t) && Files.size(t) == p.size
            } catch (e: IOException) {
                false
            }
            if (!there) needed += p.size
        }
        return needed
    }

    /**
     * For several folders on one disk: checks once that the free space at [parent] holds everything that is still
     * to be copied into all of them. Each folder is still checked by [preflight]. Throws [CopyRefused].
     */
    fun checkTotalSpace(parent: Path, targets: List<Pair<Path, List<CardPhoto>>>, rename: Boolean = true) {
        val needed = targets.sumOf { (dir, photos) -> bytesToCopy(dir, photos, rename) }
        val free = diskSpace.freeBytes(parent) ?: return
        if (free < needed + MARGIN) {
            throw CopyRefused(
                "Not enough space on the destination for all the sequences: ${free / MIB} MiB free, " +
                    "${needed / MIB} MiB to copy plus a ${MARGIN / MIB} MiB margin.",
            )
        }
    }

    /**
     * Copies [photos] from the card at [cardRoot] into [destination], in capture order. [isCancelled] is checked
     * at least every few megabytes; on cancel the current part file is deleted and finished copies stay.
     */
    fun copy(
        cardRoot: Path,
        destination: Path,
        photos: List<CardPhoto>,
        rename: Boolean = true,
        isCancelled: () -> Boolean = { false },
        progress: (CopyProgress) -> Unit = {},
    ): CopyResult {
        val warnings = preflight(cardRoot, destination, photos, rename)
        Files.createDirectories(destination)
        val ordered = photos.sortedWith(
            compareBy<CardPhoto, java.time.LocalDateTime?>(nullsLast()) { it.localCaptureTime }.thenBy { it.relativePath },
        )
        val names = ordered.map { ImportNaming.fileName(it.path.fileName.toString(), it.localCaptureTime, rename) }
        // Only leftovers for names this import is about to write.
        for (n in names) {
            try {
                Files.deleteIfExists(partFile(destination, n))
            } catch (_: IOException) {
            }
        }
        val copied = ArrayList<CopiedPhoto>()
        val already = ArrayList<CopiedPhoto>()
        val renamed = ArrayList<CopiedPhoto>()
        val noTime = ArrayList<CopiedPhoto>()
        val failed = ArrayList<CopyFailure>()
        val total = ordered.sumOf { it.size }
        var done = 0L
        var stopped: String? = null
        var cancelled = false
        var index = 0
        progress(CopyProgress(0, ordered.size, 0, total, null))
        while (index < ordered.size) {
            val photo = ordered[index]
            if (isCancelled()) {
                cancelled = true
                break
            }
            val base = done
            val report = { bytes: Long ->
                progress(CopyProgress(index, ordered.size, base + bytes, total, photo.relativePath))
            }
            var reason = ""
            var outcome: Outcome? = null
            try {
                for (attempt in 1..2) {
                    try {
                        outcome = place(photo, names[index], destination, isCancelled, report)
                        break
                    } catch (e: Mismatch) {
                        reason = e.message ?: "mismatch"
                    } catch (e: IOException) {
                        if (!Files.isDirectory(cardRoot)) throw Stop("The card is no longer available: $cardRoot")
                        val full = diskSpace.freeBytes(destination)?.let { it < photo.size } == true ||
                            FULL.containsMatchIn(e.message.orEmpty())
                        if (full) throw Stop("The destination disk is full.")
                        reason = e.message ?: e.javaClass.simpleName
                    }
                }
            } catch (e: Cancel) {
                cancelled = true
                break
            } catch (e: Stop) {
                stopped = e.message
                break
            }
            if (outcome == null) {
                failed += CopyFailure(photo.relativePath, reason)
            } else {
                val item = CopiedPhoto(photo, outcome.target)
                if (outcome.alreadyThere) {
                    already += item
                } else {
                    copied += item
                    if (outcome.renamed) renamed += item
                    if (photo.localCaptureTime == null) noTime += item
                }
            }
            done += photo.size
            index++
            progress(CopyProgress(index, ordered.size, done, total, null))
        }
        return CopyResult(
            copied, already, renamed, noTime, failed, ordered.drop(index), cancelled, stopped, warnings,
        )
    }

    /** Finds a free name, copies and verifies. Cleans up its part file whatever happens. */
    private fun place(
        photo: CardPhoto,
        firstName: String,
        destination: Path,
        isCancelled: () -> Boolean,
        report: (Long) -> Unit,
    ): Outcome {
        var sourceHash: String? = null
        val lazyHash = { sourceHash ?: hashOf(photo.path).also { sourceHash = it } }
        fun same(existing: Path): Boolean =
            Files.isRegularFile(existing) && Files.size(existing) == photo.size && hashOf(existing) == lazyHash()

        var n = 1
        fun nameFor(k: Int) = if (k == 1) firstName else ImportNaming.alternative(firstName, k)
        // Pick the first name that is free, or that already holds an identical file.
        fun pick(): Pair<Int, Boolean> {
            while (true) {
                val t = destination.resolve(nameFor(n))
                if (!Files.exists(t, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return n to false
                if (same(t)) return n to true
                n++
            }
        }
        val (first, isThere) = pick()
        n = first
        if (isThere) return Outcome(destination.resolve(nameFor(n)), true, n > 1)
        val part = partFile(destination, firstName)
        try {
            val hash = writePart(photo, part, isCancelled, report)
            while (true) {
                val target = destination.resolve(nameFor(n))
                try {
                    hooks.beforeMove(target)
                    Files.move(part, target)
                    return Outcome(target, false, n > 1)
                } catch (e: FileAlreadyExistsException) {
                    sourceHash = hash
                    if (same(target)) {
                        Files.deleteIfExists(part)
                        return Outcome(target, true, n > 1)
                    }
                    n++
                    // The next name may exist too.
                    val (next, there) = pick()
                    n = next
                    if (there) {
                        Files.deleteIfExists(part)
                        return Outcome(destination.resolve(nameFor(n)), true, n > 1)
                    }
                }
            }
        } finally {
            try {
                Files.deleteIfExists(part)
            } catch (_: IOException) {
            }
        }
    }

    /** Copies to [part], reads it back and checks size and hash. Returns the hash. */
    private fun writePart(photo: CardPhoto, part: Path, isCancelled: () -> Boolean, report: (Long) -> Unit): String {
        val digest = MessageDigest.getInstance("SHA-256")
        var count = 0L
        var sinceCheck = 0L
        val mtime = Files.getLastModifiedTime(photo.path)
        val buf = ByteArray(BUFFER)
        hooks.openInput(photo.path).use { input ->
            FileOutputStream(part.toFile()).use { fos ->
                val out = hooks.wrapOutput(part, fos)
                while (true) {
                    val r = input.read(buf)
                    if (r < 0) break
                    digest.update(buf, 0, r)
                    out.write(buf, 0, r)
                    count += r
                    sinceCheck += r
                    if (sinceCheck >= CHECK_EVERY) {
                        sinceCheck = 0
                        if (isCancelled()) throw Cancel()
                        report(count)
                    }
                }
                out.flush()
                fos.fd.sync()
                if (out !== fos) out.close()
            }
        }
        if (isCancelled()) throw Cancel()
        val expected = hex(digest.digest())
        val size = Files.size(part)
        if (size != count) throw Mismatch("The copy has $size bytes, the original $count.")
        val back = hashOf(part, isCancelled)
        if (back != expected) throw Mismatch("The copy does not match the original (SHA-256 differs).")
        Files.setLastModifiedTime(part, FileTime.from(mtime.toInstant()))
        report(count)
        return expected
    }

    private fun hashOf(path: Path, isCancelled: () -> Boolean = { false }): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(BUFFER)
        var sinceCheck = 0L
        Files.newInputStream(path).use { input ->
            while (true) {
                val r = input.read(buf)
                if (r < 0) break
                digest.update(buf, 0, r)
                sinceCheck += r
                if (sinceCheck >= CHECK_EVERY) {
                    sinceCheck = 0
                    if (isCancelled()) throw Cancel()
                }
            }
        }
        return hex(digest.digest())
    }

    private fun partFile(destination: Path, name: String): Path = destination.resolve(".$name.keylapse-part")

    /** The real path, following symbolic links, also when the end of the path does not exist yet. */
    private fun realPath(p: Path): Path {
        val abs = p.toAbsolutePath().normalize()
        var existing: Path? = abs
        while (existing != null && !Files.exists(existing)) existing = existing.parent
        if (existing == null) return abs
        val real = existing.toRealPath()
        return real.resolve(existing.relativize(abs).toString()).normalize()
    }

    private fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }

    companion object {
        const val MIB = 1024L * 1024
        const val MARGIN = 1024L * MIB
        private const val BUFFER = 256 * 1024
        private const val CHECK_EVERY = 4L * 1024 * 1024
        private val FULL = Regex("(?i)no space|not enough space|disk full|quota")
    }
}
