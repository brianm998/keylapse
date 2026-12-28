package io.github.brianm998.keylapse.project

import io.github.brianm998.keylapse.core.BaseLayer
import io.github.brianm998.keylapse.core.ControlKey
import io.github.brianm998.keylapse.core.DeflickerLayer
import io.github.brianm998.keylapse.core.InterpolationKind
import io.github.brianm998.keylapse.core.Keyframe
import io.github.brianm998.keylapse.core.KeyframeLayer
import io.github.brianm998.keylapse.core.Keyframes
import io.github.brianm998.keylapse.core.SettingValue
import io.github.brianm998.keylapse.core.deflicker.Area
import io.github.brianm998.keylapse.core.deflicker.DeflickerAnalysis
import io.github.brianm998.keylapse.core.deflicker.DeflickerState
import io.github.brianm998.keylapse.core.deflicker.RelativeArea
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption

/** A source frame as recorded in the project: name, size in bytes and modified time. */
data class FrameRecord(val name: String, val size: Long, val modifiedMillis: Long)

data class EngineRef(val id: String, val version: String)

data class PreviewSettings(val width: Int = 1920, val height: Int = 1280, val jpegQuality: Int = 90)

data class ExportSettings(val fps: Int = 25, val codec: String = "h264", val bitDepth: Int = 16)

/** Everything saved for one sequence. Keyframes are kept per engine id. */
data class Project(
    val sourceFolder: String,
    val frames: List<FrameRecord>,
    val engine: EngineRef,
    val base: BaseLayer = BaseLayer(),
    val keyframesByEngine: Map<String, KeyframeLayer> = emptyMap(),
    val deflicker: DeflickerLayer = DeflickerLayer(),
    val preview: PreviewSettings = PreviewSettings(),
    val export: ExportSettings = ExportSettings(),
    val analysis: DeflickerAnalysis? = null,
) {
    /** The keyframes of the current engine; empty if it has none yet. */
    val keyframes: KeyframeLayer get() = keyframesByEngine[engine.id] ?: KeyframeLayer()

    /** Switches engine. The old engine's keyframes stay stored under its id. */
    fun withEngine(newEngine: EngineRef): Project = if (newEngine == engine) this else
        copy(engine = newEngine, analysis = analysis?.copy(state = DeflickerState.STALE))

    /** Compares the engine locked in this project with the one installed now. */
    fun checkEngine(installed: EngineRef): EngineLockStatus = when {
        installed.id != engine.id -> EngineLockStatus.OtherEngine(engine, installed)
        installed.version != engine.version -> EngineLockStatus.VersionChanged(engine, installed)
        else -> EngineLockStatus.Same
    }

    /**
     * Locks the project to [installed] after the user chose to continue past a [EngineLockStatus.VersionChanged].
     * Frames made by the old version are not reused, so the caller renders every frame again.
     */
    fun relockedTo(installed: EngineRef): Project = withEngine(installed)

    /** Replaces the current engine's keyframes only. */
    fun withKeyframes(layer: KeyframeLayer): Project =
        copy(
            keyframesByEngine = keyframesByEngine + (engine.id to layer),
            analysis = analysis?.copy(state = DeflickerState.STALE),
        )
}

/** How the installed engine compares with the one a project is locked to. */
sealed interface EngineLockStatus {
    data object Same : EngineLockStatus

    /** The same engine at another version. Continuing means rendering every frame again. */
    data class VersionChanged(val locked: EngineRef, val installed: EngineRef) : EngineLockStatus {
        val warning: String
            get() = "This project is locked to ${locked.id} ${locked.version}, but ${installed.id} ${installed.version} is installed. " +
                "Continuing renders every frame again with ${installed.version}, because frames from two versions are never mixed."
    }

    /** Another engine than the locked one; that is a switch, not an update. */
    data class OtherEngine(val locked: EngineRef, val installed: EngineRef) : EngineLockStatus
}

/** Thrown when a project file cannot be loaded. The message is meant for the user. */
class ProjectFormatException(message: String, cause: Throwable? = null) : Exception(message, cause)

object ProjectFile {
    const val CURRENT_VERSION = 4

    internal val json = Json {
        prettyPrint = true
        encodeDefaults = true
        ignoreUnknownKeys = false
    }

    fun encode(project: Project): String = json.encodeToString(ProjectDto.serializer(), project.toDto())

    fun decode(text: String): Project {
        val root = try {
            json.parseToJsonElement(text) as? JsonObject
                ?: throw ProjectFormatException("The project file is not a JSON object.")
        } catch (e: ProjectFormatException) {
            throw e
        } catch (e: Exception) {
            throw ProjectFormatException("The project file is not valid JSON: ${e.message}", e)
        }
        val migrated = Migration.migrate(root)
        return try {
            json.decodeFromJsonElement(ProjectDto.serializer(), migrated).toProject()
        } catch (e: Exception) {
            throw ProjectFormatException("The project file is damaged: ${e.message}", e)
        }
    }

    fun load(file: Path): Project = decode(Files.readString(file))

    /**
     * Writes a temporary file next to [file], then renames it over [file]. If anything fails
     * the old file is untouched and the temporary file is removed. [afterTempWritten] runs
     * between the two steps and exists so tests can simulate a failure there.
     */
    fun save(file: Path, project: Project, afterTempWritten: (Path) -> Unit = {}) {
        val dir = file.toAbsolutePath().parent
        Files.createDirectories(dir)
        val temp = Files.createTempFile(dir, file.fileName.toString(), ".tmp")
        try {
            Files.write(temp, encode(project).toByteArray(Charsets.UTF_8), StandardOpenOption.TRUNCATE_EXISTING)
            afterTempWritten(temp)
            try {
                Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            Files.deleteIfExists(temp)
        }
    }
}

// ---- data-transfer classes: the file format lives here, not in core ----

@Serializable
internal data class FrameDto(val name: String, val size: Long, val modifiedMillis: Long)

@Serializable
internal data class EngineDto(val id: String, val version: String)

@Serializable
internal data class ValueDto(val number: Double? = null, val text: String? = null)

@Serializable
internal data class ControlDto(val id: String, val kind: String, val default: ValueDto)

@Serializable
internal data class KeyframeDto(val frame: Int, val value: ValueDto)

@Serializable
internal data class ControlKeyframesDto(val control: ControlDto, val points: List<KeyframeDto>)

@Serializable
internal data class LayersDto(
    val base: Map<String, ValueDto> = emptyMap(),
    /** Engine id to that engine's keyframes. */
    val keyframes: Map<String, List<ControlKeyframesDto>> = emptyMap(),
    /** 1-based frame number (as text) to exposure offset. */
    val deflicker: Map<String, Double> = emptyMap(),
)

@Serializable
internal data class PreviewDto(val width: Int, val height: Int, val jpegQuality: Int)

@Serializable
internal data class ExportDto(val fps: Int, val codec: String, val bitDepth: Int)

@Serializable
internal data class AreaDto(val x: Int, val y: Int, val width: Int, val height: Int)

@Serializable
internal data class ReferenceDto(val left: Double, val top: Double, val right: Double, val bottom: Double)

@Serializable
internal data class AnalysisDto(
    val target: Map<Int, Double>,
    val window: Int,
    val area: AreaDto?,
    val state: String,
    val reference: ReferenceDto? = null,
    val before: Map<Int, Double> = emptyMap(),
    val after: Map<Int, Double> = emptyMap(),
    val skipped: Set<Int> = emptySet(),
    val passes: Int = 0,
    val rms: Double? = null,
)

@Serializable
internal data class ProjectDto(
    val schemaVersion: Int,
    val sourceFolder: String,
    val frames: List<FrameDto>,
    val engine: EngineDto,
    val layers: LayersDto,
    val preview: PreviewDto,
    val export: ExportDto,
    val analysis: AnalysisDto?,
)

private fun SettingValue.toDto() = when (this) {
    is SettingValue.Numeric -> ValueDto(number = value)
    is SettingValue.Text -> ValueDto(text = value)
}

private fun ValueDto.toValue(): SettingValue = when {
    number != null && text == null -> SettingValue.Numeric(number)
    text != null && number == null -> SettingValue.Text(text)
    else -> throw IllegalArgumentException("a setting value needs exactly one of number and text")
}

internal fun Project.toDto() = ProjectDto(
    schemaVersion = ProjectFile.CURRENT_VERSION,
    analysis = analysis?.let { a ->
        AnalysisDto(a.target, a.window, a.area?.let { AreaDto(it.x, it.y, it.width, it.height) }, a.state.name,
            a.reference?.let { ReferenceDto(it.left, it.top, it.right, it.bottom) },
            a.before, a.after, a.skipped, a.passes, a.rms,
        )
    },
    sourceFolder = sourceFolder,
    frames = frames.map { FrameDto(it.name, it.size, it.modifiedMillis) },
    engine = EngineDto(engine.id, engine.version),
    layers = LayersDto(
        base = base.values.mapValues { it.value.toDto() },
        keyframes = keyframesByEngine.mapValues { (_, layer) ->
            layer.byControl.values.sortedBy { it.control.id }.map { kf ->
                ControlKeyframesDto(
                    ControlDto(kf.control.id, kf.control.kind.name, kf.control.default.toDto()),
                    kf.frames.map { KeyframeDto(it.frame, it.value.toDto()) },
                )
            }
        },
        deflicker = deflicker.offsets.mapKeys { it.key.toString() },
    ),
    preview = PreviewDto(preview.width, preview.height, preview.jpegQuality),
    export = ExportDto(export.fps, export.codec, export.bitDepth),
)

internal fun ProjectDto.toProject(): Project {
    require(schemaVersion == ProjectFile.CURRENT_VERSION) { "unexpected schema version $schemaVersion" }
    return Project(
        analysis = analysis?.let { a ->
            DeflickerAnalysis(a.target, a.window, a.area?.let { Area(it.x, it.y, it.width, it.height) }, DeflickerState.valueOf(a.state),
                a.reference?.let { RelativeArea(it.left, it.top, it.right, it.bottom) },
                a.before, a.after, a.skipped, a.passes, a.rms,
            )
        },
        sourceFolder = sourceFolder,
        frames = frames.map { FrameRecord(it.name, it.size, it.modifiedMillis) },
        engine = EngineRef(engine.id, engine.version),
        base = BaseLayer(layers.base.mapValues { it.value.toValue() }),
        keyframesByEngine = layers.keyframes.mapValues { (_, list) ->
            KeyframeLayer(
                list.map { c ->
                    val key = ControlKey(c.control.id, InterpolationKind.valueOf(c.control.kind), c.control.default.toValue())
                    Keyframes(key, c.points.map { Keyframe(it.frame, it.value.toValue()) })
                },
            )
        },
        deflicker = DeflickerLayer(layers.deflicker.mapKeys { it.key.toInt() }),
        preview = PreviewSettings(preview.width, preview.height, preview.jpegQuality),
        export = ExportSettings(export.fps, export.codec, export.bitDepth),
    )
}
