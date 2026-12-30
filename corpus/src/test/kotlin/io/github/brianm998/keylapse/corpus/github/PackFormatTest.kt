package io.github.brianm998.keylapse.corpus.github

import io.github.brianm998.keylapse.corpus.CorpusFrame
import java.nio.ByteBuffer
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PackFormatTest {
    private fun packOf(count: Int = 5) = Generated.sequence(Generated.tmp().resolve("src"), count).let { g ->
        val pack = Generated.tmp().resolve("p.klpk")
        PackFormat.write(pack, g.sequence.frames, g.files)
        Triple(g, pack, g.sequence.frames)
    }

    @Test
    fun roundTripExtractsOnlyTheWantedFrames() {
        val (g, pack, frames) = packOf()
        assertEquals(PackFormat.packSize(frames), Files.size(pack))
        assertTrue(PackFormat.verify(pack, frames))
        val target = Generated.tmp().resolve("out")
        val out = PackFormat.extract(pack, listOf(frames[1].name, frames[3].name), target)
        assertEquals(2, out.size)
        assertContentEquals(Files.readAllBytes(g.files[1]), Files.readAllBytes(out[0]))
        assertEquals(listOf(frames[1].name, frames[3].name), Files.list(target).use { s -> s.map { it.fileName.toString() }.sorted().toList() })
    }

    @Test
    fun namesOutsideTheIndexAndTraversalNamesAreRefused() {
        val (_, pack, frames) = packOf()
        val target = Generated.tmp().resolve("out")
        assertFailsWith<GithubRefused> { PackFormat.extract(pack, listOf("../evil"), target) }
        assertFailsWith<GithubRefused> { PackFormat.extract(pack, listOf("NOT_THERE.raw"), target) }
        assertFalse(Files.exists(target.resolveSibling("evil")))
        // a pack whose index names a path is refused when read
        val evil = listOf(CorpusFrame("../evil.raw", 3, "a".repeat(64)))
        val bad = Generated.tmp().resolve("bad.klpk")
        val index = PackFormat.indexBytes(PackFormat.entriesFor(evil))
        Files.write(bad, "KLPK".toByteArray() + ByteBuffer.allocate(8).putLong(index.size.toLong()).array() + index + byteArrayOf(1, 2, 3))
        assertFailsWith<GithubRefused> { PackFormat.read(bad) }
        assertFalse(PackFormat.isSafeName("a/b"))
        assertFalse(PackFormat.isSafeName(".."))
        assertFalse(PackFormat.isSafeName("c:x"))
        assertTrue(PackFormat.isSafeName(frames[0].name))
    }

    @Test
    fun tamperedOrTruncatedPacksAreRefused() {
        val (_, pack, frames) = packOf()
        val bytes = Files.readAllBytes(pack)
        val tampered = bytes.copyOf().also { it[it.size - 5] = (it[it.size - 5] + 1).toByte() }
        val p2 = Generated.tmp().resolve("t.klpk")
        Files.write(p2, tampered)
        assertFalse(PackFormat.verify(p2, frames))
        assertFailsWith<GithubRefused> { PackFormat.extract(p2, listOf(frames.last().name), Generated.tmp().resolve("o")) }
        Files.write(p2, bytes.copyOf(bytes.size - 10))
        assertFailsWith<GithubRefused> { PackFormat.read(p2) }
        Files.write(p2, bytes.copyOf().also { it[0] = 'X'.code.toByte() })
        assertFailsWith<GithubRefused> { PackFormat.read(p2) }
        Files.write(p2, bytes.copyOf(5))
        assertFailsWith<GithubRefused> { PackFormat.read(p2) }
    }

    @Test
    fun aLocalFrameThatChangedIsNeverPacked() {
        val g = Generated.sequence(Generated.tmp().resolve("src"), 3)
        Files.write(g.files[1], ByteArray(Files.size(g.files[1]).toInt()) { 9 })
        assertFailsWith<GithubRefused> { PackFormat.write(Generated.tmp().resolve("x.klpk"), g.sequence.frames, g.files) }
    }
}
