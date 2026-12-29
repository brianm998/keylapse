package io.github.brianm998.keylapse.app.state

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/** What the card import dialog remembers. The sequence name and the source are never kept. */
@Serializable
data class ImportOptions(
    val destination: String = "",
    val datePrefix: Boolean = true,
    val renamePhotos: Boolean = true,
)

/** Keeps [ImportOptions] in `import-options.json`, saved atomically like the window layout. */
class CardImportStore(private val path: Path) {
    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }

    /** The saved options; the defaults when the file is missing or cannot be read. */
    fun load(): ImportOptions = try {
        json.decodeFromString<ImportOptions>(Files.readString(path))
    } catch (_: IOException) {
        ImportOptions()
    } catch (_: IllegalArgumentException) {
        ImportOptions()
    }

    fun save(options: ImportOptions) {
        Files.createDirectories(path.toAbsolutePath().parent)
        val temp = Files.createTempFile(path.toAbsolutePath().parent, "import-options-", ".tmp")
        try {
            Files.writeString(temp, json.encodeToString(options))
            Files.move(temp, path, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(temp)
        }
    }

    companion object {
        const val FILE_NAME = "import-options.json"
    }
}
