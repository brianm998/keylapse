package io.github.brianm998.keylapse.app.state

import io.github.brianm998.keylapse.platform.OperatingSystem
import io.github.brianm998.keylapse.platform.PrivateFiles
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/**
 * `github.env` in the config folder. Holds `KEYLAPSE_CORPUS_TOKEN=...` (an older `GITHUB_TOKEN=...` line still counts) and any other lines the user keeps there.
 * The key is only ever written to the file: it is never returned, logged or put into an exception message.
 */
class GithubEnvFile(
    private val dir: Path,
    private val os: OperatingSystem,
    private val write: (Path, String) -> Unit = { file, text -> Files.writeString(file, text) },
) {
    val path: Path = dir.resolve("github.env")

    /** Whether a key line is present. Never the key itself. */
    fun hasKey(): Boolean = lines().any(::isKeyLine)

    /** Saves [key], replacing only the key line. Throws [IOException] or [IllegalArgumentException] without the key in the message. */
    fun save(key: String) {
        val clean = key.trim()
        require(clean.isNotEmpty() && clean.none { it.isISOControl() || it.isWhitespace() }) {
            "The key must be one line without spaces."
        }
        val kept = lines().filterNot(::isKeyLine)
        replaceWith(kept + "$KEY_NAME=$clean")
    }

    /** Removes only the key line; other lines stay. */
    fun remove() {
        if (!Files.exists(path)) return
        replaceWith(lines().filterNot(::isKeyLine))
    }

    private fun lines(): List<String> = try {
        Files.readAllLines(path)
    } catch (_: IOException) {
        emptyList()
    }

    private fun isKeyLine(line: String) = Regex("""^\s*(export\s+)?($KEY_NAME|$OLD_KEY_NAME)\s*=""").containsMatchIn(line)

    private fun replaceWith(lines: List<String>) {
        val temp = PrivateFiles.createOwnerOnly(os, dir, "github-", ".tmp")
        try {
            write(temp, lines.joinToString("") { it + "\n" })
            Files.move(temp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (e: IOException) {
            // Rethrown without the original message, which a writer might fill with file text.
            throw IOException("Could not write github.env (${e.javaClass.simpleName}).")
        } finally {
            Files.deleteIfExists(temp)
        }
    }

    companion object {
        const val KEY_NAME = "KEYLAPSE_CORPUS_TOKEN"

        /** What earlier versions wrote; the corpus reads it when the new key is absent. */
        const val OLD_KEY_NAME = "GITHUB_TOKEN"
    }
}
