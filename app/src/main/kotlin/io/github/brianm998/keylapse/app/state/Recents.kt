package io.github.brianm998.keylapse.app.state

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/** A project the user opened before: its file and the name shown for it. */
data class RecentEntry(val file: Path, val label: String)

/**
 * The recently opened projects, newest first, kept in one text file of `label<TAB>path` lines. A file that
 * cannot be read is an empty list; entries whose project file has gone are left out when listing.
 */
class RecentProjects(private val store: Path, private val limit: Int = 10) {
    private val lock = Any()

    fun list(): List<RecentEntry> = synchronized(lock) { load().filter { Files.isRegularFile(it.file) } }

    /** Puts [file] first, once. Failing to save the list never stops the user's work. */
    fun add(file: Path, label: String): List<RecentEntry> = synchronized(lock) {
        val clean = label.replace('\t', ' ').replace('\n', ' ')
        val kept = (listOf(RecentEntry(file, clean)) + load().filter { it.file != file }).take(limit)
        try {
            Files.createDirectories(store.toAbsolutePath().parent)
            val temp = Files.createTempFile(store.toAbsolutePath().parent, store.fileName.toString(), ".tmp")
            try {
                Files.writeString(temp, kept.joinToString("\n", postfix = "\n") { "${it.label}\t${it.file}" })
                Files.move(temp, store, StandardCopyOption.REPLACE_EXISTING)
            } finally {
                Files.deleteIfExists(temp)
            }
        } catch (_: IOException) {
        }
        kept.filter { Files.isRegularFile(it.file) }
    }

    private fun load(): List<RecentEntry> = try {
        Files.readAllLines(store).mapNotNull { line ->
            val parts = line.split('\t', limit = 2)
            if (parts.size == 2 && parts[1].isNotBlank()) RecentEntry(Path.of(parts[1]), parts[0]) else null
        }
    } catch (_: IOException) {
        emptyList()
    } catch (_: java.nio.file.InvalidPathException) {
        emptyList()
    }
}
