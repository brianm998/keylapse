package io.github.brianm998.keylapse.corpus

import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest

/** Reads photo files to describe them. Never creates, changes or deletes anything in the folder it reads. */
object FrameHashing {
    /** SHA-256 of the file's bytes as lowercase hex. */
    fun sha256(file: Path): String {
        val digest = MessageDigest.getInstance("SHA-256")
        Files.newInputStream(file).use { input ->
            val buffer = ByteArray(1 shl 16)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /** Describes [files] in the given order; the caller supplies the sequence order. */
    fun describe(files: List<Path>): List<CorpusFrame> =
        files.map { CorpusFrame(it.fileName.toString(), Files.size(it), sha256(it)) }
}
