package io.github.brianm998.keylapse.render

import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

/** Puts developed photos in the folder the user chose. It never replaces a file. */
object PhotoFiles {
    /** `<name>_00001.<ext>`: the frame's number in the sequence, so a failed frame leaves a visible gap. */
    fun fileName(name: String, frame: Int, extension: String): String =
        "${name}_${frame.toString().padStart(5, '0')}.$extension"

    fun pattern(name: String, extension: String) = Regex(Regex.escape(name) + "_\\d{5,}\\." + Regex.escape(extension))

    fun sameVolume(a: Path, b: Path): Boolean = try {
        Files.getFileStore(a) == Files.getFileStore(b)
    } catch (_: IOException) {
        false
    }

    /**
     * Moves [from] to [to]. On one volume that is a rename; on another it is a copy that is checked for size and
     * checksum before the working copy is deleted. Returns the size and checksum of the placed file.
     */
    fun place(from: Path, to: Path, sameVolume: Boolean): JournalPhoto {
        if (Files.exists(to, NOFOLLOW_LINKS)) throw FileAlreadyExistsException(to.toString())
        val name = to.fileName.toString()
        if (sameVolume) {
            Files.move(from, to)
            return JournalPhoto(name, Files.size(to), RenderJournal.sha256(to))
        }
        val size = Files.size(from)
        try {
            Files.copy(from, to)
            val sha = RenderJournal.sha256(to)
            if (Files.size(to) != size || RenderJournal.sha256(from) != sha) {
                throw IOException("The copy of ${from.fileName} to $to does not match the original")
            }
            Files.delete(from)
            return JournalPhoto(name, size, sha)
        } catch (e: IOException) {
            if (e !is FileAlreadyExistsException) Files.deleteIfExists(to)
            throw e
        }
    }
}
