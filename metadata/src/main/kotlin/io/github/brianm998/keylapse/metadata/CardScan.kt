package io.github.brianm998.keylapse.metadata

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.time.Instant
import java.time.LocalDateTime

/** The result of walking a card: its raws, what was left out, and folders that could not be read. */
class CardListing(
    val files: List<Path>,
    val skippedCount: Int,
    val issues: List<ImportIssue>,
)

/** One raw on the card with what is known about it. Only read from the card, never changed. */
data class CardPhoto(
    val path: Path,
    val relativePath: String,
    val size: Long,
    val modified: Instant,
    /** Capture time on the camera's clock, no offset applied: use this for file names. */
    val localCaptureTime: LocalDateTime?,
    val captureTime: Instant?,
    val camera: String?,
    /** Set when the metadata could not be read; the file must still be copied. */
    val error: String?,
)

/** Finds and reads the raws of a camera card spread over folders such as `DCIM/100MSDCF`. */
object CardScan {
    /** Lists the supported raws under [root], sorted by relative path. Only reads listings. */
    fun list(root: Path): CardListing {
        val files = ArrayList<Path>()
        val issues = ArrayList<ImportIssue>()
        var skipped = 0
        val visitor = object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (dir != root && dir.fileName.toString().startsWith(".")) return FileVisitResult.SKIP_SUBTREE
                return FileVisitResult.CONTINUE
            }

            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                when {
                    !attrs.isRegularFile -> {}
                    FolderImport.isSupportedRaw(file.fileName.toString()) -> files.add(file)
                    else -> skipped++
                }
                return FileVisitResult.CONTINUE
            }

            override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult {
                val rel = relative(root, file)
                issues += ImportIssue(rel, IssueKind.UNREADABLE, exc.message ?: exc.javaClass.simpleName)
                return FileVisitResult.CONTINUE
            }
        }
        // No FOLLOW_LINKS: symbolic links are not followed, and links to files are not regular files.
        Files.walkFileTree(root, visitor)
        return CardListing(files.sortedBy { relative(root, it) }, skipped, issues)
    }

    private fun relative(root: Path, file: Path): String =
        root.relativize(file).joinToString("/") { it.toString() }

    private fun normal(text: String): String = text.replace('\\', '/')

    private fun key(p: Path): String = normal(p.toAbsolutePath().normalize().toString())

    /** Reads metadata for [files] in batches of [batchSize]. Cancelling stops between batches. */
    suspend fun read(
        root: Path,
        files: List<Path>,
        source: MetadataSource,
        batchSize: Int = 50,
        progress: (done: Int, total: Int) -> Unit = { _, _ -> },
    ): List<CardPhoto> {
        require(batchSize > 0) { "batchSize must be positive" }
        val out = ArrayList<CardPhoto>(files.size)
        progress(0, files.size)
        for (batch in files.chunked(batchSize)) {
            currentCoroutineContext().ensureActive()
            var failure: String? = null
            val records = try {
                source.read(batch)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                failure = e.message ?: e.javaClass.simpleName
                emptyList()
            }
            val byPath = HashMap<String, ExifRecord>()
            val nameCounts = records.groupingBy { it.fileName }.eachCount()
            for (r in records) r.sourceFile?.let { byPath[normal(it)] = r }
            val batchNames = batch.groupingBy { it.fileName.toString() }.eachCount()
            for (path in batch) {
                val name = path.fileName.toString()
                val record = byPath[key(path)]
                    ?: byPath[normal(path.toString())]
                    ?: records.firstOrNull {
                        it.sourceFile == null && it.fileName == name && nameCounts[name] == 1 && batchNames[name] == 1
                    }
                val attrs = Files.readAttributes(path, BasicFileAttributes::class.java)
                val error = when {
                    record == null -> failure ?: "no metadata was returned"
                    else -> record.error
                }
                val usable = if (error == null) record else null
                out += CardPhoto(
                    path = path.toAbsolutePath(),
                    relativePath = relative(root, path),
                    size = attrs.size(),
                    modified = attrs.lastModifiedTime().toInstant(),
                    localCaptureTime = usable?.let { FolderImport.localCaptureTime(it) },
                    captureTime = usable?.let { FolderImport.captureTime(it) },
                    camera = usable?.let { FolderImport.cameraOf(it) },
                    error = error,
                )
            }
            progress(out.size, files.size)
        }
        return out
    }
}
