package io.github.brianm998.keylapse.app.whitebalance

import io.github.brianm998.keylapse.core.whitebalance.CameraColour
import io.github.brianm998.keylapse.metadata.CameraColourReading
import io.github.brianm998.keylapse.metadata.CameraColourSource
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

class SequenceCameraColourTest {
    private val colour = CameraColour.of(null, listOf(0.64, -0.17, -0.04, -0.46, 1.23, 0.26, -0.07, 0.15, 0.66))

    private class Reader(var answer: CameraColourReading) : CameraColourSource {
        val reads = ArrayList<Path>()
        override suspend fun read(dng: Path): CameraColourReading { reads.add(dng); return answer }
    }

    private class Proxies(val have: Map<Path, Path>) : ProxyLookup {
        var open = 0
        var acquired = 0
        override fun acquire(source: Path): ProxyFile? {
            val p = have[source] ?: return null
            acquired++; open++
            return object : ProxyFile {
                override val path = p
                override fun close() { open-- }
            }
        }
    }

    private fun folder(vararg names: String): Pair<Path, List<Path>> {
        val dir = Files.createTempDirectory("kl-colour")
        return dir to names.map { dir.resolve(it).also { f -> Files.write(f, byteArrayOf(1, 2, 3)) } }
    }

    private fun listing(dir: Path) = Files.list(dir).use { s -> s.map { it.fileName.toString() + ":" + Files.size(it) }.sorted().toList() }

    @Test
    fun `proxy found, read under the lease, source unchanged`() = runBlocking {
        val (dir, src) = folder("a.ARW", "b.ARW")
        val before = listing(dir)
        val proxy = Path.of("proxy-b.dng")
        val proxies = Proxies(mapOf(src[1] to proxy))
        val reader = object : CameraColourSource {
            override suspend fun read(dng: Path): CameraColourReading {
                assertEquals(1, proxies.open, "lease held during the read")
                assertEquals(proxy, dng)
                return CameraColourReading.found(colour)
            }
        }
        assertFalse(SequenceCameraColour(src, proxies, reader) { }.get().typical)
        assertEquals(0, proxies.open)
        assertEquals(before, listing(dir))
    }

    @Test
    fun `no proxy gives null and is not remembered`() = runBlocking {
        val (dir, src) = folder("a.ARW")
        val before = listing(dir)
        val reader = Reader(CameraColourReading.found(colour))
        val lookup = SequenceCameraColour(src, ProxyLookup.NONE, reader) { }
        assertTrue(lookup.get().typical)
        assertEquals(0, reader.reads.size)
        val later = SequenceCameraColour(src, Proxies(mapOf(src[0] to Path.of("p.dng"))), reader) { }
        assertFalse(later.get().typical)
        assertEquals(before, listing(dir))
    }

    @Test
    fun `no proxy gives the typical camera, good data gives the camera's own`() = runBlocking {
        val (_, src) = folder("a.ARW")
        val none = SequenceCameraColour(src, ProxyLookup.NONE, Reader(CameraColourReading.found(colour))) { }.get()
        assertTrue(none.typical)
        assertSame(CameraColour.TYPICAL, none.colour)
        val own = SequenceCameraColour(src, Proxies(mapOf(src[0] to Path.of("p.dng"))), Reader(CameraColourReading.found(colour))) { }.get()
        assertFalse(own.typical)
        assertSame(colour, own.colour)
    }

    @Test
    fun `a missing proxy made later is found by the same lookup`() = runBlocking {
        val (_, src) = folder("a.ARW")
        val have = HashMap<Path, Path>()
        val lookup = SequenceCameraColour(src, { s -> have[s]?.let { p -> object : ProxyFile { override val path = p; override fun close() {} } } }, Reader(CameraColourReading.found(colour))) { }
        assertTrue(lookup.get().typical)
        have[src[0]] = Path.of("p.dng")
        assertFalse(lookup.get().typical)
    }

    @Test
    fun `a DNG source is read itself`() = runBlocking {
        val (dir, src) = folder("a.dng")
        val before = listing(dir)
        val reader = Reader(CameraColourReading.found(colour))
        assertFalse(SequenceCameraColour(src, ProxyLookup.NONE, reader) { }.get().typical)
        assertEquals(src, reader.reads)
        assertEquals(before, listing(dir))
    }

    @Test
    fun `a failed read gives null and is retried`() = runBlocking {
        val (_, src) = folder("a.dng")
        val logged = ArrayList<String>()
        val reader = Reader(CameraColourReading.none("no D65"))
        val lookup = SequenceCameraColour(src, ProxyLookup.NONE, reader) { logged += it }
        assertTrue(lookup.get().typical)
        assertTrue(logged.single().contains("no D65"))
        reader.answer = CameraColourReading.found(colour)
        assertFalse(lookup.get().typical)
        assertEquals(2, reader.reads.size)
    }

    @Test
    fun `a throwing reader gives null`() = runBlocking {
        val (_, src) = folder("a.dng")
        val reader = CameraColourSource { throw java.io.IOException("boom") }
        assertTrue(SequenceCameraColour(src, ProxyLookup.NONE, reader) { }.get().typical)
    }

    @Test
    fun `one read per sequence after a success, again after close`() = runBlocking {
        val (_, src) = folder("a.dng")
        val reader = Reader(CameraColourReading.found(colour))
        val lookup = SequenceCameraColour(src, ProxyLookup.NONE, reader) { }
        repeat(3) { assertFalse(lookup.get().typical) }
        assertEquals(1, reader.reads.size)
        lookup.close()
        assertFalse(lookup.get().typical)
        assertEquals(2, reader.reads.size)
    }
}
