package io.github.brianm998.keylapse.render

import io.github.brianm998.keylapse.engine.ImageFormat
import io.github.brianm998.keylapse.engine.ImageInfo
import java.io.IOException
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption
import java.security.MessageDigest

/**
 * Everything that decides what a render produces. The engine and its version are kept readable so a
 * refusal can name them; the rest are hashes, compared as a whole and named by category.
 */
data class RenderFingerprint(
    val engine: String,
    val version: String,
    val settings: String,
    val sources: String,
    val export: String,
) {
    /** Why a render with this fingerprint cannot continue one that had [old]. Empty when it can. */
    fun differencesFrom(old: RenderFingerprint): List<String> = buildList {
        if (engine != old.engine) add("the engine changed from ${old.engine} to $engine")
        else if (version != old.version) add("the $engine version changed from ${old.version} to $version")
        if (settings != old.settings) add("the settings (keyframes or resolved values) are different")
        if (sources != old.sources) add("the source files or the chosen frames are different")
        if (export != old.export) add("the export settings (what is saved, format, width, frame rate, bit depth, chunk size, output or photo folder) or the way Keylapse makes the pictures are different")
    }
}

/** One developed photo kept in the photo folder, with what it must still be when a stopped export continues. */
data class JournalPhoto(val name: String, val bytes: Long, val sha256: String)

/** One finished chunk. [file] is null when no frame of the chunk survived or no video is made. [photos] are its kept photos. */
data class JournalChunk(
    val number: Int,
    val frames: Int,
    val bytes: Long,
    val sha256: String,
    val file: String?,
    val missing: List<MissingFrame>,
    val photos: List<JournalPhoto> = emptyList(),
)

/**
 * The record of a render kept in its run directory: what it was made from, the chunk plan and each
 * verified segment. Written after every verified segment, atomically; the last line is a checksum of
 * the rest, so a torn or edited file is read as damaged and never trusted.
 */
data class RenderJournal(
    val fingerprint: RenderFingerprint,
    val chunkCount: Int,
    val chunkSize: Int,
    val reference: ImageInfo?,
    val chunks: List<JournalChunk>,
    val masterHash: String? = null,
) {
    fun text(): String {
        val body = buildString {
            appendLine(MAGIC)
            appendLine(line("engine", fingerprint.engine))
            appendLine(line("version", fingerprint.version))
            appendLine(line("settings", fingerprint.settings))
            appendLine(line("sources", fingerprint.sources))
            appendLine(line("export", fingerprint.export))
            appendLine(line("plan", chunkCount.toString(), chunkSize.toString()))
            reference?.let { appendLine(line("image", it.width.toString(), it.height.toString(), it.bitsPerSample.toString(), it.channels.toString())) }
            masterHash?.let { appendLine(line("master", it)) }
            for (c in chunks) {
                appendLine(line("done", c.number.toString(), c.frames.toString(), c.bytes.toString(), c.sha256, c.file ?: "-"))
                for (m in c.missing) appendLine(line("missing", c.number.toString(), m.index.toString(), m.source.toString(), m.reason))
                for (p in c.photos) appendLine(line("photo", c.number.toString(), p.name, p.bytes.toString(), p.sha256))
            }
        }
        return body + "end\t" + sha256(body.toByteArray(StandardCharsets.UTF_8)) + "\n"
    }

    /** Written to a temporary file, flushed to disk, then renamed over the old journal. */
    fun write(directory: Path) {
        val temporary = directory.resolve("$FILE.tmp")
        FileChannel.open(temporary, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING).use {
            val bytes = java.nio.ByteBuffer.wrap(text().toByteArray(StandardCharsets.UTF_8))
            while (bytes.hasRemaining()) it.write(bytes)
            it.force(true)
        }
        moveAtomically(temporary, directory.resolve(FILE))
    }

    sealed interface Read {
        data object Absent : Read
        data class Damaged(val reason: String) : Read
        data class Found(val journal: RenderJournal) : Read
    }

    companion object {
        const val FILE = "journal.txt"
        private const val MAGIC = "keylapse-render-journal 1"

        fun read(directory: Path): Read {
            val file = directory.resolve(FILE)
            if (!Files.exists(file, NOFOLLOW_LINKS)) return Read.Absent
            return try {
                parse(Files.readString(file, StandardCharsets.UTF_8))
            } catch (e: IOException) {
                Read.Damaged("it cannot be read: ${e.message}")
            } catch (e: RuntimeException) {
                Read.Damaged("it is not valid")
            }
        }

        fun parse(text: String): Read = try {
            parseText(text)
        } catch (e: RuntimeException) {
            Read.Damaged("it is not valid")
        }

        private fun parseText(text: String): Read {
            val marker = text.lastIndexOf("end\t")
            if (marker < 0 || !text.endsWith("\n") || (marker > 0 && text[marker - 1] != '\n')) return Read.Damaged("it has no end mark")
            val body = text.substring(0, marker)
            if (text.substring(marker).trimEnd('\n') != "end\t" + sha256(body.toByteArray(StandardCharsets.UTF_8))) {
                return Read.Damaged("its checksum does not match")
            }
            val lines = body.lines().dropLast(1)
            if (lines.firstOrNull() != MAGIC) return Read.Damaged("it is from another version")
            val fields = lines.drop(1).map { l -> l.split('\t').map { URLDecoder.decode(it, StandardCharsets.UTF_8) } }
            fun one(name: String) = fields.singleOrNull { it[0] == name } ?: error("'$name' is missing")
            val engine = one("engine")[1]
            val version = one("version")[1]
            val settings = one("settings")[1]
            val sources = one("sources")[1]
            val export = one("export")[1]
            val plan = one("plan")
            val image = fields.singleOrNull { it[0] == "image" }?.let {
                ImageInfo(ImageFormat.TIFF, it[1].toInt(), it[2].toInt(), it[3].toInt(), it[4].toInt())
            }
            val chunks = mutableListOf<JournalChunk>()
            for (f in fields) {
                when (f[0]) {
                    "done" -> chunks += JournalChunk(f[1].toInt(), f[2].toInt(), f[3].toLong(), f[4], f[5].takeUnless { it == "-" }, emptyList())
                    "missing" -> {
                        val last = chunks.lastOrNull()
                        if (last == null || last.number != f[1].toInt()) return Read.Damaged("a missing frame has no chunk")
                        chunks[chunks.lastIndex] = last.copy(missing = last.missing + MissingFrame(f[2].toInt(), Path.of(f[3]), f[4]))
                    }
                    "photo" -> {
                        val last = chunks.lastOrNull()
                        if (last == null || last.number != f[1].toInt()) return Read.Damaged("a photo has no chunk")
                        chunks[chunks.lastIndex] = last.copy(photos = last.photos + JournalPhoto(f[2], f[3].toLong(), f[4]))
                    }
                }
            }
            if (chunks.withIndex().any { (i, c) -> c.number != i }) return Read.Damaged("its chunks are out of order")
            val journal = RenderJournal(
                RenderFingerprint(engine, version, settings, sources, export), plan[1].toInt(), plan[2].toInt(), image, chunks,
                fields.singleOrNull { it[0] == "master" }?.get(1),
            )
            if (chunks.size > journal.chunkCount) return Read.Damaged("it lists more chunks than were planned")
            return Read.Found(journal)
        }

        private fun line(vararg fields: String) = fields.joinToString("\t") { URLEncoder.encode(it, StandardCharsets.UTF_8) }

        /** The directory of the old scheme, which depended on the source folder alone. */
        fun legacyRunDirectory(segments: Path, source: Path): Path =
            segments.resolve("final-" + sha256(source.toString().toByteArray()).take(16))

        /**
         * Where the finished chunks of an export of [source] with [engine] are kept. Each engine has its own, so a stopped export
         * of one engine survives an export with the other. Work the old scheme left (its journal names [engine] and holds finished
         * chunks) is still used by that engine; for any other engine it is left alone, never deleted or mixed.
         */
        fun runDirectory(segments: Path, source: Path, engine: String): Path {
            val current = segments.resolve("final-" + sha256((source.toString() + "\n" + engine).toByteArray()).take(16))
            val legacy = legacyRunDirectory(segments, source)
            return if (legacyEngine(legacy) == engine && read(current) is Read.Absent) legacy else current
        }

        /** The engine named by a stopped export in an old-scheme directory; null when it holds no finished chunk. */
        fun legacyEngine(legacy: Path): String? =
            (read(legacy) as? Read.Found)?.journal?.takeIf { it.chunks.isNotEmpty() }?.fingerprint?.engine

        fun sha256(bytes: ByteArray): String = hex(MessageDigest.getInstance("SHA-256").digest(bytes))

        fun sha256(file: Path): String {
            val digest = MessageDigest.getInstance("SHA-256")
            Files.newInputStream(file).use { input ->
                val buffer = ByteArray(1 shl 16)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    digest.update(buffer, 0, n)
                }
            }
            return hex(digest.digest())
        }

        private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }

        /** Renames [from] over [to] atomically where the file system can, otherwise by copying beside it first. */
        fun moveAtomically(from: Path, to: Path) {
            try {
                Files.move(from, to, ATOMIC_MOVE, REPLACE_EXISTING)
            } catch (e: AtomicMoveNotSupportedException) {
                val partial = to.resolveSibling(".${to.fileName}.partial")
                Files.move(from, partial, REPLACE_EXISTING)
                Files.move(partial, to, REPLACE_EXISTING)
            }
        }
    }
}

/**
 * A lock the operating system holds for the process: it ends when the process does, however it ends, so a
 * lock left by a crash is never mistaken for a running render.
 */
class RunLock private constructor(private val channel: FileChannel, private val lock: FileLock) : AutoCloseable {
    override fun close() {
        try {
            lock.release()
        } finally {
            channel.close()
        }
    }

    companion object {
        const val FILE = "render.lock"

        /** Null when another render, in this or another process, holds it. */
        fun tryAcquire(file: Path): RunLock? {
            val channel = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE)
            return try {
                channel.tryLock()?.let { RunLock(channel, it) }.also { if (it == null) channel.close() }
            } catch (e: OverlappingFileLockException) {
                channel.close()
                null
            } catch (e: IOException) {
                channel.close()
                throw e
            }
        }
    }
}
