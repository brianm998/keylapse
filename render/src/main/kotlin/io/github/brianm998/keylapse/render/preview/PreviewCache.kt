package io.github.brianm998.keylapse.render.preview

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.FileTime

/**
 * Preview JPEGs on disk, one file per [PreviewKey], named by its hash. Holds at most [maxBytes]
 * (a limit, not a promise: files in use and the newest file are never removed) and removes the
 * least recently used files first.
 *
 * There is no stored index: the index is rebuilt from the files in [dir] when the cache opens, with
 * last use taken from each file's modified time (which [lookup] and [put] keep up to date). Files
 * are written under a temporary name and renamed, leftovers are deleted at start, and a missing or
 * damaged file is treated as a miss.
 *
 * Previews live only here. Nothing in the final render path reads this folder.
 */
class PreviewCache(
    val dir: Path,
    maxBytes: Long,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private class Entry(var size: Long, var lastUsed: Long, var seq: Long)

    /** A file kept from removal until closed. */
    class Lease internal constructor(val path: Path, private val onClose: () -> Unit) : AutoCloseable {
        private var closed = false
        override fun close() {
            if (!closed) { closed = true; onClose() }
        }
    }

    private val lock = Any()
    private val entries = HashMap<String, Entry>()
    private val pins = HashMap<String, Int>()
    private var seq = 0L
    private var total = 0L

    var maxBytes: Long = maxBytes
        get() = synchronized(lock) { field }
        set(value) {
            require(value >= 0) { "cache limit must not be negative" }
            synchronized(lock) { field = value; evict(keep = null) }
        }

    init {
        require(maxBytes >= 0) { "cache limit must not be negative" }
        Files.createDirectories(dir)
        rebuild()
        synchronized(lock) { evict(keep = null) }
    }

    val sizeBytes: Long get() = synchronized(lock) { total }
    val count: Int get() = synchronized(lock) { entries.size }

    private fun file(hash: String): Path = dir.resolve("$hash.jpg")

    private fun rebuild() {
        val found = ArrayList<Triple<String, Long, Long>>()
        Files.newDirectoryStream(dir).use { stream ->
            for (p in stream) {
                val name = p.fileName.toString()
                if (name.endsWith(".tmp")) { Files.deleteIfExists(p); continue }
                if (!name.endsWith(".jpg") || !Files.isRegularFile(p)) continue
                val size = Files.size(p)
                if (size == 0L) { Files.deleteIfExists(p); continue }
                found.add(Triple(name.removeSuffix(".jpg"), size, Files.getLastModifiedTime(p).toMillis()))
            }
        }
        synchronized(lock) {
            for ((hash, size, used) in found.sortedWith(compareBy({ it.third }, { it.first }))) {
                entries[hash] = Entry(size, used, seq++)
                total += size
            }
        }
    }

    /** The cached file for [key], marked as just used, or null if there is none or it is damaged. */
    fun lookup(key: PreviewKey): Path? = synchronized(lock) { lookupLocked(key.hash) }

    private fun lookupLocked(hash: String): Path? {
        val entry = entries[hash] ?: return null
        val p = file(hash)
        val ok = try { Files.isRegularFile(p) && Files.size(p) == entry.size && p.isJpeg() } catch (_: IOException) { false }
        if (!ok) { drop(hash, delete = true); return null }
        touch(hash, entry, p)
        return p
    }

    /** Like [lookup], and the file stays until the lease is closed. */
    fun acquire(key: PreviewKey): Lease? = synchronized(lock) {
        val p = lookupLocked(key.hash) ?: return null
        pins.merge(key.hash, 1, Int::plus)
        Lease(p) { release(key.hash) }
    }

    private fun release(hash: String) {
        synchronized(lock) {
            val n = (pins[hash] ?: 0) - 1
            if (n <= 0) pins.remove(hash) else pins[hash] = n
            evict(keep = null)
        }
    }

    /**
     * Moves [rendered] into the cache under [key] (temporary name, then rename) and returns the cached
     * file. Throws [IOException] if [rendered] is not a complete JPEG.
     */
    fun put(key: PreviewKey, rendered: Path): Path {
        if (!rendered.isJpeg()) throw IOException("not a complete JPEG: ${rendered.fileName}")
        val hash = key.hash
        val tmp = dir.resolve("$hash.${Thread.currentThread().id}.tmp")
        try {
            Files.move(rendered, tmp, StandardCopyOption.REPLACE_EXISTING)
            synchronized(lock) {
                val target = file(hash)
                try {
                    Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                    Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING)
                }
                val size = Files.size(target)
                entries.remove(hash)?.let { total -= it.size }
                val entry = Entry(size, clock(), seq++)
                entries[hash] = entry
                total += size
                touch(hash, entry, target)
                evict(keep = hash)
                return target
            }
        } finally {
            Files.deleteIfExists(tmp)
        }
    }

    /** Whether the file for [key] is held by a lease. */
    fun isInUse(key: PreviewKey): Boolean = synchronized(lock) { (pins[key.hash] ?: 0) > 0 }

    private fun touch(hash: String, entry: Entry, p: Path) {
        entry.lastUsed = clock()
        entry.seq = seq++
        try { Files.setLastModifiedTime(p, FileTime.fromMillis(entry.lastUsed)) } catch (_: IOException) { }
    }

    private fun drop(hash: String, delete: Boolean) {
        entries.remove(hash)?.let { total -= it.size }
        if (delete) try { Files.deleteIfExists(file(hash)) } catch (_: IOException) { }
    }

    private fun evict(keep: String?) {
        if (total <= maxBytes) return
        val order = entries.entries.sortedWith(compareBy({ it.value.lastUsed }, { it.value.seq }))
        for ((hash, _) in order) {
            if (total <= maxBytes) break
            if (hash == keep || (pins[hash] ?: 0) > 0) continue
            drop(hash, delete = true)
        }
    }
}
