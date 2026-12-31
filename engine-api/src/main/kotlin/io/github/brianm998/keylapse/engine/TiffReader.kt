package io.github.brianm998.keylapse.engine

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.nio.file.Path
import java.nio.file.StandardOpenOption

/** Layout of a classic TIFF's first image, read from its header and first directory. */
data class TiffInfo(
    val width: Int,
    val height: Int,
    val bitsPerSample: Int,
    val channels: Int,
    val compression: Int,
    val planar: Boolean,
    val bigEndian: Boolean,
    val rowsPerStrip: Int,
    val stripOffsets: List<Long>,
    val stripByteCounts: List<Long>,
)

class ImageFormatException(message: String) : IOException(message)

/** A small hand-written reader: classic TIFF, first directory only, no 8-bit image classes. */
object TiffReader {
    private const val TAG_WIDTH = 256
    private const val TAG_HEIGHT = 257
    private const val TAG_BITS = 258
    private const val TAG_COMPRESSION = 259
    private const val TAG_STRIP_OFFSETS = 273
    private const val TAG_SAMPLES = 277
    private const val TAG_ROWS_PER_STRIP = 278
    private const val TAG_STRIP_COUNTS = 279
    private const val TAG_PLANAR = 284

    fun readInfo(path: Path): TiffInfo =
        FileChannel.open(path, StandardOpenOption.READ).use { readInfo(it) }

    private fun readInfo(ch: FileChannel): TiffInfo {
        val size = ch.size()
        if (size == 0L) throw ImageFormatException("file is empty")
        if (size < 8) throw ImageFormatException("file is too short for a TIFF header")
        val head = read(ch, 0, 8, ByteOrder.BIG_ENDIAN)
        val bo = when {
            head.get(0) == 'I'.code.toByte() && head.get(1) == 'I'.code.toByte() -> ByteOrder.LITTLE_ENDIAN
            head.get(0) == 'M'.code.toByte() && head.get(1) == 'M'.code.toByte() -> ByteOrder.BIG_ENDIAN
            else -> throw ImageFormatException("not a TIFF: bad byte order mark")
        }
        head.order(bo)
        if (head.getShort(2).toInt() and 0xFFFF != 42) throw ImageFormatException("not a classic TIFF: bad magic")
        val ifd = head.getInt(4).toLong() and 0xFFFFFFFFL
        if (ifd < 8 || ifd + 2 > size) throw ImageFormatException("directory offset is outside the file")
        val count = read(ch, ifd, 2, bo).getShort(0).toInt() and 0xFFFF
        if (count == 0 || ifd + 2 + count * 12L > size) throw ImageFormatException("truncated directory")
        val entries = read(ch, ifd + 2, count * 12, bo)

        val values = HashMap<Int, List<Long>>()
        for (i in 0 until count) {
            val o = i * 12
            val tag = entries.getShort(o).toInt() and 0xFFFF
            val type = entries.getShort(o + 2).toInt() and 0xFFFF
            val n = entries.getInt(o + 4).toLong() and 0xFFFFFFFFL
            val unit = when (type) { 1, 2, 6, 7 -> 1; 3, 8 -> 2; 4, 9, 11 -> 4; 5, 10, 12 -> 8; else -> 0 }
            if (unit == 0 || tag !in KNOWN) continue
            if (type != 3 && type != 4) throw ImageFormatException("tag $tag has unsupported type $type")
            val total = n * unit
            if (n > 1_000_000) throw ImageFormatException("tag $tag has too many values")
            val data: ByteBuffer = if (total <= 4) {
                entries.duplicate().apply { position(o + 8) }.slice().order(bo)
            } else {
                val off = entries.getInt(o + 8).toLong() and 0xFFFFFFFFL
                if (off + total > size) throw ImageFormatException("tag $tag data is outside the file")
                read(ch, off, total.toInt(), bo)
            }
            values[tag] = List(n.toInt()) {
                if (type == 3) (data.getShort(it * 2).toInt() and 0xFFFF).toLong()
                else data.getInt(it * 4).toLong() and 0xFFFFFFFFL
            }
        }

        fun one(tag: Int, default: Long? = null): Long =
            values[tag]?.firstOrNull() ?: default ?: throw ImageFormatException("missing TIFF tag $tag")

        val width = one(TAG_WIDTH)
        val height = one(TAG_HEIGHT)
        if (width <= 0L || height <= 0L || width > Int.MAX_VALUE.toLong() || height > Int.MAX_VALUE.toLong()) {
            throw ImageFormatException("bad image size ${width}x$height")
        }
        val samples = one(TAG_SAMPLES, 1).toInt()
        val bits = values[TAG_BITS] ?: listOf(1L)
        if (samples < 1 || bits.size != samples && bits.size != 1 || bits.distinct().size != 1) {
            throw ImageFormatException("mixed or inconsistent bits per sample: $bits")
        }
        val rows = one(TAG_ROWS_PER_STRIP, height).coerceIn(1, height).toInt()
        val offsets = values[TAG_STRIP_OFFSETS] ?: throw ImageFormatException("missing strip offsets (tiled TIFFs are not supported)")
        val counts = values[TAG_STRIP_COUNTS] ?: throw ImageFormatException("missing strip byte counts")
        val strips = ((height + rows - 1) / rows).toInt()
        val planar = one(TAG_PLANAR, 1) == 2L
        val expected = if (planar) strips * samples else strips
        if (offsets.size != expected || counts.size != expected) throw ImageFormatException("strip table does not match the image size")
        for (i in offsets.indices) {
            if (offsets[i] + counts[i] > size) throw ImageFormatException("truncated: strip $i ends past the end of the file")
        }
        return TiffInfo(
            width.toInt(), height.toInt(), bits[0].toInt(), samples, one(TAG_COMPRESSION, 1).toInt(),
            planar, bo == ByteOrder.BIG_ENDIAN, rows, offsets, counts,
        )
    }

    private val KNOWN = setOf(
        TAG_WIDTH, TAG_HEIGHT, TAG_BITS, TAG_COMPRESSION, TAG_STRIP_OFFSETS, TAG_SAMPLES,
        TAG_ROWS_PER_STRIP, TAG_STRIP_COUNTS, TAG_PLANAR,
    )

    /**
     * Streams the samples of an uncompressed, chunky, 16-bit TIFF in file order, up to [chunkSamples] at a time.
     * [consumer] gets a buffer (reused between calls) and how many leading values of it are valid, as 0..65535.
     */
    fun streamSamples16(path: Path, chunkSamples: Int = 65536, consumer: (IntArray, Int) -> Unit): TiffInfo =
        stream(path, 16, chunkSamples, consumer)

    /**
     * The same for an uncompressed, chunky, 8-bit TIFF; values are 0..255. It exists for checks that compare
     * renders of the 8-bit route (the slider, settings and preview-match checks). It never stands in for [streamSamples16] in a bit-depth check.
     */
    fun streamSamples8(path: Path, chunkSamples: Int = 65536, consumer: (IntArray, Int) -> Unit): TiffInfo =
        stream(path, 8, chunkSamples, consumer)

    private fun stream(path: Path, bits: Int, chunkSamples: Int, consumer: (IntArray, Int) -> Unit): TiffInfo {
        require(chunkSamples > 0) { "chunkSamples must be positive" }
        val unit = bits / 8
        FileChannel.open(path, StandardOpenOption.READ).use { ch ->
            val info = readInfo(ch)
            if (info.bitsPerSample != bits) throw ImageFormatException("not $bits-bit: ${info.bitsPerSample} bits per sample")
            if (info.compression != 1) throw ImageFormatException("compressed TIFFs are not supported (compression ${info.compression})")
            if (info.planar) throw ImageFormatException("planar TIFFs are not supported")
            val order = if (info.bigEndian) ByteOrder.BIG_ENDIAN else ByteOrder.LITTLE_ENDIAN
            val rowBytes = info.width.toLong() * info.channels * unit
            var rowsLeft = info.height.toLong()
            val out = IntArray(chunkSamples)
            val buf = ByteBuffer.allocate(chunkSamples * unit).order(order)
            for (s in info.stripOffsets.indices) {
                val rows = minOf(info.rowsPerStrip.toLong(), rowsLeft)
                val need = rows * rowBytes
                if (info.stripByteCounts[s] < need) throw ImageFormatException("strip $s is smaller than its rows need")
                rowsLeft -= rows
                var pos = info.stripOffsets[s]
                var remaining = need
                while (remaining > 0) {
                    val n = minOf(remaining, buf.capacity().toLong()).toInt()
                    buf.clear().limit(n)
                    while (buf.hasRemaining()) {
                        if (ch.read(buf, pos + buf.position()) < 0) throw ImageFormatException("truncated while reading samples")
                    }
                    buf.flip()
                    val count = n / unit
                    if (unit == 2) for (i in 0 until count) out[i] = buf.getShort(i * 2).toInt() and 0xFFFF
                    else for (i in 0 until count) out[i] = buf.get(i).toInt() and 0xFF
                    consumer(out, count)
                    pos += n
                    remaining -= n
                }
            }
            return info
        }
    }

    private fun read(ch: FileChannel, pos: Long, len: Int, order: ByteOrder): ByteBuffer {
        val b = ByteBuffer.allocate(len)
        while (b.hasRemaining()) {
            if (ch.read(b, pos + b.position()) < 0) throw ImageFormatException("truncated file")
        }
        return b.flip().order(order)
    }
}
