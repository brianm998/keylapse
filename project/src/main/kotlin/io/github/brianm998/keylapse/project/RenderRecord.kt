package io.github.brianm998.keylapse.project

import io.github.brianm998.keylapse.core.SettingValue
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

/**
 * How the last final render of one engine ended. [fingerprint] is [RenderFingerprint.of] for the settings and frames
 * that were rendered. [complete] is true only when every frame of [first]..[last] was made.
 */
@Serializable
data class RenderEntry(
    val engineId: String,
    val fingerprint: String,
    /** First and last frame rendered, 1-based. */
    val first: Int,
    val last: Int,
    /** Frames in the sequence when the render started. */
    val frames: Int,
    val complete: Boolean,
) {
    /** True when the render covered the whole sequence. */
    val coversWholeSequence: Boolean get() = first == 1 && last == frames
}

@Serializable
internal data class RenderRecordDto(val entries: List<RenderEntry> = emptyList())

/**
 * The renders of one project, one entry per engine, in a file next to the project's working files so that it
 * survives a restart. A missing or unreadable file means no render is known. The project file is not touched.
 */
class RenderRecordStore(private val file: Path) {
    private val json = Json { prettyPrint = true; encodeDefaults = true; ignoreUnknownKeys = true }

    fun load(): Map<String, RenderEntry> = try {
        json.decodeFromString(RenderRecordDto.serializer(), Files.readString(file)).entries.associateBy { it.engineId }
    } catch (_: IOException) {
        emptyMap()
    } catch (_: IllegalArgumentException) {
        emptyMap()
    }

    /** Replaces the entry of [entry]'s engine. Written through a temporary file and an atomic move. */
    @Synchronized
    fun record(entry: RenderEntry) {
        val all = load() + (entry.engineId to entry)
        val dir = file.toAbsolutePath().parent
        Files.createDirectories(dir)
        val temp = Files.createTempFile(dir, "render-record-", ".tmp")
        try {
            Files.writeString(temp, json.encodeToString(RenderRecordDto.serializer(), RenderRecordDto(all.values.sortedBy { it.engineId })))
            try {
                Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            Files.deleteIfExists(temp)
        }
    }

    companion object {
        const val FILE_NAME = "render-record.json"
    }
}

/** A hash of everything that decides what an engine renders: the frames and that engine's own settings. */
object RenderFingerprint {
    fun of(project: Project, engineId: String): String {
        val ref = project.engineRef(engineId)
        val r = project.recordOf(engineId)
        val text = buildString {
            append("frames\n")
            project.frames.forEach { append(it.name).append('|').append(it.size).append('|').append(it.modifiedMillis).append('\n') }
            append("engine ").append(ref.id).append(' ').append(ref.version).append('\n')
            append("base\n")
            r.base.values.toSortedMap().forEach { (k, v) -> append(k).append('=').append(text(v)).append('\n') }
            append("keyframes\n")
            r.keyframes.byControl.toSortedMap().forEach { (id, kf) ->
                append(id).append(' ').append(kf.control.kind).append(' ').append(text(kf.control.default)).append('\n')
                kf.frames.forEach { append(' ').append(it.frame).append('=').append(text(it.value)).append('\n') }
            }
            append("deflicker\n")
            r.deflicker.offsets.toSortedMap().forEach { (f, v) -> append(f).append('=').append(v).append('\n') }
        }
        return MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }

    private fun text(v: SettingValue) = when (v) {
        is SettingValue.Numeric -> "n:${v.value}"
        is SettingValue.Text -> "t:${v.value}"
    }
}
