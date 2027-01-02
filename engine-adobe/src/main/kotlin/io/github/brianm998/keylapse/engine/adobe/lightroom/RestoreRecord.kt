package io.github.brianm998.keylapse.engine.adobe.lightroom

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.Properties

/**
 * Remembers in [file] which catalog the user had, because Lightroom's own settings name Keylapse's catalog after an
 * export. [ownFolder] is where Keylapse builds its catalogs; a path in there is never taken for the user's.
 */
class RestoreRecord(private val file: Path, private val ownFolder: Path) {
    /**
     * The user's catalog, given the one Lightroom would open next. After a crash [next] is Keylapse's own, and the
     * recorded one is returned. Null when neither names one.
     */
    fun userCatalog(next: Path?): Path? = next?.takeUnless(::isOwn) ?: recorded()

    /** Writes [catalog] down, before Lightroom is started on another one. */
    fun remember(catalog: Path) {
        require(catalog.isAbsolute) { "Not an absolute path: $catalog" }
        require(!isOwn(catalog)) { "This is Keylapse's own catalog, not the user's: $catalog" }
        val folder = file.toAbsolutePath().parent
        Files.createDirectories(folder)
        val tmp = Files.createTempFile(folder, file.fileName.toString(), ".tmp")
        try {
            val p = Properties().apply { setProperty(KEY, catalog.toString()) }
            Files.newBufferedWriter(tmp).use { p.store(it, "The Lightroom catalog to open again") }
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(tmp)
        }
    }

    /** The catalog that still has to be opened again, or null. A file that cannot be read counts as none. */
    fun recorded(): Path? = try {
        val p = Properties()
        Files.newBufferedReader(file).use { p.load(it) }
        p.getProperty(KEY)?.let { Path.of(it) }?.takeIf { it.isAbsolute && !isOwn(it) }
    } catch (_: IOException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }

    /** The user's catalog is open again. */
    fun clear() {
        Files.deleteIfExists(file)
    }

    private fun isOwn(path: Path): Boolean = resolved(path).startsWith(resolved(ownFolder))

    /** The real path as far as it exists, so a link or `/var` for `/private/var` does not hide that two are the same. */
    private fun resolved(path: Path): Path {
        val full = path.toAbsolutePath().normalize()
        val existing = generateSequence(full) { it.parent }.firstOrNull { Files.exists(it) } ?: return full
        return try {
            existing.toRealPath().resolve(existing.relativize(full)).normalize()
        } catch (_: IOException) {
            full
        }
    }

    private companion object {
        const val KEY = "catalog"
    }
}
