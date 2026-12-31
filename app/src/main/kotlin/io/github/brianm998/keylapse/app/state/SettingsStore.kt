package io.github.brianm998.keylapse.app.state

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/**
 * What the Settings window keeps. The GitHub key is never here: it lives only in github.env.
 * [noticeShown] stays true once the first-time notice has been answered, so it shows once.
 */
@Serializable
data class Settings(
    val debugBehaviours: Boolean = false,
    val noticeShown: Boolean = false,
    val repository: String = "",
    val corpusFolder: String = "",
    val sizeCapGb: Int = DEFAULT_SIZE_CAP_GB,
    /** Logs the time of each slider step and picture of a real drag (needs [debugBehaviours]); off by default. */
    val logDragTimes: Boolean = false,
) {
    /** True when turning Debug behaviours on should show the notice now. */
    val needsNotice: Boolean get() = debugBehaviours && !noticeShown

    /** The drag time log is on only while Debug behaviours is. */
    val dragTimesLogged: Boolean get() = debugBehaviours && logDragTimes

    companion object {
        const val DEFAULT_SIZE_CAP_GB = 200
    }
}

/** Settings in `settings.json` in the app data folder, saved through a temporary file and an atomic move. */
class SettingsStore(
    dir: Path,
    private val write: (Path, String) -> Unit = { file, text -> Files.writeString(file, text) },
) {
    private val path = dir.resolve("settings.json")
    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }

    /** A missing or unreadable file gives the defaults, so Debug behaviours stays off. */
    fun load(): Settings = try {
        json.decodeFromString<Settings>(Files.readString(path)).let { it.copy(sizeCapGb = it.sizeCapGb.coerceAtLeast(1)) }
    } catch (_: IOException) {
        Settings()
    } catch (_: IllegalArgumentException) {
        Settings()
    }

    /** On failure the old file stays and no temporary file is left. */
    fun save(settings: Settings) {
        Files.createDirectories(path.parent)
        val temp = Files.createTempFile(path.parent, "settings-", ".tmp")
        try {
            write(temp, json.encodeToString(settings))
            Files.move(temp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } finally {
            Files.deleteIfExists(temp)
        }
    }
}
