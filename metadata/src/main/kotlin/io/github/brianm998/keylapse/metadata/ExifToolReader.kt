package io.github.brianm998.keylapse.metadata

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
import java.math.BigDecimal
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** An exact shutter time: [numerator] / [denominator] seconds. */
data class Shutter(val numerator: Long, val denominator: Long) {
    init {
        require(denominator > 0) { "shutter denominator must be positive" }
        require(numerator >= 0) { "shutter numerator must not be negative" }
    }

    val seconds: Double get() = numerator.toDouble() / denominator.toDouble()

    override fun toString() = if (denominator == 1L) "$numerator" else "$numerator/$denominator"

    companion object {
        /** Parses ExifTool's printed form: `1/4000`, `30`, `0.3` or `1.3`. Null if it is none of these. */
        fun parse(text: String): Shutter? {
            val t = text.trim().removeSuffix("s").trim()
            return try {
                if ('/' in t) {
                    val (n, d) = t.split('/', limit = 2).map { it.trim().toLong() }
                    if (d > 0 && n >= 0) Shutter(n, d) else null
                } else {
                    val v = BigDecimal(t)
                    if (v.signum() < 0) return null
                    val scale = maxOf(v.scale(), 0)
                    Shutter(v.movePointRight(scale).toBigIntegerExact().longValueExact(), BigDecimal.TEN.pow(scale).longValueExact())
                }
            } catch (e: ArithmeticException) {
                null
            } catch (e: NumberFormatException) {
                null
            }
        }
    }
}

/** What ExifTool said about one file. [error] is set when it could not read the file. */
data class ExifRecord(
    val fileName: String,
    val error: String? = null,
    /** `2024:01:02 03:04:05`, as printed by ExifTool. */
    val dateTime: String? = null,
    /** The digits after the decimal point of the second, as text, so leading zeros stay. */
    val subSeconds: String? = null,
    /** `+02:00` style, if the camera wrote one. */
    val offset: String? = null,
    val make: String? = null,
    val model: String? = null,
    /** [width] and [height] are of the upright picture, as the engines render it, not of the sensor. */
    val width: Int? = null,
    val height: Int? = null,
    val iso: Int? = null,
    val shutter: Shutter? = null,
    val aperture: Double? = null,
    /** ExifTool's `SourceFile` as printed (the path it was given); null for invented records. */
    val sourceFile: String? = null,
)

/** Where the records come from. The real one runs ExifTool; tests give invented records. */
fun interface MetadataSource {
    /** One record per readable file; a file without a record counts as unreadable. */
    suspend fun read(files: List<Path>): List<ExifRecord>
}

class ExifToolException(message: String) : Exception(message)

/** The arguments given to ExifTool. Only reading options exist here. */
object ExifToolArguments {
    /** The tags asked for. A trailing `#` asks for the raw number instead of the print form. */
    val TAGS = listOf(
        "-DateTimeOriginal", "-CreateDate", "-SubSecTimeOriginal", "-SubSecTimeDigitized",
        "-OffsetTimeOriginal", "-Make", "-Model",
        "-ImageWidth#", "-ImageHeight#", "-ExifImageWidth#", "-ExifImageHeight#", "-Orientation#",
        "-ISO#", "-ExposureTime", "-FNumber#",
    )

    /** Command line for [exiftool] reading the names listed in [argFile]. */
    fun command(exiftool: String, argFile: Path): List<String> {
        val command = listOf(exiftool, "-json", "-q", "-m", "-charset", "filename=UTF8") + TAGS +
            listOf("-@", argFile.toString())
        requireReadOnly(command)
        return command
    }

    private val TAG_OPTION = Regex("-[A-Za-z][A-Za-z0-9_]*#?")
    private val PLAIN_OPTIONS = setOf("-json", "-q", "-m")
    private val WRITING_OPTIONS = setOf(
        "-o", "-w", "-overwrite_original", "-overwrite_original_in_place", "-delete_original",
        "-restore_original", "-tagsfromfile", "-geotag", "-csv", "-stay_open", "-p", "-execute",
        "-common_args", "-api", "-if",
    )

    /**
     * Throws if [args] holds anything that could write: an assignment or copy (`-Tag=value`,
     * `-Tag<src`), a known writing option, or anything that is not a tag request or one of
     * the few plain options. The values after `-@` and `-charset` are not examined.
     */
    fun requireReadOnly(args: List<String>) {
        var skipNext = false
        for (a in args.drop(1)) {
            if (skipNext) {
                skipNext = false
                continue
            }
            if (a == "-@" || a == "-charset") {
                skipNext = true
                continue
            }
            val lower = a.lowercase()
            require(lower !in WRITING_OPTIONS) { "ExifTool argument could write: $a" }
            require(lower in PLAIN_OPTIONS || TAG_OPTION.matches(a)) { "ExifTool argument is not a read option: $a" }
        }
        require(!skipNext) { "ExifTool option is missing its value" }
    }
}

/** Parses ExifTool's JSON array into records. Throws [ExifToolException] if it is not that. */
object ExifToolJson {
    fun parse(text: String): List<ExifRecord> {
        val root: JsonElement = try {
            Json.parseToJsonElement(text)
        } catch (e: Exception) {
            throw ExifToolException("ExifTool output is not JSON: ${e.message?.take(200)}")
        }
        if (root !is JsonArray) throw ExifToolException("ExifTool output is not a JSON array")
        return root.map { element ->
            val o = element as? JsonObject ?: throw ExifToolException("ExifTool output holds a non-object entry")
            toRecord(o)
        }
    }

    private fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.content?.trim()?.ifEmpty { null }
    private fun JsonObject.number(key: String): Double? = text(key)?.toDoubleOrNull()
    private fun JsonObject.int(key: String): Int? = number(key)?.takeIf { it >= 0 && it <= Int.MAX_VALUE }?.toInt()

    private fun toRecord(o: JsonObject): ExifRecord {
        val source = o.text("SourceFile") ?: throw ExifToolException("ExifTool entry has no SourceFile")
        val original = o.text("DateTimeOriginal")
        val width = o.int("ImageWidth") ?: o.int("ExifImageWidth")
        val height = o.int("ImageHeight") ?: o.int("ExifImageHeight")
        // EXIF orientations 5 to 8 turn the sensor's picture by a quarter.
        val turned = o.int("Orientation") in 5..8
        return ExifRecord(
            fileName = source.substringAfterLast('/').substringAfterLast('\\'),
            error = o.text("Error"),
            dateTime = original ?: o.text("CreateDate"),
            subSeconds = o.text("SubSecTimeOriginal") ?: if (original == null) o.text("SubSecTimeDigitized") else null,
            offset = o.text("OffsetTimeOriginal"),
            make = o.text("Make"),
            model = o.text("Model"),
            width = if (turned) height else width,
            height = if (turned) width else height,
            iso = o.int("ISO"),
            shutter = o.text("ExposureTime")?.let { Shutter.parse(it) },
            aperture = o.number("FNumber"),
            sourceFile = source,
        )
    }
}

/**
 * Runs one ExifTool for a whole batch of files. The names go through a UTF-8 argument file in
 * [workDir] (never the source folder), so command-line limits and non-ASCII names do not matter.
 */
class ExifToolReader(
    private val workDir: Path,
    private val exiftool: String = "exiftool",
    private val runner: ProcessRunner = ProcessRunner(),
    private val stallTimeout: Duration = 120.seconds,
) : MetadataSource {
    override suspend fun read(files: List<Path>): List<ExifRecord> {
        if (files.isEmpty()) return emptyList()
        Files.createDirectories(workDir)
        val argFile = workDir.resolve("exiftool-files.txt")
        val logFile = workDir.resolve("exiftool-import.log")
        val names = files.joinToString("\n", postfix = "\n") { it.toAbsolutePath().toString() }
        Files.write(argFile, names.toByteArray(StandardCharsets.UTF_8))
        val command = ExifToolArguments.command(exiftool, argFile)
        val result = JobLog(logFile, tailLines = 50).use { log ->
            runner.run(ProcessSpec(command, workingDirectory = workDir, stallTimeout = stallTimeout), log) { Verdict.Accepted }
        }
        if (result.ending != Ending.EXITED) {
            throw ExifToolException("ExifTool did not finish: ${result.ending} ${result.startError.orEmpty()}".trim())
        }
        // The exit code is not trusted (it is 1 when any one file fails): read what came out.
        val json = Files.readAllLines(logFile, StandardCharsets.UTF_8)
            .filter { it.startsWith("out| ") }
            .joinToString("\n") { it.removePrefix("out| ") }
        if (json.isBlank()) {
            throw ExifToolException("ExifTool printed nothing (exit code ${result.exitCode}); see $logFile")
        }
        return ExifToolJson.parse(json)
    }
}
