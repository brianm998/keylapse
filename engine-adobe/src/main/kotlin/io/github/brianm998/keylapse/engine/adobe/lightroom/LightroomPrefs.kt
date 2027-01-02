package io.github.brianm998.keylapse.engine.adobe.lightroom

import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

/** Lightroom Classic's start-up settings, in its `Preferences` [folder]. They are only ever read. */
class LightroomPrefs(private val folder: Path) {
    /** The catalog Lightroom opens next, or null when it names none. The file itself may be gone. */
    fun startCatalog(): Path? {
        val file = newest() ?: return null
        val text = try {
            // Decoded by hand: an odd byte elsewhere in the file must not hide the setting.
            String(Files.readAllBytes(file), StandardCharsets.UTF_8)
        } catch (_: IOException) {
            return null
        }
        // The number in the name has changed between versions; the highest is the current one.
        val value = SETTING.findAll(text).maxByOrNull { it.groupValues[1].toIntOrNull() ?: 0 }?.groupValues?.get(2) ?: return null
        val path = value.replace(ESCAPE) { it.groupValues[1] }
        if (path.isBlank()) return null
        return runCatching { Path.of(path) }.getOrNull()?.takeIf { it.isAbsolute }
    }

    /** One file per major version is kept after an update, so the one written last counts. */
    private fun newest(): Path? = try {
        if (!Files.isDirectory(folder)) null
        else Files.newDirectoryStream(folder).use { files ->
            files.filter { FILE.matches(it.fileName.toString()) && Files.isRegularFile(it) }.maxByOrNull { Files.getLastModifiedTime(it) }
        }
    } catch (_: IOException) {
        null
    }

    companion object {
        private val FILE = Regex("""Lightroom Classic.* Startup Preferences\.agprefs""")
        private val SETTING = Regex("""^\s*libraryToLoad(\d*)\s*=\s*"((?:[^"\\]|\\.)*)"""", RegexOption.MULTILINE)
        private val ESCAPE = Regex("""\\(.)""")

        /** Where the settings are on a Mac, below the user's [home] folder. */
        fun macFolder(home: Path): Path =
            home.resolve("Library").resolve("Application Support").resolve("Adobe").resolve("Lightroom").resolve("Preferences")
    }
}
