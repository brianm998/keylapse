package io.github.brianm998.keylapse.corpus

import io.github.brianm998.keylapse.core.BaseLayer
import io.github.brianm998.keylapse.core.ControlKey
import io.github.brianm998.keylapse.core.DeflickerLayer
import io.github.brianm998.keylapse.core.InterpolationKind
import io.github.brianm998.keylapse.core.Keyframe
import io.github.brianm998.keylapse.core.KeyframeLayer
import io.github.brianm998.keylapse.core.Keyframes
import io.github.brianm998.keylapse.core.SettingValue
import io.github.brianm998.keylapse.core.corpus.CorpusCase
import io.github.brianm998.keylapse.project.EngineRef
import io.github.brianm998.keylapse.project.ExportSettings
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption

/** Versioned JSON for one corpus sequence [DESIGN]. Newer and unversioned files are refused. */
object CorpusFile {
    const val CURRENT_VERSION = 1

    private val json = Json {
        prettyPrint = true
        encodeDefaults = true
        ignoreUnknownKeys = false
    }

    fun encode(sequence: CorpusSequence): String = json.encodeToString(SequenceDto.serializer(), sequence.toDto())

    fun decode(text: String): CorpusSequence {
        val root = try {
            json.parseToJsonElement(text) as? JsonObject
                ?: throw CorpusFormatException("The corpus file is not a JSON object.")
        } catch (e: CorpusFormatException) {
            throw e
        } catch (e: Exception) {
            throw CorpusFormatException("The corpus file is not valid JSON: ${e.message}", e)
        }
        val version = (root["formatVersion"] as? JsonPrimitive)?.content?.toIntOrNull()
            ?: throw CorpusFormatException("The corpus file has no format version (formatVersion).")
        if (version > CURRENT_VERSION) {
            throw CorpusFormatException(
                "The corpus file is from a newer format (version $version); this build reads up to version $CURRENT_VERSION.",
            )
        }
        if (version < 1) throw CorpusFormatException("The corpus file has an invalid format version: $version.")
        val dto = try {
            json.decodeFromJsonElement(SequenceDto.serializer(), root)
        } catch (e: Exception) {
            throw CorpusFormatException("The corpus file is damaged: ${e.message}", e)
        }
        return try {
            dto.toSequence()
        } catch (e: CorpusFormatException) {
            throw e
        } catch (e: IllegalArgumentException) {
            throw CorpusFormatException("The corpus file is damaged: ${e.message}", e)
        }
    }

    fun load(file: Path): CorpusSequence = decode(Files.readString(file))

    /** Writes a temporary file next to [file], then renames it over [file]. The temporary file is removed on failure. */
    fun save(file: Path, sequence: CorpusSequence) {
        val dir = file.toAbsolutePath().parent
        Files.createDirectories(dir)
        val temp = Files.createTempFile(dir, file.fileName.toString(), ".tmp")
        try {
            Files.write(temp, encode(sequence).toByteArray(Charsets.UTF_8), StandardOpenOption.TRUNCATE_EXISTING)
            try {
                Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            Files.deleteIfExists(temp)
        }
    }
}

@Serializable
private data class ValueDto(val number: Double? = null, val text: String? = null)

@Serializable
private data class ControlDto(val id: String, val kind: String, val default: ValueDto)

@Serializable
private data class KeyframeDto(val frame: Int, val value: ValueDto)

@Serializable
private data class ControlKeyframesDto(val control: ControlDto, val points: List<KeyframeDto>)

@Serializable
private data class FrameDto(val name: String, val size: Long, val sha256: String)

@Serializable
private data class EngineDto(val id: String, val version: String)

@Serializable
private data class ExportDto(val fps: Int, val codec: String, val bitDepth: Int)

@Serializable
private data class EngineSettingsDto(
    val engine: EngineDto,
    val base: Map<String, ValueDto> = emptyMap(),
    val keyframes: List<ControlKeyframesDto> = emptyList(),
    /** 1-based frame number (as text) to exposure offset. */
    val deflicker: Map<String, Double> = emptyMap(),
    val export: ExportDto,
)

@Serializable
private data class CaseDto(val start: Int, val end: Int, val active: Boolean = true)

@Serializable
private data class SequenceDto(
    val formatVersion: Int,
    val id: String,
    val label: String,
    val width: Int,
    val height: Int,
    val frames: List<FrameDto>,
    val engines: List<EngineSettingsDto>,
    val cases: List<CaseDto>,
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

private fun CorpusSequence.toDto() = SequenceDto(
    formatVersion = CorpusFile.CURRENT_VERSION,
    id = id,
    label = label,
    width = width,
    height = height,
    frames = frames.map { FrameDto(it.name, it.size, it.sha256) },
    engines = engines.map { e ->
        EngineSettingsDto(
            engine = EngineDto(e.engine.id, e.engine.version),
            base = e.base.values.mapValues { it.value.toDto() },
            keyframes = e.keyframes.byControl.values.sortedBy { it.control.id }.map { kf ->
                ControlKeyframesDto(
                    ControlDto(kf.control.id, kf.control.kind.name, kf.control.default.toDto()),
                    kf.frames.map { KeyframeDto(it.frame, it.value.toDto()) },
                )
            },
            deflicker = e.deflicker.offsets.mapKeys { it.key.toString() },
            export = ExportDto(e.export.fps, e.export.codec, e.export.bitDepth),
        )
    },
    cases = cases.map { CaseDto(it.start, it.end, it.active) },
)

private fun SequenceDto.toSequence() = CorpusSequence(
    id = id,
    label = label,
    width = width,
    height = height,
    frames = frames.map { CorpusFrame(it.name, it.size, it.sha256) },
    engines = engines.map { e ->
        EngineSettings(
            engine = EngineRef(e.engine.id, e.engine.version),
            base = BaseLayer(e.base.mapValues { it.value.toValue() }),
            keyframes = KeyframeLayer(
                e.keyframes.map { c ->
                    val key = ControlKey(c.control.id, InterpolationKind.valueOf(c.control.kind), c.control.default.toValue())
                    Keyframes(key, c.points.map { Keyframe(it.frame, it.value.toValue()) })
                },
            ),
            deflicker = DeflickerLayer(e.deflicker.mapKeys { it.key.toInt() }),
            export = ExportSettings(e.export.fps, e.export.codec, e.export.bitDepth),
        )
    },
    cases = cases.map { CorpusCase(it.start, it.end, it.active) },
)
