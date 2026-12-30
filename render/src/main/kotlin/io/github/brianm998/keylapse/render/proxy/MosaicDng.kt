package io.github.brianm998.keylapse.render.proxy

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path

/**
 * The file is a mosaic DNG that cannot be shrunk by this code, or is damaged. [damaged] is true for a file that
 * ends too early or points outside itself; false for a well-formed file of another kind (X-Trans, linear, tiled).
 * Neither is a program error: the caller keeps the reason and carries on without a proxy.
 */
class MosaicRefused(message: String, val damaged: Boolean = false) : Exception(message)

/**
 * What [MosaicDng] found in the full-size image of a DNG. Sizes are in samples; the strip is where the
 * pixels are, as byte positions in the file.
 */
class MosaicInfo(
    val width: Int,
    val height: Int,
    val stripOffset: Long,
    val stripBytes: Long,
    val fileBytes: Long,
    val littleEndian: Boolean,
    /** The four values of `CFAPattern`, row by row. */
    val pattern: List<Int>,
    /** `DefaultCropOrigin` (x, y) and `DefaultCropSize` (w, h) when the file has them. */
    val cropOrigin: Pair<Int, Int>?,
    val cropSize: Pair<Int, Int>?,
    /** `ActiveArea` as top, left, bottom, right when the file has it. */
    val activeArea: List<Int>?,
    /** Whether tag 50972 or 51111 is still in the first directory. */
    val hasDigests: Boolean,
)

/**
 * A small reader and writer for the output of Adobe DNG Converter and nothing else (docs/technical-guide.md,
 * "Raw proxies"). It finds the full-size image through the `SubIFDs` of the first directory and accepts it only
 * when it is a classic TIFF with photometric 32803 (CFA), a 2x2 pattern, one 16-bit sample, no compression and
 * one strip. Everything else is [MosaicRefused].
 *
 * Samples stay 16-bit integers from the file to the file: there are no image classes in between.
 */
class MosaicDng private constructor(
    private val bytes: ByteArray,
    private val buf: ByteBuffer,
    private val firstDirectory: Int,
    private val raw: Directory,
    val info: MosaicInfo,
) {
    /** One directory: where it is and the entries it holds, by tag. */
    private class Directory(val offset: Int, val entries: Map<Int, Entry>)

    private class Entry(val tag: Int, val type: Int, val count: Int, val at: Int)

    /**
     * The file for this mosaic reduced by [factor] (4 or 8) on each side: every output sample is the rounded mean
     * of the factor x factor samples of the same colour in its block. Block origin for output (x, y) is
     * (x/2*2f + x%2, y/2*2f + y%2) with step 2, so the 2x2 pattern and its phase stay exactly as they were.
     */
    fun shrink(factor: Int): ByteArray {
        require(factor > 0) { "factor must be positive" }
        try {
            return shrinkChecked(factor)
        } catch (e: IndexOutOfBoundsException) {
            throw MosaicRefused("The file points outside itself", damaged = true)
        }
    }

    private fun shrinkChecked(factor: Int): ByteArray {
        val w = info.width
        val h = info.height
        val ow = w / (2 * factor) * 2
        val oh = h / (2 * factor) * 2
        if (ow < 2 || oh < 2) throw MosaicRefused("The image is too small to shrink by $factor")
        val activeW: Int
        val activeH: Int
        val newArea: List<Int>?
        val area = info.activeArea
        if (area == null) {
            newArea = null; activeW = ow; activeH = oh
        } else {
            // Keep the pattern's phase: every edge lands on an even sample.
            val top = roundUpEven(ceilDiv(area[0], factor))
            val left = roundUpEven(ceilDiv(area[1], factor))
            val bottom = minOf(oh, area[2] / factor / 2 * 2)
            val right = minOf(ow, area[3] / factor / 2 * 2)
            if (bottom - top < 2 || right - left < 2) throw MosaicRefused("The active area is too small to shrink by $factor")
            newArea = listOf(top, left, bottom, right)
            activeW = right - left
            activeH = bottom - top
        }
        var newOrigin: Pair<Int, Int>? = null
        var newSize: Pair<Int, Int>? = null
        val origin = info.cropOrigin
        val size = info.cropSize
        if (origin != null) {
            val ox = origin.first / factor / 2 * 2
            val oy = origin.second / factor / 2 * 2
            if (ox >= activeW || oy >= activeH) throw MosaicRefused("The crop lies outside the shrunken image")
            newOrigin = ox to oy
        }
        if (size != null) {
            val ox = newOrigin?.first ?: 0
            val oy = newOrigin?.second ?: 0
            val sw = minOf(maxOf(1, size.first / factor), activeW - ox)
            val sh = minOf(maxOf(1, size.second / factor), activeH - oy)
            newSize = sw to sh
        }

        // Average into a new strip.
        val src = buf.duplicate().order(buf.order())
        val stripStart = info.stripOffset.toInt()
        val strip = ByteArray(ow * oh * 2)
        val out = ByteBuffer.wrap(strip).order(buf.order())
        val count = factor * factor
        val half = count / 2
        for (y in 0 until oh) {
            val sy = y / 2 * 2 * factor + y % 2
            for (x in 0 until ow) {
                val sx = x / 2 * 2 * factor + x % 2
                var sum = 0
                var row = sy
                for (j in 0 until factor) {
                    var at = stripStart + (row * w + sx) * 2
                    for (i in 0 until factor) {
                        sum += src.getShort(at).toInt() and 0xFFFF
                        at += 4
                    }
                    row += 2
                }
                out.putShort((y * ow + x) * 2, ((sum + half) / count).toShort())
            }
        }

        // Everything before the strip is copied, edited, and the new strip follows it.
        val head = bytes.copyOf(stripStart + strip.size)
        System.arraycopy(strip, 0, head, stripStart, strip.size)
        val hb = ByteBuffer.wrap(head).order(buf.order())
        fun set(tag: Int, vararg v: Int) {
            val e = raw.entries[tag] ?: return
            for ((i, value) in v.withIndex()) writeValue(hb, e, i, value)
        }
        set(256, ow)
        set(257, oh)
        set(278, oh)
        set(279, strip.size)
        newOrigin?.let { set(50719, it.first, it.second) }
        newSize?.let { set(50720, it.first, it.second) }
        newArea?.let { set(50829, *it.toIntArray()) }
        removeTags(hb, firstDirectory, DIGEST_TAGS)
        return head
    }

    private fun removeTags(b: ByteBuffer, directory: Int, tags: Set<Int>) {
        val n = b.getShort(directory).toInt() and 0xFFFF
        val kept = ArrayList<ByteArray>()
        for (i in 0 until n) {
            val at = directory + 2 + 12 * i
            val tag = b.getShort(at).toInt() and 0xFFFF
            if (tag !in tags) kept += ByteArray(12).also { for (k in 0 until 12) it[k] = b.get(at + k) }
        }
        val next = b.getInt(directory + 2 + 12 * n)
        b.putShort(directory, kept.size.toShort())
        for ((i, e) in kept.withIndex()) for (k in 0 until 12) b.put(directory + 2 + 12 * i + k, e[k])
        val end = directory + 2 + 12 * kept.size
        b.putInt(end, next)
        // The freed bytes are no longer part of the directory.
        for (k in end + 4 until directory + 2 + 12 * n + 4) b.put(k, 0)
    }

    companion object {
        /** `RawImageDigest` and `NewRawImageDigest`. A stale digest makes DNG Converter print `Failed to convert`. */
        val DIGEST_TAGS = setOf(50972, 51111)

        private const val TYPE_SHORT = 3
        private const val TYPE_LONG = 4
        private const val TYPE_RATIONAL = 5

        /** Reads and checks [file]. Throws [MosaicRefused] for what cannot be shrunk and [IOException] for read errors. */
        fun open(file: Path): MosaicDng {
            val size = Files.size(file)
            if (size > Int.MAX_VALUE - 16) throw MosaicRefused("The file is too large")
            return parse(Files.readAllBytes(file))
        }

        /** Like [open], for a file already in memory. */
        fun parse(bytes: ByteArray): MosaicDng {
            try {
                return parseChecked(bytes)
            } catch (e: IndexOutOfBoundsException) {
                throw MosaicRefused("The file ends too early or points outside itself", damaged = true)
            } catch (e: java.nio.BufferUnderflowException) {
                throw MosaicRefused("The file ends too early or points outside itself", damaged = true)
            }
        }

        /** Header facts of a file that was written by [shrink]; the same checks as [open], without the pixels. */
        fun inspect(file: Path): MosaicInfo = open(file).info

        private fun parseChecked(bytes: ByteArray): MosaicDng {
            if (bytes.size < 16) throw MosaicRefused("The file is too small", damaged = true)
            val little = when {
                bytes[0] == 'I'.code.toByte() && bytes[1] == 'I'.code.toByte() -> true
                bytes[0] == 'M'.code.toByte() && bytes[1] == 'M'.code.toByte() -> false
                else -> throw MosaicRefused("Not a TIFF file")
            }
            val buf = ByteBuffer.wrap(bytes).order(if (little) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN)
            when (buf.getShort(2).toInt() and 0xFFFF) {
                42 -> Unit
                43 -> throw MosaicRefused("BigTIFF is not supported")
                else -> throw MosaicRefused("Not a classic TIFF file")
            }
            val first = directoryAt(buf, buf.getInt(4).toLong() and 0xFFFFFFFFL)
            val subs = first.entries[330] ?: throw MosaicRefused("The file has no SubIFDs")
            val offsets = (0 until subs.count).map { value(buf, subs, it).toLong() and 0xFFFFFFFFL }
            var chosen: Directory? = null
            for (o in offsets) {
                val d = directoryAt(buf, o)
                val photometric = d.entries[262]?.let { value(buf, it, 0) }
                if (photometric == 32803) { chosen = d; break }
            }
            val raw = chosen ?: throw MosaicRefused("No mosaic image (photometric 32803) in the file")
            fun need(tag: Int) = raw.entries[tag] ?: throw MosaicRefused("The mosaic has no tag $tag")
            if (raw.entries.containsKey(322) || raw.entries.containsKey(324)) throw MosaicRefused("Tiled images are not supported")
            if (value(buf, need(259), 0) != 1) throw MosaicRefused("The mosaic is compressed")
            if (need(277).let { it.count != 1 || value(buf, it, 0) != 1 }) throw MosaicRefused("The mosaic has more than one sample per pixel")
            if (need(258).let { it.count != 1 || value(buf, it, 0) != 16 }) throw MosaicRefused("The mosaic is not 16-bit")
            val dim = need(33421)
            if (dim.count != 2 || value(buf, dim, 0) != 2 || value(buf, dim, 1) != 2) throw MosaicRefused("The pattern is not 2x2 (X-Trans?)")
            val cfa = need(33422)
            if (cfa.count != 4) throw MosaicRefused("The pattern is not 2x2")
            val pattern = (0 until 4).map { buf.get(dataAt(buf, cfa) + it).toInt() and 0xFF }
            val width = value(buf, need(256), 0)
            val height = value(buf, need(257), 0)
            if (width < 2 || height < 2) throw MosaicRefused("The mosaic has no size")
            val offsetsEntry = need(273)
            val countsEntry = need(279)
            if (offsetsEntry.count != 1 || countsEntry.count != 1) throw MosaicRefused("The mosaic has more than one strip")
            val rows = value(buf, need(278), 0)
            if (rows != height) throw MosaicRefused("The mosaic has more than one strip")
            val stripOffset = value(buf, offsetsEntry, 0).toLong() and 0xFFFFFFFFL
            val stripBytes = value(buf, countsEntry, 0).toLong() and 0xFFFFFFFFL
            if (stripBytes != width.toLong() * height * 2) throw MosaicRefused("The strip does not match the image size", damaged = true)
            val end = stripOffset + stripBytes
            if (end > bytes.size) throw MosaicRefused("The file is cut off inside the pixels", damaged = true)
            // The new file ends where the new strip ends, so nothing may follow the old one.
            if (end != bytes.size.toLong()) throw MosaicRefused("Data follows the pixels")
            fun pair(tag: Int): Pair<Int, Int>? = raw.entries[tag]?.let {
                if (it.count != 2) throw MosaicRefused("Tag $tag does not have two values")
                value(buf, it, 0) to value(buf, it, 1)
            }
            val area = raw.entries[50829]?.let { e ->
                if (e.count != 4) throw MosaicRefused("ActiveArea does not have four values")
                (0 until 4).map { value(buf, e, it) }
            }
            if (area != null && (area[0] < 0 || area[1] < 0 || area[2] > height || area[3] > width || area[0] >= area[2] || area[1] >= area[3])) {
                throw MosaicRefused("The active area lies outside the image", damaged = true)
            }
            val info = MosaicInfo(
                width, height, stripOffset, stripBytes, bytes.size.toLong(), little, pattern,
                pair(50719), pair(50720), area, first.entries.keys.any { it in DIGEST_TAGS },
            )
            return MosaicDng(bytes, buf, first.offset, raw, info)
        }

        private fun directoryAt(buf: ByteBuffer, offset: Long): Directory {
            if (offset < 8 || offset + 2 > buf.limit()) throw MosaicRefused("A directory lies outside the file", damaged = true)
            val at = offset.toInt()
            val n = buf.getShort(at).toInt() and 0xFFFF
            if (at + 2 + 12L * n + 4 > buf.limit()) throw MosaicRefused("A directory lies outside the file", damaged = true)
            val entries = LinkedHashMap<Int, Entry>()
            for (i in 0 until n) {
                val e = at + 2 + 12 * i
                val count = buf.getInt(e + 4)
                if (count < 0) throw MosaicRefused("A tag has a huge count", damaged = true)
                val tag = buf.getShort(e).toInt() and 0xFFFF
                entries[tag] = Entry(tag, buf.getShort(e + 2).toInt() and 0xFFFF, count, e)
            }
            return Directory(at, entries)
        }

        private fun elementSize(type: Int) = when (type) {
            TYPE_SHORT -> 2
            TYPE_LONG -> 4
            TYPE_RATIONAL -> 8
            1, 2, 6, 7 -> 1
            else -> 8
        }

        /** Where the values of [e] start: inside the entry when they fit in four bytes, else where it points. */
        private fun dataAt(buf: ByteBuffer, e: Entry): Int {
            val total = elementSize(e.type).toLong() * e.count
            val at = if (total <= 4) (e.at + 8).toLong() else buf.getInt(e.at + 8).toLong() and 0xFFFFFFFFL
            if (at + total > buf.limit()) throw MosaicRefused("The values of tag ${e.tag} lie outside the file", damaged = true)
            return at.toInt()
        }

        /** Value [i] of a SHORT, LONG or whole-number RATIONAL entry. */
        private fun value(buf: ByteBuffer, e: Entry, i: Int): Int {
            if (i >= e.count) throw MosaicRefused("Tag ${e.tag} has too few values")
            val base = dataAt(buf, e)
            return when (e.type) {
                TYPE_SHORT -> buf.getShort(base + 2 * i).toInt() and 0xFFFF
                TYPE_LONG -> buf.getInt(base + 4 * i)
                TYPE_RATIONAL -> {
                    val num = buf.getInt(base + 8 * i)
                    val den = buf.getInt(base + 8 * i + 4)
                    if (den == 0 || num % den != 0) throw MosaicRefused("Tag ${e.tag} is not a whole number")
                    num / den
                }
                else -> throw MosaicRefused("Tag ${e.tag} has an unexpected type ${e.type}")
            }
        }

        private fun writeValue(buf: ByteBuffer, e: Entry, i: Int, v: Int) {
            val base = dataAt(buf, e)
            when (e.type) {
                TYPE_SHORT -> {
                    if (v !in 0..0xFFFF) throw MosaicRefused("Value $v does not fit tag ${e.tag}")
                    buf.putShort(base + 2 * i, v.toShort())
                }
                TYPE_LONG -> buf.putInt(base + 4 * i, v)
                TYPE_RATIONAL -> { buf.putInt(base + 8 * i, v); buf.putInt(base + 8 * i + 4, 1) }
                else -> throw MosaicRefused("Tag ${e.tag} has an unexpected type ${e.type}")
            }
        }

        private fun ceilDiv(a: Int, b: Int) = (a + b - 1) / b
        private fun roundUpEven(a: Int) = (a + 1) / 2 * 2
    }
}
