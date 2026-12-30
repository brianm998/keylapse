package io.github.brianm998.keylapse.corpus.github

import io.github.brianm998.keylapse.corpus.CorpusFrame
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest

/** One frame inside a pack. [offset] counts from the start of the frame bytes. */
@Serializable
data class PackEntry(val name: String, val size: Long, val sha256: String, val offset: Long)

/** The index of a pack and where the frame bytes start. */
class PackIndex(val entries: List<PackEntry>, val dataStart: Long) {
    val totalFrameBytes: Long get() = entries.sumOf { it.size }
}

@Serializable
private data class IndexDto(val formatVersion: Int, val entries: List<PackEntry>)

/**
 * A pack is one uncompressed file [DESIGN]: `KLPK`, the index length as 8 bytes (big endian), the index as JSON (frame
 * names, sizes, SHA-256 and offsets), then the frame bytes one after another. Reading takes only the names in the index
 * and never writes outside the target folder.
 */
object PackFormat {
    private val MAGIC = byteArrayOf('K'.code.toByte(), 'L'.code.toByte(), 'P'.code.toByte(), 'K'.code.toByte())
    const val HEADER_BYTES = 12L
    private const val MAX_INDEX_BYTES = 64L shl 20
    private val HEX = Regex("[0-9a-f]{64}")
    private val json = Json { encodeDefaults = true }

    /** The entries of a pack holding [frames] in order. */
    fun entriesFor(frames: List<CorpusFrame>): List<PackEntry> {
        var offset = 0L
        return frames.map { f -> PackEntry(f.name, f.size, f.sha256, offset).also { offset += f.size } }
    }

    fun indexBytes(entries: List<PackEntry>): ByteArray =
        json.encodeToString(IndexDto.serializer(), IndexDto(1, entries)).toByteArray(Charsets.UTF_8)

    /** The exact size of a pack holding [frames]. */
    fun packSize(frames: List<CorpusFrame>): Long = HEADER_BYTES + indexBytes(entriesFor(frames)).size + frames.sumOf { it.size }

    /** True when [name] is one plain file name: no folder part, no `..`, no drive, no control character. */
    fun isSafeName(name: String): Boolean =
        name.isNotEmpty() && name.length <= 255 && name != "." && name != ".." &&
            name.none { it == '/' || it == '\\' || it == ':' || it.isISOControl() } && !name.endsWith(".") && !name.endsWith(" ")

    /**
     * Writes a pack of [frames] read from [files] (same order). Every frame is checked against its size and hash while it is
     * copied, so a changed local frame is refused and never packed.
     */
    fun write(target: Path, frames: List<CorpusFrame>, files: List<Path>) {
        require(frames.size == files.size) { "one file per frame" }
        val index = indexBytes(entriesFor(frames))
        Files.newOutputStream(target, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE).use { out ->
            out.write(MAGIC)
            out.write(ByteBuffer.allocate(8).putLong(index.size.toLong()).array())
            out.write(index)
            frames.forEachIndexed { i, frame ->
                val hash = try {
                    Files.newInputStream(files[i]).use { copyHashing(it, out, frame.size, checkEnd = true) }
                } catch (e: IOException) {
                    throw GithubRefused("Could not read the frame ${frame.name}: ${e.javaClass.simpleName}")
                }
                if (hash != frame.sha256) throw GithubRefused("The local frame ${frame.name} does not match the manifest; it is not packed.")
            }
        }
    }

    /** Reads and checks the index of [pack]. Does not read the frame bytes. */
    fun read(pack: Path): PackIndex = FileChannel.open(pack, StandardOpenOption.READ).use { readIndex(it) }

    /**
     * Checks that [pack] holds exactly [expected] (names, sizes, hashes) and that every frame's bytes match its hash.
     */
    fun verify(pack: Path, expected: List<CorpusFrame>): Boolean = try {
        FileChannel.open(pack, StandardOpenOption.READ).use { ch ->
            val index = readIndex(ch)
            index.entries == entriesFor(expected) && index.entries.all { frameHash(ch, index, it) == it.sha256 }
        }
    } catch (_: GithubRefused) {
        false
    } catch (_: IOException) {
        false
    }

    /**
     * Writes the frames [wanted] from [pack] into [targetDir] (through a temporary name, then a rename) and returns their
     * paths. A name that is not in the index, or would land outside [targetDir], is refused; so is a frame whose bytes do
     * not match its hash.
     */
    fun extract(pack: Path, wanted: Collection<String>, targetDir: Path): List<Path> {
        val root = targetDir.toAbsolutePath().normalize()
        Files.createDirectories(root)
        return FileChannel.open(pack, StandardOpenOption.READ).use { ch ->
            val index = readIndex(ch)
            val byName = index.entries.associateBy { it.name }
            wanted.map { name ->
                val entry = byName[name] ?: throw GithubRefused("The pack has no frame named '${shown(name)}'.")
                val target = root.resolve(entry.name).normalize()
                if (target.parent != root) throw GithubRefused("The frame name '${shown(entry.name)}' would leave the target folder; refused.")
                val temp = root.resolve(".${entry.name}.part")
                try {
                    val hash = Files.newOutputStream(temp, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE).use { out ->
                        ch.position(index.dataStart + entry.offset)
                        copyHashing(Channels.newInputStream(ch), out, entry.size)
                    }
                    if (hash != entry.sha256) throw GithubRefused("The frame '${shown(entry.name)}' in the pack does not match its hash.")
                    try {
                        Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                    } catch (_: AtomicMoveNotSupportedException) {
                        Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING)
                    }
                } finally {
                    Files.deleteIfExists(temp)
                }
                target
            }
        }
    }

    private fun shown(name: String) = name.filter { !it.isISOControl() }.take(80)

    private fun frameHash(ch: FileChannel, index: PackIndex, entry: PackEntry): String {
        ch.position(index.dataStart + entry.offset)
        return copyHashing(Channels.newInputStream(ch), OutputStream.nullOutputStream(), entry.size)
    }

    private fun readIndex(ch: FileChannel): PackIndex {
        val fileSize = ch.size()
        if (fileSize < HEADER_BYTES) throw GithubRefused("The pack is too short to be a pack.")
        val head = ByteBuffer.allocate(HEADER_BYTES.toInt())
        readFully(ch, head, 0)
        val bytes = head.array()
        if (!bytes.copyOfRange(0, 4).contentEquals(MAGIC)) throw GithubRefused("The file is not a pack (wrong start).")
        val indexLength = ByteBuffer.wrap(bytes, 4, 8).long
        if (indexLength <= 0 || indexLength > MAX_INDEX_BYTES || indexLength > fileSize - HEADER_BYTES) {
            throw GithubRefused("The pack's index length is not valid.")
        }
        val raw = ByteBuffer.allocate(indexLength.toInt())
        readFully(ch, raw, HEADER_BYTES)
        val dto = try {
            json.decodeFromString(IndexDto.serializer(), String(raw.array(), Charsets.UTF_8))
        } catch (e: Exception) {
            throw GithubRefused("The pack's index is damaged.")
        }
        if (dto.formatVersion != 1) throw GithubRefused("The pack is from a different format version (${dto.formatVersion}).")
        val dataStart = HEADER_BYTES + indexLength
        val dataLength = fileSize - dataStart
        var expectedOffset = 0L
        val seen = HashSet<String>()
        for (e in dto.entries) {
            if (!isSafeName(e.name)) throw GithubRefused("The pack lists a frame name that is not a plain file name; refused.")
            if (!seen.add(e.name)) throw GithubRefused("The pack lists the same frame name twice; refused.")
            if (e.size < 0 || e.offset != expectedOffset || e.size > dataLength - e.offset) {
                throw GithubRefused("The pack's index points outside the file (frame '${shown(e.name)}').")
            }
            if (!HEX.matches(e.sha256)) throw GithubRefused("The pack's index has a hash that is not valid.")
            expectedOffset += e.size
        }
        if (expectedOffset != dataLength) throw GithubRefused("The pack's size does not match its index.")
        return PackIndex(dto.entries, dataStart)
    }

    private fun readFully(ch: FileChannel, buf: ByteBuffer, position: Long) {
        var pos = position
        while (buf.hasRemaining()) {
            val n = ch.read(buf, pos)
            if (n < 0) throw GithubRefused("The pack ends too early.")
            pos += n
        }
    }

    /** Copies exactly [size] bytes, returns their SHA-256 as hex; a shorter or longer input is refused. */
    private fun copyHashing(input: InputStream, out: OutputStream, size: Long, checkEnd: Boolean = false): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(1 shl 16)
        var left = size
        while (left > 0) {
            val n = input.read(buffer, 0, minOf(buffer.size.toLong(), left).toInt())
            if (n < 0) throw GithubRefused("A frame is shorter than the manifest says.")
            digest.update(buffer, 0, n)
            out.write(buffer, 0, n)
            left -= n
        }
        if (checkEnd && input.read() >= 0) throw GithubRefused("A frame is longer than the manifest says.")
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
