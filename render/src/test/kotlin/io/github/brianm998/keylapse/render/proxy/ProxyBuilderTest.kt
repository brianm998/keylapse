package io.github.brianm998.keylapse.render.proxy

import io.github.brianm998.keylapse.platform.CloneMethod
import io.github.brianm998.keylapse.platform.FileCloner
import io.github.brianm998.keylapse.platform.Platform
import io.github.brianm998.keylapse.render.DiskSpace
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Tag
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.FileTime
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

class ProxyBuilderTest {
    private val root = Files.createTempDirectory("proxy builder ")
    private val source = Files.createDirectory(root.resolve("original photos"))
    private val log = root.resolve("converter.log")
    private val scratch = root.resolve("work/proxies/scratch")
    private val storeDir = root.resolve("work/proxies")
    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private val java = ProcessHandle.current().info().command().orElseThrow()
    private val classpath = System.getProperty("keylapse.test.classpath")

    private val copier = object : FileCloner {
        override fun clone(source: Path, target: Path): CloneMethod {
            Files.copy(source, target, StandardCopyOption.COPY_ATTRIBUTES)
            return CloneMethod.COPIED
        }
    }

    @AfterTest fun cleanup() {
        // Stop every builder and wait for it, so no converter process or scratch file still holds the
        // temp root (Windows refuses to delete open files); then retry the delete a few times.
        runBlocking { builders.forEach { it.close(); it.join() } }
        scope.cancel()
        repeat(20) {
            if (root.toFile().deleteRecursively() || !Files.exists(root)) return
            Thread.sleep(100)
        }
    }

    private val builders = mutableListOf<ProxyBuilder>()

    private val fakeConverter get() = ProxyConverter(listOf(java, "-cp", classpath, FakeMosaicConverter::class.java.name, log.toString()), "19.1", copier)

    private fun frames(vararg modes: String): List<Path> = modes.mapIndexed { i, mode -> raw(i + 1, mode) }

    private fun raw(number: Int, mode: String): Path = Files.writeString(source.resolve("IMG_%03d.ARW".format(number)), "$mode $number")

    private fun store(limit: Long = 1L shl 30) = ProxyStore(storeDir, limit)

    private fun builder(
        store: ProxyStore,
        converter: ProxyConverter? = fakeConverter,
        stall: kotlin.time.Duration = 3.seconds,
        disk: DiskSpace = DiskSpace { Long.MAX_VALUE },
        chunk: Int = 12,
        userChunk: Int = 4,
    ) = ProxyBuilder(scope, converter, store, scratch, disk = disk, chunkSize = chunk, userChunkSize = userChunk, stallTimeout = stall)
        .also { builders += it }

    private fun calls(): List<String> = if (Files.exists(log)) Files.readAllLines(log).filter { it.isNotBlank() } else emptyList()

    private fun both(store: ProxyStore, path: Path, version: String = "19.1") =
        listOf(4, 8).all { store.has(ProxyKey.of(path, version, it)) }

    private fun until(what: String, seconds: Long = 60, check: () -> Boolean) = runBlocking {
        try {
            withTimeout(seconds * 1000) { while (!check()) delay(20) }
        } catch (e: TimeoutCancellationException) {
            fail("timed out waiting for $what")
        }
    }

    private fun listing(dir: Path): List<String> = Files.walk(dir).use { s ->
        s.sorted().map { "$it ${if (Files.isRegularFile(it)) Files.size(it) else -1} ${Files.getLastModifiedTime(it).toMillis()}" }.toList()
    }

    /** All [total] frames are either ready or failed, and nothing is running. */
    private fun settled(b: ProxyBuilder, total: Int) = until("the builder to go idle") {
        !b.status.value.building && b.status.value.let { it.total == total && it.ready + it.failed == total }
    }

    @Test fun `builds both proxies of every frame, checks them, and leaves the source folder and scratch alone`() {
        val paths = frames("ok", "ok", "ok")
        val after = listing(source)
        val s = store()
        val b = builder(s)
        b.setFrames(paths)
        settled(b, 3)
        assertEquals(3, b.status.value.ready)
        assertEquals(0, b.status.value.failed)
        for (p in paths) {
            assertTrue(both(s, p), "$p")
            for (f in listOf(4, 8)) {
                val info = MosaicDng.inspect(assertNotNull(s.lookup(ProxyKey.of(p, "19.1", f))))
                assertEquals(96 / (2 * f) * 2, info.width)
                assertEquals(64 / (2 * f) * 2, info.height)
                assertFalse(info.hasDigests)
            }
        }
        // The converter got frames in chunks and the large DNGs and raw clones are gone.
        assertEquals(3, calls().size)
        until("scratch to be empty") { !Files.exists(scratch.resolve("run")) }
        assertEquals(after, listing(source))
        b.close()
        until("scratch to be removed") { !Files.exists(scratch) }
    }

    @Test fun `a reported failure with exit code 0, a missing output and a stall each affect only their own frames`() {
        val paths = frames("ok", "fail", "missing", "hangalways", "ok")
        val s = store()
        val b = builder(s, stall = 2.seconds)
        b.setFrames(paths)
        settled(b, 5)
        assertTrue(both(s, paths[0]))
        assertTrue(both(s, paths[4]))
        for (i in 1..3) assertFalse(listOf(4, 8).any { s.has(ProxyKey.of(paths[i], "19.1", it)) }, "frame ${i + 1}")
        assertEquals(2, b.status.value.ready)
        assertEquals(3, b.status.value.failed)
        val why = b.frameFailures.value
        assertTrue("Failed to convert" in why.getValue(2), why.toString())
        assertTrue("No DNG" in why.getValue(3), why.toString())
        assertTrue("No DNG" in why.getValue(4), why.toString())
        assertNull(b.status.value.reason)
    }

    @Test fun `a refused source does not stop the others`() {
        val paths = frames("ok", "refuse", "ok")
        val s = store()
        val b = builder(s)
        b.setFrames(paths)
        settled(b, 3)
        assertTrue(both(s, paths[0]))
        assertTrue(both(s, paths[2]))
        assertEquals(1, b.status.value.failed)
    }

    @Test fun `a failed frame is not tried again until its source changes`() {
        val paths = frames("ok", "fail")
        val s = store()
        val b = builder(s)
        b.setFrames(paths)
        settled(b, 2)
        val count = calls().size
        b.setView(2, setOf(2))
        b.setView(1, emptySet())
        runBlocking { delay(1500) }
        assertEquals(count, calls().size)
        raw(2, "ok")
        Files.setLastModifiedTime(paths[1], FileTime.fromMillis(Files.getLastModifiedTime(paths[1]).toMillis() + 5_000))
        b.setView(2, emptySet())
        until("the replaced frame to be built") { both(s, paths[1]) }
        settled(b, 2)
        assertEquals(0, b.status.value.failed)
    }

    @Test fun `replacing a built source builds it again`() {
        val paths = frames("ok")
        val s = store()
        val b = builder(s)
        b.setFrames(paths)
        settled(b, 1)
        val old = ProxyKey.of(paths[0], "19.1", 4)
        assertTrue(s.has(old))
        Files.writeString(paths[0], "ok 1 replaced")
        Files.setLastModifiedTime(paths[0], FileTime.fromMillis(Files.getLastModifiedTime(paths[0]).toMillis() + 7_000))
        b.setView(1, emptySet())
        until("the new proxy") { both(s, paths[0]) }
        assertEquals(2, calls().size)
        assertTrue(ProxyKey.of(paths[0], "19.1", 4) != old)
    }

    @Test fun `the current frame is built first, then the visible ones, then the rest by distance`() {
        val s = store()
        val b = builder(s, userChunk = 4, chunk = 12)
        // The view is known before the frames, so the first look at the frames already sees it.
        b.setView(5, setOf(6, 7))
        b.setFrames(frames("ok", "ok", "ok", "ok", "ok", "ok", "ok", "ok"))
        settled(b, 8)
        assertEquals(listOf(5, 6, 7, 4, 3, 2, 8, 1), calls().map { it.substringAfter(' ').toInt() })
    }

    @Test fun `playback and export pause the work and the run in progress is ended`() {
        for (reason in listOf(ProxyPause.PLAYBACK, ProxyPause.EXPORT, ProxyPause.RENDER)) {
            Files.deleteIfExists(log)
            Files.createDirectories(storeDir)
            Files.walk(storeDir).use { s -> s.filter { it.toString().endsWith(".dng") }.forEach { Files.deleteIfExists(it) } }
            val s = store()
            val b = builder(s, stall = 60.seconds)
            b.setPaused(reason, true)
            val paths = frames("ok", "ok")
            b.setFrames(paths)
            runBlocking { delay(1500) }
            assertEquals(emptyList(), calls(), "nothing runs while $reason holds it back")
            assertEquals(0, s.count)
            b.setPaused(reason, false)
            settled(b, 2)
            assertTrue(paths.all { both(s, it) }, "$reason: done after the pause")
            b.close()
            runBlocking { b.join() }
        }
    }

    @Test fun `a pause during a converter run ends it, and the frame is done after the pause`() {
        val paths = frames("hang")
        val s = store()
        val b = builder(s, stall = 60.seconds)
        b.setFrames(paths)
        until("the converter to start") { calls().isNotEmpty() }
        val started = System.nanoTime()
        b.setPaused(ProxyPause.EXPORT, true)
        until("the builder to stop") { !b.status.value.building }
        assertTrue((System.nanoTime() - started) / 1e9 < 30, "the pause ended the converter, it did not wait for the stall")
        assertEquals(0, b.status.value.failed)
        assertEquals(0, s.count)
        b.setPaused(ProxyPause.EXPORT, false)
        until("the frame to be built after the pause (${calls()} ${b.status.value} ${b.frameFailures.value})", 30) { both(s, paths[0]) }
    }

    @Test fun `without a converter nothing is built, nothing is created and the reason is kept`() {
        val paths = frames("ok", "ok")
        val before = listing(source)
        val s = store()
        val b = ProxyBuilder(scope, null, s, scratch, unavailable = "no converter here")
        b.setFrames(paths)
        b.setView(1, setOf(1))
        runBlocking { b.join() }
        assertEquals("no converter here", b.status.value.reason)
        assertEquals(emptyList(), calls())
        assertEquals(0, s.count)
        assertFalse(Files.exists(scratch))
        assertEquals(before, listing(source))
    }

    @Test fun `an unsupported mosaic stops the work with one reason`() {
        val s = store()
        val b = builder(s)
        b.setFrames(frames("xtrans", "ok", "ok"))
        until("the reason") { b.status.value.reason != null }
        assertTrue("not built" in b.status.value.reason!!, b.status.value.reason)
        runBlocking { delay(500) }
        assertEquals(0, s.count)
        assertEquals(0, b.status.value.failed)
    }

    @Test fun `a damaged conversion fails its own frame only`() {
        val paths = frames("truncated", "ok")
        val s = store()
        val b = builder(s)
        b.setFrames(paths)
        settled(b, 2)
        assertTrue(both(s, paths[1]))
        assertFalse(both(s, paths[0]))
        assertEquals(1, b.status.value.failed)
    }

    @Test fun `too little free disk space builds nothing and says why`() {
        val s = store()
        val b = builder(s, disk = DiskSpace { 1000 })
        b.setFrames(frames("ok"))
        until("the reason") { b.status.value.reason != null }
        val reason = b.status.value.reason
        assertTrue(reason != null && "disk space" in reason, "expected a disk space reason, got: $reason")
        runBlocking { delay(500) }
        assertEquals(emptyList(), calls())
        assertEquals(0, s.count)
    }

    @Test fun `closing stops the converter and removes the scratch files`() {
        val b = builder(store(), stall = 60.seconds)
        b.setFrames(frames("hangalways"))
        until("the converter to start") { calls().isNotEmpty() }
        assertTrue(Files.exists(scratch.resolve("run")))
        b.close()
        runBlocking { b.join() }
        assertFalse(Files.exists(scratch))
    }

    @Tag("real-tools")
    @Test fun `real DNG Converter builds proxies for a few raws`() {
        val folder = System.getenv("KEYLAPSE_TEST_SEQUENCE")
        assumeTrue(!folder.isNullOrBlank(), "KEYLAPSE_TEST_SEQUENCE is not set")
        val exe = Path.of("/Applications/Adobe DNG Converter.app/Contents/MacOS/Adobe DNG Converter")
        assumeTrue(Files.isRegularFile(exe), "Adobe DNG Converter is not installed")
        val raws = Files.list(Path.of(folder)).use { files ->
            files.filter { it.fileName.toString().substringAfterLast('.').lowercase() in setOf("arw", "nef", "cr2", "cr3", "raf", "dng", "rw2", "orf") }
                .sorted().limit(3).toList()
        }
        assumeTrue(raws.isNotEmpty(), "no raw files in the sequence folder")
        val before = listing(Path.of(folder))
        val s = store()
        val b = ProxyBuilder(scope, ProxyConverter(listOf(exe.toString()), "real", Platform.current().cloner), s, scratch)
        b.setFrames(raws)
        until("real proxies", seconds = 300) {
            b.status.value.let { it.reason != null || (!it.building && it.total == raws.size && it.ready + it.failed == it.total) }
        }
        b.status.value.reason?.let { assumeTrue(false, "this mosaic is not supported: $it") }
        assertEquals(raws.size, b.status.value.ready, b.frameFailures.value.toString())
        for (r in raws) for (f in listOf(4, 8)) {
            val info = MosaicDng.inspect(assertNotNull(s.lookup(ProxyKey.of(r, "real", f))))
            assertTrue(info.width > 0 && info.height > 0 && !info.hasDigests)
        }
        assertEquals(before, listing(Path.of(folder)))
    }
}
