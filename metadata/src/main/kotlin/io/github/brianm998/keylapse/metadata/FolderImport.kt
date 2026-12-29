package io.github.brianm998.keylapse.metadata

import io.github.brianm998.keylapse.core.FrameInfo
import io.github.brianm998.keylapse.core.Sequence
import java.nio.file.Files
import java.nio.file.Path
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

enum class IssueKind { UNREADABLE, MIXED_CAMERA, MIXED_SIZE, NO_CAPTURE_TIME }

/** Something wrong with one file, named by its file name. */
data class ImportIssue(val fileName: String, val kind: IssueKind, val detail: String)

/** The shutter time of each frame, exact where ExifTool gave one. Keyed by file name. */
class ImportResult(
    val sequence: Sequence,
    val issues: List<ImportIssue>,
    val shutters: Map<String, Shutter>,
) {
    fun issuesOf(kind: IssueKind): List<ImportIssue> = issues.filter { it.kind == kind }
}

/** Step 1 of the pipeline: read the metadata of every supported raw in a folder. */
object FolderImport {
    val RAW_EXTENSIONS = setOf(
        "3fr", "arw", "cr2", "cr3", "crw", "dcr", "dng", "erf", "gpr", "iiq", "kdc", "mef", "mos",
        "mrw", "nef", "nrw", "orf", "pef", "raf", "rw2", "rwl", "sr2", "srf", "srw", "x3f",
    )

    /** True for a supported raw file name. macOS `._` files and other files are not. */
    fun isSupportedRaw(fileName: String): Boolean =
        !fileName.startsWith("._") && fileName.substringAfterLast('.', "").lowercase() in RAW_EXTENSIONS

    /** The raws directly in [folder], by name. Only reads the folder's listing. */
    fun listRaws(folder: Path): List<Path> =
        Files.list(folder).use { stream ->
            stream.filter { Files.isRegularFile(it) && isSupportedRaw(it.fileName.toString()) }.toList()
        }.sortedBy { it.fileName.toString() }

    suspend fun import(folder: Path, source: MetadataSource): ImportResult {
        val files = listRaws(folder)
        return assemble(files.map { it.fileName.toString() }, source.read(files))
    }

    /** Builds the result from the expected file names and what the reader returned. */
    fun assemble(fileNames: List<String>, records: List<ExifRecord>): ImportResult {
        val byName = records.associateBy { it.fileName }
        val issues = ArrayList<ImportIssue>()
        val readable = ArrayList<ExifRecord>()
        for (name in fileNames) {
            val r = byName[name]
            when {
                r == null -> issues += ImportIssue(name, IssueKind.UNREADABLE, "no metadata was returned")
                r.error != null -> issues += ImportIssue(name, IssueKind.UNREADABLE, r.error)
                else -> readable += r
            }
        }
        val frames = readable.map { r ->
            val time = captureTime(r)
            if (time == null) issues += ImportIssue(r.fileName, IssueKind.NO_CAPTURE_TIME, "no usable capture time")
            FrameInfo(
                fileName = r.fileName,
                captureTime = time,
                camera = camera(r),
                width = r.width,
                height = r.height,
                iso = r.iso,
                shutterSeconds = r.shutter?.seconds,
                aperture = r.aperture,
            )
        }
        flagMinority(frames, IssueKind.MIXED_CAMERA, { it.camera }, issues) { "camera '$it'" }
        flagMinority(frames, IssueKind.MIXED_SIZE, { if (it.width != null && it.height != null) "${it.width}x${it.height}" else null }, issues) { "size $it" }
        val shutters = readable.mapNotNull { r -> r.shutter?.let { r.fileName to it } }.toMap()
        return ImportResult(Sequence(frames), issues.sortedWith(compareBy({ it.kind }, { it.fileName })), shutters)
    }

    /** Flags every file whose value differs from the most common one (ties go to the lowest value). */
    private fun flagMinority(
        frames: List<FrameInfo>,
        kind: IssueKind,
        key: (FrameInfo) -> String?,
        issues: MutableList<ImportIssue>,
        describe: (String) -> String,
    ) {
        val counts = frames.mapNotNull(key).groupingBy { it }.eachCount()
        if (counts.size < 2) return
        val common = counts.entries.sortedWith(compareBy({ -it.value }, { it.key })).first().key
        for (f in frames) {
            val v = key(f) ?: continue
            if (v != common) issues += ImportIssue(f.fileName, kind, "${describe(v)}, most frames have ${describe(common)}")
        }
    }

    internal fun cameraOf(r: ExifRecord): String? = camera(r)

    private fun camera(r: ExifRecord): String? {
        val model = r.model ?: return r.make
        val make = r.make ?: return model
        return if (model.startsWith(make, ignoreCase = true)) model else "$make $model"
    }

    private val TIME_FORMAT = DateTimeFormatter.ofPattern("uuuu:MM:dd HH:mm:ss")

    /** The capture time on the camera's clock, with sub-seconds and no offset applied. */
    internal fun localCaptureTime(r: ExifRecord): LocalDateTime? {
        val text = r.dateTime ?: return null
        val local = try {
            LocalDateTime.parse(text.take(19), TIME_FORMAT)
        } catch (e: Exception) {
            return null
        }
        val nanos = r.subSeconds?.takeIf { s -> s.isNotEmpty() && s.all { it in '0'..'9' } }
            ?.take(9)?.padEnd(9, '0')?.toInt() ?: 0
        return local.withNano(nanos)
    }

    /** The capture time with sub-seconds. A camera offset is applied when given; otherwise the time counts as UTC. */
    internal fun captureTime(r: ExifRecord): java.time.Instant? {
        val local = localCaptureTime(r) ?: return null
        val offset = r.offset?.let { runCatching { ZoneOffset.of(it) }.getOrNull() } ?: ZoneOffset.UTC
        return local.toInstant(offset)
    }
}
