package io.github.brianm998.keylapse.render.proxy

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ProxyStoreTest {
    private val root = Files.createTempDirectory("proxy store ")
    private val dir = root.resolve("proxies")
    private var now = 1_000L
    private var n = 0

    @AfterTest fun cleanup() { root.toFile().deleteRecursively() }

    private fun key(i: Int, factor: Int = 4, size: Long = 100, modified: Long = 5, converter: String = "19.1") =
        ProxyKey("/p/IMG_$i.ARW", size, modified, converter, factor)

    /** A small valid proxy file; the sample seed makes the files differ. */
    private fun proxy(): Path = TestMosaic(width = 32, height = 16, digests = false).write(root.resolve("built-${n++}.dng"))

    private val oneFile: Long by lazy { Files.size(proxy()) }

    private fun store(files: Int) = ProxyStore(dir, oneFile * files) { now++ }

    @Test fun `the key changes with each of its parts and is stable`() {
        val base = key(1)
        assertEquals(base.hash, key(1).hash)
        val others = listOf(
            key(2), key(1, factor = 8), key(1, size = 101), key(1, modified = 6), key(1, converter = "19.2"),
            base.copy(formatVersion = ProxyKey.FORMAT_VERSION + 1),
        )
        assertEquals(others.size, (others + base).map { it.hash }.toSet().size - 1)
    }

    @Test fun `a replaced source makes its proxy stale`() {
        val src = Files.writeString(root.resolve("a.ARW"), "one")
        val s = store(5)
        val before = ProxyKey.of(src, "19.1", 4)
        s.put(before, proxy())
        assertNotNull(s.lookup(before))
        Files.writeString(src, "two, longer")
        Files.setLastModifiedTime(src, java.nio.file.attribute.FileTime.fromMillis(123_000))
        val after = ProxyKey.of(src, "19.1", 4)
        assertNull(s.lookup(after))
        assertFalse(s.has(after))
        assertNull(s.lookup(ProxyKey.of(src, "20.0", 4)))
    }

    @Test fun `removes the least recently used first and keeps to the limit`() {
        val s = store(3)
        for (i in 1..3) s.put(key(i), proxy())
        assertNotNull(s.lookup(key(1)))
        s.put(key(4), proxy())
        assertNull(s.lookup(key(2)))
        assertNotNull(s.lookup(key(1)))
        assertNotNull(s.lookup(key(3)))
        assertNotNull(s.lookup(key(4)))
        assertTrue(s.sizeBytes <= oneFile * 3)
        assertEquals(3, s.count)
    }

    @Test fun `never removes a file in use, even over the limit`() {
        val s = store(1)
        s.put(key(1), proxy())
        val lease = assertNotNull(s.acquire(key(1)))
        assertTrue(s.isInUse(key(1)))
        for (i in 2..5) s.put(key(i), proxy())
        assertTrue(Files.exists(lease.path))
        assertNotNull(s.lookup(key(1)))
        assertTrue(s.sizeBytes <= oneFile * 2) // the limit, plus the file in use
        lease.close()
        assertFalse(s.isInUse(key(1)))
        assertTrue(s.sizeBytes <= oneFile)
        assertNull(s.lookup(key(1)))
    }

    @Test fun `lowering the limit removes files at once`() {
        val s = store(4)
        for (i in 1..4) s.put(key(i), proxy())
        s.maxBytes = oneFile * 2
        assertEquals(2, s.count)
        assertNotNull(s.lookup(key(4)))
    }

    @Test fun `the index is rebuilt from the files, leftovers go and a damaged file is missing`() {
        val first = store(10)
        for (i in 1..3) first.put(key(i), proxy())
        // Leftovers and damage while the app was not running.
        Files.writeString(dir.resolve("abc.99.tmp"), "half")
        Files.write(dir.resolve("${key(2).hash}.dng"), ByteArray(10))
        Files.write(dir.resolve("${key(9).hash}.dng"), ByteArray(0))
        val again = store(10)
        assertFalse(Files.exists(dir.resolve("abc.99.tmp")))
        assertEquals(2, again.count)
        assertNull(again.lookup(key(2)))
        assertNotNull(again.lookup(key(1)))
        assertNotNull(again.lookup(key(3)))
    }

    @Test fun `a file damaged after the start is treated as missing`() {
        val s = store(10)
        val path = s.put(key(1), proxy())
        Files.write(path, Files.readAllBytes(path).copyOf(50))
        assertNull(s.lookup(key(1)))
        assertFalse(s.has(key(1)))
        assertFalse(Files.exists(path))
    }

    @Test fun `put refuses anything that is not a complete proxy and leaves nothing behind`() {
        val s = store(10)
        val bad = Files.write(root.resolve("bad.dng"), ByteArray(100))
        assertFailsWith<java.io.IOException> { s.put(key(1), bad) }
        assertEquals(0, s.count)
        assertEquals(emptyList(), Files.list(dir).use { it.toList() })
        // A proxy that still carries a digest is not a proxy either.
        val digest = TestMosaic(width = 32, height = 16, digests = true).write(root.resolve("digest.dng"))
        assertFailsWith<java.io.IOException> { s.put(key(1), digest) }
    }

    @Test fun `the least recently used order survives a restart through modified times`() {
        val s = store(3)
        for (i in 1..3) s.put(key(i), proxy())
        assertNotNull(s.lookup(key(1)))
        val again = ProxyStore(dir, oneFile * 3) { now++ }
        again.put(key(4), proxy())
        assertNull(again.lookup(key(2)))
        assertNotNull(again.lookup(key(1)))
    }
}
