package io.github.brianm998.keylapse.render.preview

import io.github.brianm998.keylapse.core.SettingValue
import java.awt.image.BufferedImage
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import kotlin.test.*

class PreviewCacheTest {
    private val root = Files.createTempDirectory("preview cache ")
    private val dir = root.resolve("cache")
    private var now = 1_000L
    private var n = 0

    @AfterTest fun cleanup() { root.toFile().deleteRecursively() }

    private fun key(i: Int, ev: Double = 0.0, size: Int = 32) =
        PreviewKey("/p/IMG_$i.raw", 100, 5, "fake", "1.0", mapOf("exposure" to SettingValue.Numeric(ev)), size)

    private fun jpeg(): Path {
        val f = root.resolve("in-${n++}.jpg")
        ImageIO.write(BufferedImage(32, 24, BufferedImage.TYPE_INT_RGB), "jpg", f.toFile())
        return f
    }

    private val oneFile: Long by lazy { Files.size(jpeg()) }

    private fun cache(files: Int) = PreviewCache(dir, oneFile * files) { now++ }

    @Test fun `key changes with each part of it and is stable`() {
        val base = key(1)
        assertEquals(base.hash, key(1).hash)
        val others = listOf(
            key(2), key(1, ev = 0.5), key(1, size = 64), base.copy(sourceSize = 101), base.copy(sourceModifiedMillis = 6),
            base.copy(engineId = "other"), base.copy(engineVersion = "2.0"),
        )
        assertEquals(others.size, (others + base).map { it.hash }.toSet().size - 1)
    }

    @Test fun `keys for full, 4x and 8x differ and a full key hashes as before`() {
        val full = key(1)
        val quarter = full.copy(input = PreviewInput.Proxy(4))
        val eighth = full.copy(input = PreviewInput.Proxy(8))
        val newFormat = full.copy(input = PreviewInput.Proxy(8, formatVersion = 99))
        assertEquals(4, setOf(full, quarter, eighth, newFormat).map { it.hash }.toSet().size)
        // The text of a full raw's key has no input line, so cached previews made before proxies stay valid.
        assertFalse("input=" in full.canonical)
        assertTrue(full.canonical.startsWith("v1\nsource=/p/IMG_1.raw\nsize=100\nmodified=5\nengine=fake\nversion=1.0\npreview=32\nset 8:exposure=n"))
        assertTrue("input=proxy:8:format" in eighth.canonical)
    }

    @Test fun `a raised revision gives another key and revision 1 leaves the key as it was`() {
        val raised = key(1).copy(revision = 2)
        assertNotEquals(key(1).hash, raised.hash)
        assertFalse("revision" in key(1).canonical)
        assertTrue("\nrevision=2\n" in raised.canonical)
    }

    @Test fun `removes the least recently used first`() {
        val c = cache(3)
        for (i in 1..3) c.put(key(i), jpeg())
        assertNotNull(c.lookup(key(1))) // 1 is now newer than 2
        c.put(key(4), jpeg())
        assertNull(c.lookup(key(2)))
        assertNotNull(c.lookup(key(1)))
        assertNotNull(c.lookup(key(3)))
        assertNotNull(c.lookup(key(4)))
        assertTrue(c.sizeBytes <= oneFile * 3)
    }

    @Test fun `files in use are never removed`() {
        val c = cache(2)
        c.put(key(1), jpeg())
        val lease = assertNotNull(c.acquire(key(1)))
        for (i in 2..5) c.put(key(i), jpeg())
        assertTrue(Files.exists(lease.path))
        assertTrue(c.isInUse(key(1)))
        lease.close()
        assertFalse(c.isInUse(key(1)))
        assertTrue(c.sizeBytes <= oneFile * 2)
        // Once released it is an ordinary old entry again.
        c.put(key(6), jpeg())
        assertNull(c.lookup(key(1)))
    }

    @Test fun `survives a restart, keeping order, and drops leftovers`() {
        val c = cache(3)
        for (i in 1..3) c.put(key(i), jpeg())
        c.lookup(key(1))
        Files.writeString(dir.resolve("abc.tmp"), "half written")
        val again = cache(3)
        assertEquals(3, again.count)
        assertFalse(Files.exists(dir.resolve("abc.tmp")))
        again.put(key(4), jpeg())
        assertNull(again.lookup(key(2))) // oldest by last use
        assertNotNull(again.lookup(key(1)))
    }

    @Test fun `a missing or damaged entry is a miss and is cleaned up`() {
        val c = cache(5)
        val a = c.put(key(1), jpeg())
        val b = c.put(key(2), jpeg())
        val d = c.put(key(3), jpeg())
        Files.delete(a)
        Files.write(b, Files.readAllBytes(b).copyOf(10)) // truncated
        assertNull(c.lookup(key(1)))
        assertNull(c.lookup(key(2)))
        assertFalse(Files.exists(b))
        assertEquals(d, c.lookup(key(3)))
        assertEquals(1, c.count)
        // Damage found by a fresh start.
        Files.write(d, ByteArray(0))
        assertEquals(0, cache(5).count)
    }

    @Test fun `a file that is not a complete JPEG is refused`() {
        val c = cache(2)
        val bad = root.resolve("bad.jpg").also { Files.writeString(it, "not a picture") }
        assertFailsWith<java.io.IOException> { c.put(key(1), bad) }
        assertEquals(0, c.count)
        assertTrue(Files.list(dir).use { it.count() } == 0L)
    }

    @Test fun `lowering the limit removes files`() {
        val c = cache(4)
        for (i in 1..4) c.put(key(i), jpeg())
        c.maxBytes = oneFile * 2
        assertEquals(2, c.count)
        assertNotNull(c.lookup(key(4)))
    }
}
