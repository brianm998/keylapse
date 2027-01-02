package io.github.brianm998.keylapse.metadata

import io.github.brianm998.keylapse.core.whitebalance.CameraColour
import io.github.brianm998.keylapse.process.Ending
import io.github.brianm998.keylapse.process.JobLog
import io.github.brianm998.keylapse.process.ProcessRunner
import io.github.brianm998.keylapse.process.ProcessSpec
import io.github.brianm998.keylapse.process.Verdict
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import kotlin.math.abs
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** What came of reading a camera's colour: [colour], or null with a [reason] fit for the log (no paths, no photo data). */
class CameraColourReading private constructor(val colour: CameraColour?, val reason: String?) {
    companion object {
        fun found(colour: CameraColour) = CameraColourReading(colour, null)
        fun none(reason: String) = CameraColourReading(null, reason)
    }
}

/** Reads a camera's colour matrices out of one DNG. */
fun interface CameraColourSource {
    suspend fun read(dng: Path): CameraColourReading
}

/** Turns ExifTool's `-json -n` output for one DNG into a [CameraColour]. */
object CameraColourJson {
    /** DNG CalibrationIlluminant values: 17 is standard light A, 21 is D65. */
    const val ILLUMINANT_A = 17
    const val ILLUMINANT_D65 = 21

    fun parse(text: String): CameraColourReading {
        val root: JsonElement = try {
            Json.parseToJsonElement(text)
        } catch (e: Exception) {
            return CameraColourReading.none("ExifTool output is not JSON")
        }
        val o = (root as? JsonArray)?.singleOrNull() as? JsonObject
            ?: return CameraColourReading.none("ExifTool output is not a one-entry array")
        o["Error"]?.let { return CameraColourReading.none("ExifTool could not read the file") }

        var a: List<Double>? = null
        var d65: List<Double>? = null
        var any = false
        for (n in 1..2) {
            val matrixRaw = o["ColorMatrix$n"] ?: continue
            any = true
            val matrix = matrix(matrixRaw) ?: return CameraColourReading.none("ColorMatrix$n is malformed, not finite or singular")
            val illuminant = (o["CalibrationIlluminant$n"] as? JsonPrimitive)?.content?.trim()?.toDoubleOrNull()?.takeIf { it == Math.rint(it) }?.toInt()
            when (illuminant) {
                ILLUMINANT_A -> a = matrix
                ILLUMINANT_D65 -> d65 = matrix
                else -> Unit
            }
        }
        if (!any) return CameraColourReading.none("no ColorMatrix tag")
        if (d65 == null) return CameraColourReading.none("no D65 matrix among the calibration illuminants")
        return CameraColourReading.found(CameraColour.of(a, d65))
    }

    private fun matrix(e: JsonElement): List<Double>? {
        val values: List<Double> = when (e) {
            is JsonArray -> e.map { (it as? JsonPrimitive)?.content?.toDoubleOrNull() ?: return null }
            is JsonPrimitive -> e.content.trim().split(Regex("[\\s,]+")).map { it.toDoubleOrNull() ?: return null }
            else -> return null
        }
        if (values.size != 9 || values.any { !it.isFinite() }) return null
        val (a, b, c, d, f, g, h, i, j) = values + 0.0
        val det = a * (f * j - g * i) - b * (d * j - g * h) + c * (d * i - f * h)
        if (!det.isFinite() || abs(det) < 1e-12) return null
        return values
    }

    private operator fun List<Double>.component6() = this[5]
    private operator fun List<Double>.component7() = this[6]
    private operator fun List<Double>.component8() = this[7]
    private operator fun List<Double>.component9() = this[8]
}

/** Arguments for reading the colour tags of one file; reading options only. */
object CameraColourArguments {
    val TAGS = listOf("-ColorMatrix1", "-ColorMatrix2", "-CalibrationIlluminant1", "-CalibrationIlluminant2")

    fun command(exiftool: String, dng: Path): List<String> {
        val command = listOf(exiftool, "-json", "-n", "-q", "-m", "-charset", "filename=UTF8") + TAGS + listOf(dng.toAbsolutePath().toString())
        // The file name is the last argument; check the rest.
        ExifToolArguments.requireReadOnly(command.dropLast(1).map { if (it == "-n") "-m" else it })
        return command
    }
}

/**
 * Runs ExifTool on one DNG (which is only read). Logs go to [workDir], never beside the DNG. The exit code is not
 * trusted: what ExifTool printed is parsed. Any failure, including a timeout, is a reading without colour.
 */
class CameraColourReader(
    private val workDir: Path,
    private val exiftool: String = "exiftool",
    private val runner: ProcessRunner = ProcessRunner(),
    private val timeout: Duration = 30.seconds,
) : CameraColourSource {
    override suspend fun read(dng: Path): CameraColourReading {
        if (!Files.isRegularFile(dng)) return CameraColourReading.none("the DNG is missing")
        val logFile: Path
        try {
            Files.createDirectories(workDir)
            logFile = workDir.resolve("exiftool-colour-${UUID.randomUUID()}.log")
        } catch (e: java.io.IOException) {
            return CameraColourReading.none("no work folder for the ExifTool log")
        }
        try {
            val command = CameraColourArguments.command(exiftool, dng)
            val result = JobLog(logFile, tailLines = 50).use { log ->
                runner.run(ProcessSpec(command, workingDirectory = workDir, totalTimeout = timeout, stallTimeout = timeout), log) { Verdict.Accepted }
            }
            if (result.ending != Ending.EXITED) {
                return CameraColourReading.none("ExifTool did not finish: ${result.ending} ${result.startError.orEmpty()}".trim())
            }
            val json = Files.readAllLines(logFile, StandardCharsets.UTF_8)
                .filter { it.startsWith("out| ") }
                .joinToString("\n") { it.removePrefix("out| ") }
            if (json.isBlank()) return CameraColourReading.none("ExifTool printed nothing (exit code ${result.exitCode})")
            return CameraColourJson.parse(json)
        } catch (e: java.io.IOException) {
            return CameraColourReading.none("ExifTool could not be run or read: ${e.javaClass.simpleName}")
        } finally {
            try { Files.deleteIfExists(logFile) } catch (_: java.io.IOException) { }
        }
    }
}
