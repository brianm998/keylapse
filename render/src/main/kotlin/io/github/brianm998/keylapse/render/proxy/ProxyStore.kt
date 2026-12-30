package io.github.brianm998.keylapse.render.proxy

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.FileTime
import java.security.MessageDigest

/**
 * Everything that decides what a proxy contains. A proxy whose key is unchanged is never built again; one whose
 * source was replaced (other size or modified time) or whose converter changed has another key, so it is stale.
 */
data class ProxyKey(
    val source: String,
    val sourceSize: Long,
    val sourceModifiedMillis: Long,
    val converterVersion: String,
    val factor: Int,
    val formatVersion: Int = FORMAT_VERSION,
) {
    val canonical: String by lazy {
        buildString {
            append("proxy\n")
            append("format=").append(formatVersion).append('\n')
            append("source=").append(source).append('\n')
            append("size=").append(sourceSize).append('\n')
            append("modified=").append(sourceModifiedMillis).append('\n')
            append("converter=").append(converterVersion).append('\n')
            append("factor=").append(factor).append('\n')
        }
    }

    /** Hex SHA-256 of [canonical]; the file name in the store. */
    val hash: String by lazy {
        MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }

    companion object {
        /** Raised when the way proxies are made changes; old files are then never found again. */
        const val FORMAT_VERSION = 1

        /** Reads the source's size and modified time. Throws [IOException] if it is missing. */
        fun of(source: Path, converterVersion: String, factor: Int) = ProxyKey(
            source.toAbsolutePath().normalize().toString(),
            Files.size(source),
            Files.getLastModifiedTime(source).toMillis(),
            converterVersion,
            factor,
        )
    }
}

/**
 * Proxy DNGs on disk, one file per [ProxyKey], named by its hash. The same ideas as
 * [io.github.brianm998.keylapse.render.preview.PreviewCache]: no stored index (rebuilt from the files at start,
 * last use taken from each file's modified time), files written under a temporary name and renamed, leftovers
 * deleted at start, a damaged file treated as missing. Holds at most [maxBytes], removing the least recently
 * used first and never a file held by a [Lease] (or the one just added).
 *
 * Proxies live only here. Nothing in the final render path reads this folder.
 */
class ProxyStore(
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
            require(value >= 0) { "store limit must not be negative" }
            synchronized(lock) { field = value; evict(keep = null) }
        }

    init {
        require(maxBytes >= 0) { "store limit must not be negative" }
        Files.createDirectories(dir)
        rebuild()
        synchronized(lock) { evict(keep = null) }
    }

    val sizeBytes: Long get() = synchronized(lock) { total }
    val count: Int get() = synchronized(lock) { entries.size }

    private fun file(hash: String): Path = dir.resolve("$hash.dng")

    private fun rebuild() {
        val found = ArrayList<Triple<String, Long, Long>>()
        Files.newDirectoryStream(dir).use { stream ->
            for (p in stream) {
                val name = p.fileName.toString()
                if (!Files.isRegularFile(p, java.nio.file.LinkOption.NOFOLLOW_LINKS)) continue
                if (name.endsWith(".tmp")) { Files.deleteIfExists(p); continue }
                if (!name.endsWith(".dng")) continue
                val size = Files.size(p)
                if (size == 0L || !looksComplete(p)) { Files.deleteIfExists(p); continue }
                found.add(Triple(name.removeSuffix(".dng"), size, Files.getLastModifiedTime(p).toMillis()))
            }
        }
        synchronized(lock) {
            for ((hash, size, used) in found.sortedWith(compareBy({ it.third }, { it.first }))) {
                entries[hash] = Entry(size, used, seq++)
                total += size
            }
        }
    }

    /** Whether a proxy for [key] is stored. Does not count as a use. */
    fun has(key: ProxyKey): Boolean = synchronized(lock) { entries.containsKey(key.hash) }

    /** The stored file for [key], marked as just used, or null if there is none or it is damaged. */
    fun lookup(key: ProxyKey): Path? = synchronized(lock) { lookupLocked(key.hash) }

    private fun lookupLocked(hash: String): Path? {
        val entry = entries[hash] ?: return null
        val p = file(hash)
        val ok = try { Files.isRegularFile(p) && Files.size(p) == entry.size && looksComplete(p) } catch (_: IOException) { false }
        if (!ok) { drop(hash); return null }
        touch(entry, p)
        return p
    }

    /** Like [lookup], and the file stays until the lease is closed. */
    fun acquire(key: ProxyKey): Lease? = synchronized(lock) {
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

    /** Whether the file for [key] is held by a lease. */
    fun isInUse(key: ProxyKey): Boolean = synchronized(lock) { (pins[key.hash] ?: 0) > 0 }

    /**
     * Moves [built] into the store under [key] (temporary name, then rename) and returns the stored file. Throws
     * [IOException] if [built] is not a complete mosaic DNG.
     */
    fun put(key: ProxyKey, built: Path): Path {
        if (!looksComplete(built)) throw IOException("not a complete proxy DNG: ${built.fileName}")
        val hash = key.hash
        val tmp = dir.resolve("$hash.${Thread.currentThread().id}.tmp")
        try {
            Files.move(built, tmp, StandardCopyOption.REPLACE_EXISTING)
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
                touch(entry, target)
                evict(keep = hash)
                return target
            }
        } finally {
            Files.deleteIfExists(tmp)
        }
    }

    private fun touch(entry: Entry, p: Path) {
        entry.lastUsed = clock()
        entry.seq = seq++
        try { Files.setLastModifiedTime(p, FileTime.fromMillis(entry.lastUsed)) } catch (_: IOException) { }
    }

    private fun drop(hash: String) {
        entries.remove(hash)?.let { total -= it.size }
        try { Files.deleteIfExists(file(hash)) } catch (_: IOException) { }
    }

    private fun evict(keep: String?) {
        if (total <= maxBytes) return
        val order = entries.entries.sortedWith(compareBy({ it.value.lastUsed }, { it.value.seq }))
        for ((hash, _) in order) {
            if (total <= maxBytes) break
            if (hash == keep || (pins[hash] ?: 0) > 0) continue
            drop(hash)
        }
    }

    private companion object {
        /** The header, the directories and the pixels all have to be where the file says they are. */
        fun looksComplete(p: Path): Boolean = try {
            MosaicDng.inspect(p).let { it.stripOffset + it.stripBytes == it.fileBytes && !it.hasDigests }
        } catch (_: MosaicRefused) {
            false
        } catch (_: IOException) {
            false
        }
    }
}
