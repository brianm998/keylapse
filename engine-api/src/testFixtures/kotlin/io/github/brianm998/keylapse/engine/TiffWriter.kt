package io.github.brianm998.keylapse.engine

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path

/** Writes small uncompressed chunky TIFFs from 16-bit samples, for tests. No 8-bit image classes. */
object TiffWriter {
    /** [samples] are 0..65535, row by row, [channels] per pixel. */
    fun write16(
        path: Path,
        width: Int,
        height: Int,
        channels: Int,
        samples: IntArray,
        bigEndian: Boolean = false,
        rowsPerStrip: Int = height,
    ) {
        require(samples.size == width * height * channels) { "sample count does not match the size" }
        val bo = if (bigEndian) ByteOrder.BIG_ENDIAN else ByteOrder.LITTLE_ENDIAN
        val rps = rowsPerStrip.coerceIn(1, height)
        val strips = (height + rps - 1) / rps
        val rowBytes = width * channels * 2

        // Layout: header, pixel data, strip tables, bits array, directory.
        val dataStart = 8
        val dataLen = height * rowBytes
        var tail = dataStart + dataLen
        val offTable = tail; tail += strips * 4
        val cntTable = tail; tail += strips * 4
        val bitsTable = tail; tail += channels * 2
        if (tail % 2 != 0) tail++
        val ifdPos = tail
        val tags = 9
        val total = ifdPos + 2 + tags * 12 + 4
        val b = ByteBuffer.allocate(total).order(bo)
        b.put(if (bigEndian) byteArrayOf('M'.code.toByte(), 'M'.code.toByte()) else byteArrayOf('I'.code.toByte(), 'I'.code.toByte()))
        b.putShort(42).putInt(ifdPos)
        for (s in samples) b.putShort(s.toShort())
        for (i in 0 until strips) b.putInt(dataStart + i * rps * rowBytes)
        for (i in 0 until strips) b.putInt(minOf(rps, height - i * rps) * rowBytes)
        repeat(channels) { b.putShort(16) }
        b.position(ifdPos)
        b.putShort(tags.toShort())
        fun entry(tag: Int, type: Int, count: Int, value: Int) {
            b.putShort(tag.toShort()).putShort(type.toShort()).putInt(count)
            if (type == 3 && count == 1) b.putShort(value.toShort()).putShort(0) else b.putInt(value)
        }
        entry(256, 4, 1, width)
        entry(257, 4, 1, height)
        entry(258, 3, channels, if (channels == 1) 16 else bitsTable)
        entry(259, 3, 1, 1)
        entry(262, 3, 1, if (channels >= 3) 2 else 1)
        entry(273, 4, strips, if (strips == 1) dataStart else offTable)
        entry(277, 3, 1, channels)
        entry(278, 4, 1, rps)
        entry(279, 4, strips, if (strips == 1) dataLen else cntTable)
        b.putInt(0)
        Files.write(path, b.array())
    }
}
