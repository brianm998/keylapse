package io.github.brianm998.keylapse.render.proxy

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import kotlin.system.exitProcess

/**
 * Small mosaic DNGs made in the test, laid out like the converter's own: a first directory with `SubIFDs` and the
 * two digests, the full-size image in the sub-directory, and its single uncompressed strip at the end of the file.
 */
class TestMosaic(
    val width: Int = 64,
    val height: Int = 48,
    val little: Boolean = true,
    val pattern: List<Int> = listOf(0, 1, 1, 2),
    val photometric: Int = 32803,
    val dimension: Pair<Int, Int> = 2 to 2,
    val compression: Int = 1,
    val tiled: Boolean = false,
    val activeArea: List<Int>? = null,
    val cropOrigin: Pair<Int, Int>? = null,
    val cropSize: Pair<Int, Int>? = null,
    val digests: Boolean = true,
    val orientation: Int? = null,
    /** The extra bytes after the strip, if any. */
    val trailer: Int = 0,
    val sample: (Int, Int) -> Int = ::defaultSample,
) {
    private class Tag(val tag: Int, val type: Int, val count: Int, val value: ByteArray)

    val order: ByteOrder = if (little) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN

    private fun num(type: Int, vararg v: Int): ByteArray {
        val size = when (type) { 3 -> 2; 4 -> 4; else -> 1 }
        val b = ByteBuffer.allocate(size * v.size).order(order)
        for (x in v) when (type) { 3 -> b.putShort(x.toShort()); 4 -> b.putInt(x); else -> b.put(x.toByte()) }
        return b.array()
    }

    fun bytes(): ByteArray {
        val strip = ByteBuffer.allocate(width * height * 2).order(order)
        for (y in 0 until height) for (x in 0 until width) strip.putShort(sample(x, y).toShort())
        val sub = ArrayList<Tag>()
        sub += Tag(254, 4, 1, num(4, 0))
        sub += Tag(256, 4, 1, num(4, width))
        sub += Tag(257, 4, 1, num(4, height))
        sub += Tag(258, 3, 1, num(3, 16))
        sub += Tag(259, 3, 1, num(3, compression))
        sub += Tag(262, 3, 1, num(3, photometric))
        sub += Tag(273, 4, 1, num(4, 0)) // patched below
        sub += Tag(277, 3, 1, num(3, 1))
        sub += Tag(278, 4, 1, num(4, height))
        sub += Tag(279, 4, 1, num(4, width * height * 2))
        if (tiled) sub += Tag(322, 4, 1, num(4, 16))
        sub += Tag(33421, 3, 2, num(3, dimension.first, dimension.second))
        val cells = dimension.first * dimension.second
        sub += Tag(33422, 1, cells, ByteArray(cells) { (pattern.getOrElse(it) { 0 }).toByte() })
        cropOrigin?.let { sub += Tag(50719, 3, 2, num(3, it.first, it.second)) }
        cropSize?.let { sub += Tag(50720, 4, 2, num(4, it.first, it.second)) }
        activeArea?.let { sub += Tag(50829, 4, 4, num(4, *it.toIntArray())) }
        sub.sortBy { it.tag }
        val first = ArrayList<Tag>()
        orientation?.let { first += Tag(274, 3, 1, num(3, it)) }
        first += Tag(330, 4, 1, num(4, 0)) // patched below
        if (digests) {
            first += Tag(50972, 1, 16, ByteArray(16) { 7 })
            first += Tag(51111, 1, 16, ByteArray(16) { 9 })
        }
        val firstAt = 8
        val firstSize = 2 + 12 * first.size + 4
        val subAt = firstAt + firstSize
        val subSize = 2 + 12 * sub.size + 4
        var data = subAt + subSize
        val dataOf = HashMap<Tag, Int>()
        for (t in first + sub) if (t.value.size > 4) { dataOf[t] = data; data += t.value.size }
        val stripAt = data
        val out = ByteBuffer.allocate(stripAt + strip.capacity() + trailer).order(order)
        out.put(if (little) "II".toByteArray() else "MM".toByteArray())
        out.putShort(42)
        out.putInt(firstAt)
        fun write(tags: List<Tag>) {
            out.putShort(tags.size.toShort())
            for (t in tags) {
                out.putShort(t.tag.toShort()); out.putShort(t.type.toShort()); out.putInt(t.count)
                when {
                    t.tag == 330 -> out.putInt(subAt)
                    t.tag == 273 -> out.putInt(stripAt)
                    t.value.size <= 4 -> { out.put(t.value); repeat(4 - t.value.size) { out.put(0) } }
                    else -> out.putInt(dataOf.getValue(t))
                }
            }
            out.putInt(0)
        }
        write(first)
        write(sub)
        for (t in first + sub) if (t.value.size > 4) { out.position(dataOf.getValue(t)); out.put(t.value) }
        out.position(stripAt)
        out.put(strip.array())
        return out.array()
    }

    fun write(file: Path): Path { Files.write(file, bytes()); return file }

    companion object {
        /** Spread over the whole 16-bit range, so a signed read or a lost high bit shows. */
        fun defaultSample(x: Int, y: Int): Int = (x * 977 + y * 1511 + (x * y) % 251 * 131 + 40000 * ((x / 2 + y / 3) % 2)) and 0xFFFF

        /** Reads sample (x, y) of a file made by [TestMosaic] or by the shrinker, independently of [MosaicDng]. */
        fun readSamples(bytes: ByteArray, width: Int, height: Int, stripOffset: Int): (Int, Int) -> Int {
            val order = if (bytes[0] == 'I'.code.toByte()) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN
            val b = ByteBuffer.wrap(bytes).order(order)
            return { x, y -> require(x in 0 until width && y in 0 until height); b.getShort(stripOffset + (y * width + x) * 2).toInt() and 0xFFFF }
        }

        /** The mean of the same-colour samples of each block, worked out plane by plane: the rounded mean of f x f values. */
        fun expected(source: (Int, Int) -> Int, width: Int, height: Int, f: Int): Triple<Int, Int, (Int, Int) -> Int> {
            val ow = width / (2 * f) * 2
            val oh = height / (2 * f) * 2
            return Triple(ow, oh) { x, y ->
                val cx = x % 2
                val cy = y % 2
                var sum = 0L
                for (j in 0 until f) for (i in 0 until f) sum += source(2 * (x / 2 * f + i) + cx, 2 * (y / 2 * f + j) + cy)
                ((sum + f * f / 2) / (f * f)).toInt()
            }
        }
    }
}

/**
 * Stand-in for Adobe DNG Converter, run on the test JVM. The first argument is a log file; the rest are the converter's:
 * `-mp -u -p0 -d <folder> <raw>...`. Each raw holds a mode and a number, e.g. `ok 3`. The number is written to the log in
 * the order the files are seen. Modes: `ok`, `fail` (error line, exit 0, no file), `missing` (nothing at all, exit 0),
 * `hang` (never ends the first time, works the second), `hangalways`, `xtrans` (a mosaic that cannot be shrunk),
 * `refuse` (the whole run stops before converting anything), `truncated` (a DNG cut off inside its pixels).
 */
object FakeMosaicConverter {
    @JvmStatic
    fun main(args: Array<String>) {
        val log = Path.of(args[0])
        check(args.slice(1..3) == listOf("-mp", "-u", "-p0")) { "unexpected flags: ${args.toList()}" }
        check(args[4] == "-d")
        val out = Path.of(args[5])
        Files.createDirectories(out)
        val raws = args.drop(6).map { Path.of(it) }
        println("GPU3 disabled via cr_config")
        raws.firstOrNull { Files.readString(it).startsWith("refuse") }?.let {
            println("*** Error: Not a supported source file: \"${it.toString().replace('\\', '/')}\" ***")
            exitProcess(1)
        }
        for (raw in raws) {
            val text = Files.readString(raw).trim()
            val mode = text.substringBefore(' ')
            val seed = text.substringAfter(' ', "0").toIntOrNull() ?: 0
            val marker = log.resolveSibling(log.fileName.toString() + "." + text.replace(' ', '-') + ".seen")
            val second = Files.exists(marker)
            Files.writeString(marker, "x")
            // The marker comes first: a test that sees the log line may end this process at once.
            synchronized(this) { Files.writeString(log, "$text\n", java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND) }
            val dng = out.resolve(raw.fileName.toString().substringBeforeLast('.') + ".dng")
            when {
                mode == "fail" -> println("*** Error: Failed to convert '${raw.fileName}' ***")
                mode == "missing" -> Unit
                mode == "hangalways" || (mode == "hang" && !second) -> Thread.sleep(600_000)
                mode == "xtrans" -> TestMosaic(dimension = 6 to 6, pattern = List(36) { it % 3 }).write(dng)
                mode == "truncated" -> Files.write(dng, TestMosaic().bytes().copyOf(1000))
                else -> {
                    TestMosaic(
                        width = 96, height = 64, activeArea = listOf(0, 0, 64, 96), cropOrigin = 0 to 0, cropSize = 96 to 64,
                        sample = { x, y -> TestMosaic.defaultSample(x + seed, y) },
                    ).write(dng)
                    println("Converted ${raw.fileName}")
                }
            }
        }
    }
}
