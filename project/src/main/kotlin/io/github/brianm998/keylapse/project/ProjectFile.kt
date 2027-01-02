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
import io.github.brianm998.keylapse.core.deflicker.FlickerSummary
import io.github.brianm998.keylapse.core.deflicker.FrameJump
import io.github.brianm998.keylapse.core.deflicker.RegionFlicker
import io.github.brianm998.keylapse.core.deflicker.DeflickerState
import io.github.brianm998.keylapse.core.deflicker.Smoothing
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

/**
 * Everything one engine has for a sequence. [version] is null when it is not known (an engine that was
 * only migrated from an older file); it then takes the installed version when the engine becomes active.
 * An engine is "set up" when it has at least one keyframe.
 */
data class EngineRecord(
    val version: String? = null,
    val base: BaseLayer = BaseLayer(),
    val keyframes: KeyframeLayer = KeyframeLayer(),
    val deflicker: DeflickerLayer = DeflickerLayer(),
    val analysis: DeflickerAnalysis? = null,
    /**
     * Keyframe frames the user has not reviewed yet (after Re-create, or when matching the engines added them).
     * Only a hint for the interface: it is never part of the undo history and never blocks an export.
     */
    val unreviewed: Set<Int> = emptySet(),
) {
    val isSetUp: Boolean get() = keyframes.byControl.values.any { it.frames.isNotEmpty() }
}

/**
 * Everything saved for one sequence. [engine] is the active engine (id and locked version). Each engine id has
 * its own [EngineRecord] in [engines]; the active engine's version is [engine]`.version`, which wins over the
 * version in its record.
 */
data class Project(
    val sourceFolder: String,
    val frames: List<FrameRecord>,
    val engine: EngineRef,
    val engines: Map<String, EngineRecord> = emptyMap(),
    val preview: PreviewSettings = PreviewSettings(),
    val export: ExportSettings = ExportSettings(),
    /**
     * The photo format last chosen in the Export dialog, as the name of a photo format (TIFF16, TIFF8 or JPEG);
     * null when none was chosen yet, which means the engine's default. It is a remembered choice, not an edit:
     * it is never part of the undo history.
     */
    val exportPhotoFormat: String? = null,
    /**
     * The program last chosen in the Export dialog to make the Adobe engine's finals, when it is not the one the engine
     * uses by itself ("lightroom"); null otherwise. Remembered like [exportPhotoFormat].
     */
    val exportFinals: String? = null,
) {
    private val activeRecord: EngineRecord get() = engines[engine.id] ?: EngineRecord()

    /** The active engine's base values. */
    val base: BaseLayer get() = activeRecord.base

    /** The active engine's keyframes; empty if it has none yet. */
    val keyframes: KeyframeLayer get() = activeRecord.keyframes

    /** The active engine's deflicker offsets. */
    val deflicker: DeflickerLayer get() = activeRecord.deflicker

    /** The active engine's deflicker analysis. */
    val analysis: DeflickerAnalysis? get() = activeRecord.analysis

    /** The active engine's keyframe frames that are not reviewed yet. */
    val unreviewed: Set<Int> get() = activeRecord.unreviewed

    /** The unreviewed frames of engine [id]. */
    fun unreviewedOf(id: String): Set<Int> = recordOf(id).unreviewed

    /** Replaces the active engine's unreviewed frames only. */
    fun withUnreviewed(frames: Set<Int>): Project = updateActive { it.copy(unreviewed = frames) }

    /** Keyframes per engine id, for engines that have a record. */
    val keyframesByEngine: Map<String, KeyframeLayer> get() = engines.mapValues { it.value.keyframes }

    /** The record of [id]; an engine without one has the defaults. */
    fun recordOf(id: String): EngineRecord = engines[id] ?: EngineRecord()

    /** The engines that have at least one keyframe, with their locked versions (the active one first). */
    val setUpEngines: List<EngineRef>
        get() = engines.filter { it.value.isSetUp }.map { (id, r) -> refOf(id, r) }.sortedBy { it.id != engine.id }

    /** The engine [id] as locked in this project; its version may be blank when unknown. */
    fun engineRef(id: String): EngineRef = refOf(id, recordOf(id))

    private fun refOf(id: String, r: EngineRecord) =
        if (id == engine.id) engine else EngineRef(id, r.version ?: "")

    /**
     * This project seen through another engine that is set up, without changing the active one in
     * the stored project. Returns null if [id] is not set up.
     */
    fun viewedThrough(id: String): Project? =
        if (id == engine.id) this else if (recordOf(id).isSetUp) withEngine(engineRef(id)) else null

    private fun updateActive(change: (EngineRecord) -> EngineRecord): Project =
        copy(engines = engines + (engine.id to change(activeRecord)))

    /** Replaces the active engine's base values only. */
    fun withBase(layer: BaseLayer): Project = updateActive { it.copy(base = layer) }

    /** Replaces the active engine's deflicker result only. */
    fun withDeflicker(layer: DeflickerLayer, analysis: DeflickerAnalysis?): Project =
        updateActive { it.copy(deflicker = layer, analysis = analysis) }

    /** Replaces the active engine's analysis only. */
    fun withAnalysis(analysis: DeflickerAnalysis?): Project = updateActive { it.copy(analysis = analysis) }

    /**
     * Switches engine. The old engine's record, with its version, stays stored under its id, and the new
     * engine comes back with its own record. A version stored for the new engine is kept, so that
     * [checkEngine] can report a changed version; an unknown one takes [newEngine]'s. The same engine at
     * another version is a relock: its deflicker result is marked stale.
     */
    fun withEngine(newEngine: EngineRef): Project {
        if (newEngine == engine) return this
        if (newEngine.id == engine.id) {
            return updateActive { it.copy(analysis = it.analysis?.copy(state = DeflickerState.STALE)) }
                .copy(engine = newEngine)
        }
        val stored = engines + (engine.id to activeRecord.copy(version = engine.version))
        val locked = stored[newEngine.id]?.version?.takeIf { it.isNotEmpty() } ?: newEngine.version
        return copy(engine = EngineRef(newEngine.id, locked), engines = stored)
    }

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
        updateActive { it.copy(keyframes = layer, analysis = it.analysis?.copy(state = DeflickerState.STALE)) }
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
    const val CURRENT_VERSION = 9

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
internal data class EngineRecordDto(
    /** Absent when unknown. */
    val version: String? = null,
    val base: Map<String, ValueDto> = emptyMap(),
    val keyframes: List<ControlKeyframesDto> = emptyList(),
    /** 1-based frame number (as text) to exposure offset. */
    val deflicker: Map<String, Double> = emptyMap(),
    val analysis: AnalysisDto? = null,
    /** Absent in files before version 7. */
    val unreviewed: List<Int> = emptyList(),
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
    /** Frames of a fixed smoothing window; null is Auto (version 8 and later). */
    val window: Int?,
    val area: AreaDto?,
    val state: String,
    val reference: ReferenceDto? = null,
    val before: Map<Int, Double> = emptyMap(),
    val after: Map<Int, Double> = emptyMap(),
    val skipped: Set<Int> = emptySet(),
    val passes: Int = 0,
    val rms: Double? = null,
    /** Absent in results made before the flicker check. */
    val flicker: FlickerDto? = null,
)

@Serializable
internal data class RegionFlickerDto(val region: String, val rmsEv: Double)

@Serializable
internal data class FrameJumpDto(val frame: Int, val jumpEv: Double)

@Serializable
internal data class FlickerDto(
    val rmsBeforeEv: Double? = null,
    val rmsAfterEv: Double? = null,
    val worstRegionBefore: RegionFlickerDto? = null,
    val worstRegionAfter: RegionFlickerDto? = null,
    val notChecked: Int = 0,
    val limitEv: Double,
    val stillJumping: List<FrameJumpDto> = emptyList(),
)

@Serializable
internal data class ProjectDto(
    val schemaVersion: Int,
    val sourceFolder: String,
    val frames: List<FrameDto>,
    val engine: EngineDto,
    /** Engine id to that engine's own record. */
    val engines: Map<String, EngineRecordDto>,
    val preview: PreviewDto,
    val export: ExportDto,
    /** Absent in files before version 6. */
    val exportPhotoFormat: String? = null,
    /** Absent in files before version 9. */
    val exportFinals: String? = null,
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

private fun AnalysisDto.toAnalysis() = DeflickerAnalysis(
    target, window?.let { Smoothing.Fixed(it) } ?: Smoothing.Auto, area?.let { Area(it.x, it.y, it.width, it.height) }, DeflickerState.valueOf(state),
    reference?.let { RelativeArea(it.left, it.top, it.right, it.bottom) },
    before, after, skipped, passes, rms,
    flicker?.let { f ->
        FlickerSummary(
            f.rmsBeforeEv, f.rmsAfterEv, f.worstRegionBefore?.let { RegionFlicker(it.region, it.rmsEv) },
            f.worstRegionAfter?.let { RegionFlicker(it.region, it.rmsEv) }, f.notChecked, f.limitEv,
            f.stillJumping.map { FrameJump(it.frame, it.jumpEv) },
        )
    },
)

private fun DeflickerAnalysis.toDto() = AnalysisDto(
    target, (smoothing as? Smoothing.Fixed)?.frames, area?.let { AreaDto(it.x, it.y, it.width, it.height) }, state.name,
    reference?.let { ReferenceDto(it.left, it.top, it.right, it.bottom) },
    before, after, skipped, passes, rms,
    flicker?.let { f ->
        FlickerDto(
            f.rmsBeforeEv, f.rmsAfterEv, f.worstRegionBefore?.let { RegionFlickerDto(it.region, it.rmsEv) },
            f.worstRegionAfter?.let { RegionFlickerDto(it.region, it.rmsEv) }, f.notChecked, f.limitEv,
            f.stillJumping.map { FrameJumpDto(it.frame, it.jumpEv) },
        )
    },
)

internal fun Project.toDto() = ProjectDto(
    schemaVersion = ProjectFile.CURRENT_VERSION,
    sourceFolder = sourceFolder,
    frames = frames.map { FrameDto(it.name, it.size, it.modifiedMillis) },
    engine = EngineDto(engine.id, engine.version),
    engines = engines.mapValues { (id, r) ->
        EngineRecordDto(
            version = if (id == engine.id) engine.version else r.version,
            base = r.base.values.mapValues { it.value.toDto() },
            keyframes = r.keyframes.byControl.values.sortedBy { it.control.id }.map { kf ->
                ControlKeyframesDto(
                    ControlDto(kf.control.id, kf.control.kind.name, kf.control.default.toDto()),
                    kf.frames.map { KeyframeDto(it.frame, it.value.toDto()) },
                )
            },
            deflicker = r.deflicker.offsets.mapKeys { it.key.toString() },
            analysis = r.analysis?.toDto(),
            unreviewed = r.unreviewed.sorted(),
        )
    },
    preview = PreviewDto(preview.width, preview.height, preview.jpegQuality),
    export = ExportDto(export.fps, export.codec, export.bitDepth),
    exportPhotoFormat = exportPhotoFormat,
    exportFinals = exportFinals,
)

internal fun ProjectDto.toProject(): Project {
    require(schemaVersion == ProjectFile.CURRENT_VERSION) { "unexpected schema version $schemaVersion" }
    return Project(
        sourceFolder = sourceFolder,
        frames = frames.map { FrameRecord(it.name, it.size, it.modifiedMillis) },
        engine = EngineRef(engine.id, engine.version),
        engines = engines.mapValues { (_, r) ->
            EngineRecord(
                version = r.version,
                base = BaseLayer(r.base.mapValues { it.value.toValue() }),
                keyframes = KeyframeLayer(
                    r.keyframes.map { c ->
                        val key = ControlKey(c.control.id, InterpolationKind.valueOf(c.control.kind), c.control.default.toValue())
                        Keyframes(key, c.points.map { Keyframe(it.frame, it.value.toValue()) })
                    },
                ),
                deflicker = DeflickerLayer(r.deflicker.mapKeys { it.key.toInt() }),
                analysis = r.analysis?.toAnalysis(),
                unreviewed = r.unreviewed.toSet(),
            )
        },
        preview = PreviewSettings(preview.width, preview.height, preview.jpegQuality),
        export = ExportSettings(export.fps, export.codec, export.bitDepth),
        exportPhotoFormat = exportPhotoFormat,
        exportFinals = exportFinals,
    )
}
