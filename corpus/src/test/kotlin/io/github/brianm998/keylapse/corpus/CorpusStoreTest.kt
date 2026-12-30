package io.github.brianm998.keylapse.corpus

import io.github.brianm998.keylapse.core.ControlKey
import io.github.brianm998.keylapse.core.InterpolationKind
import io.github.brianm998.keylapse.core.Keyframe
import io.github.brianm998.keylapse.core.KeyframeLayer
import io.github.brianm998.keylapse.core.Keyframes
import io.github.brianm998.keylapse.core.SettingValue
import io.github.brianm998.keylapse.core.corpus.CorpusCase
import io.github.brianm998.keylapse.platform.AppDirs
import io.github.brianm998.keylapse.platform.CloneMethod
import io.github.brianm998.keylapse.platform.DiskSpace
import io.github.brianm998.keylapse.platform.FileCloner
import io.github.brianm998.keylapse.project.EngineRef
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import kotlin.io.path.writeBytes
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CorpusStoreTest {
    private val exposure = ControlKey("exposure", InterpolationKind.LINEAR, SettingValue.Numeric(0.0))

    private class Copier(var failAfter: Int = Int.MAX_VALUE, var truncate: Boolean = false) : FileCloner {
        var copies = 0
        override fun clone(source: Path, target: Path): CloneMethod {
            if (copies >= failAfter) throw java.io.IOException("interrupted")
            copies++
            Files.copy(source, target, StandardCopyOption.COPY_ATTRIBUTES)
            if (truncate) Files.write(target, Files.readAllBytes(target).copyOf(10))
            return CloneMethod.COPIED
        }
    }

    private fun space(free: Long?) = object : DiskSpace {
        override fun freeBytes(path: Path): Long? = free
    }

    private fun tmp(): Path = Files.createTempDirectory("kl-corpus").toRealPath()

    private fun makeFrames(dir: Path, count: Int = 12): List<Path> {
        Files.createDirectories(dir)
        return (1..count).map { i ->
            dir.resolve("IMG_%04d.raw".format(i)).also { it.writeBytes(ByteArray(2000) { b -> (i * 7 + b).toByte() }) }
        }
    }

    private fun engines(vararg frames: Int) = listOf(
        EngineSettings(
            EngineRef("rawtherapee", "5.9"),
            keyframes = KeyframeLayer(listOf(Keyframes(exposure, frames.map { Keyframe(it, SettingValue.Numeric(it / 10.0)) }))),
        ),
    )

    private fun snapshot(root: Path): List<String> = Files.walk(root).use { s ->
        s.filter { Files.isRegularFile(it) }.sorted().map {
            val h = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(it)).joinToString("") { b -> "%02x".format(b) }
            "${root.relativize(it)} ${Files.size(it)} ${Files.getLastModifiedTime(it)} $h"
        }.toList()
    }

    private fun store(root: Path, copier: Copier = Copier(), free: Long? = 1L shl 40, margin: Long = 0) =
        CorpusStore(root, space(free), copier, margin = margin)

    private fun add(s: CorpusStore, files: List<Path>, kf: IntArray = intArrayOf(1, 6, 12), cases: List<CorpusCase> = emptyList()) =
        s.add(files, "seq-24mp-01", 6000, 4000, engines(*kf), cases)

    @Test
    fun addingTwiceStoresPhotosOnceAndUpdatesSettings() {
        val base = tmp()
        val files = makeFrames(base.resolve("src"))
        val copier = Copier()
        val s = store(base.resolve("corpus"), copier)
        val first = add(s, files)
        assertEquals(false, first.alreadyStored)
        assertEquals(12, copier.copies)
        val second = add(s, files, intArrayOf(1, 8, 12), listOf(CorpusCase(1, 8)))
        assertTrue(second.alreadyStored)
        assertEquals(12, copier.copies)
        val listing = s.list()
        assertEquals(1, listing.usable.size)
        assertEquals(listOf(CorpusCase(1, 8)), listing.usable[0].cases)
        assertEquals(12, Files.list(s.sequenceDir(first.sequence.id).resolve("frames")).use { it.count() }.toInt())
    }

    @Test
    fun truncatedChangedOrMissingCopyIsNeverOffered() {
        val base = tmp()
        val files = makeFrames(base.resolve("src"))
        val s = store(base.resolve("corpus"))
        val seq = add(s, files).sequence
        val frames = s.frameFiles(seq)
        assertEquals(1, s.list().usable.size)
        // changed content, same size: found by the hash
        val original = Files.readAllBytes(frames[3])
        frames[3].writeBytes(original.copyOf().also { it[0] = (it[0] + 1).toByte() })
        assertNull(s.open(seq.id))
        assertEquals(1, s.list().problems.size)
        assertNotNull(s.open(seq.id, deep = false))
        frames[3].writeBytes(original)
        assertNotNull(s.open(seq.id))
        // truncated: found by the size
        frames[5].writeBytes(original.copyOf(100))
        assertNull(s.open(seq.id, deep = false))
        frames[5].writeBytes(original)
        // missing manifest or frame
        Files.delete(frames[7])
        assertEquals(0, s.list().usable.size)
        Files.delete(s.manifestFile(seq.id))
        assertEquals("The manifest is missing.", s.list().problems.single().reason)
    }

    @Test
    fun aCopyThatDoesNotMatchIsRefusedAndNothingBecomesUsable() {
        val base = tmp()
        val files = makeFrames(base.resolve("src"))
        val s = store(base.resolve("corpus"), Copier(truncate = true))
        assertFailsWith<CorpusRefused> { add(s, files) }
        assertEquals(0, s.list().usable.size)
        assertTrue(s.list().problems.isEmpty())
    }

    @Test
    fun interruptedAddContinuesFromVerifiedFrames() {
        val base = tmp()
        val files = makeFrames(base.resolve("src"))
        val root = base.resolve("corpus")
        assertFailsWith<CorpusRefused> { add(store(root, Copier(failAfter = 5)), files) }
        val s = store(root)
        assertEquals(0, s.list().usable.size)
        val copier = Copier()
        val result = add(store(root, copier), files)
        assertEquals(5, result.framesReused)
        assertEquals(7, copier.copies)
        assertEquals(1, s.list().usable.size)
        // a leftover frame that was damaged is copied again
        val files2 = makeFrames(base.resolve("src2")).also { f -> f.forEach { Files.write(it, Files.readAllBytes(it).also { b -> b[1] = 9 }) } }
        assertFailsWith<CorpusRefused> { add(store(root, Copier(failAfter = 3)), files2) }
        val stage = Files.list(root.resolve(".adding")).use { it.toList().single() }
        Files.write(stage.resolve("frames").resolve("IMG_0001.raw"), ByteArray(2000))
        val c2 = Copier()
        assertEquals(2, add(store(root, c2), files2).framesReused)
        assertEquals(10, c2.copies)
    }

    @Test
    fun tooLittleSpaceIsReportedBeforeAnythingIsCopied() {
        val base = tmp()
        val files = makeFrames(base.resolve("src"))
        val root = base.resolve("corpus")
        val copier = Copier()
        val s = store(root, copier, free = 10_000, margin = 1000)
        val sp = s.space(files)
        assertEquals(24_000, sp.needed)
        assertEquals(false, sp.enough)
        assertFailsWith<CorpusRefused> { add(s, files) }
        assertEquals(0, copier.copies)
        assertTrue(!Files.exists(root.resolve(".adding")) || Files.list(root.resolve(".adding")).use { it.toList() }.all { d ->
            Files.list(d.resolve("frames")).use { it.count() } == 0L
        })
    }

    @Test
    fun spaceCountsOnlyWhatIsStillToCopy() {
        val base = tmp()
        val files = makeFrames(base.resolve("src"))
        val root = base.resolve("corpus")
        assertFailsWith<CorpusRefused> { add(store(root, Copier(failAfter = 4)), files) }
        assertEquals(16_000, store(root).space(files).needed)
    }

    @Test
    fun corpusFolderInsideOrAroundSourceIsRefusedAlsoThroughLinks() {
        val base = tmp()
        val src = base.resolve("src")
        val files = makeFrames(src)
        assertFailsWith<CorpusRefused> { add(store(src.resolve("corpus")), files) }
        assertFailsWith<CorpusRefused> { add(store(base), files) }
        val link = base.resolve("link")
        try {
            Files.createSymbolicLink(link, src)
        } catch (e: Exception) {
            return // no symbolic links here
        }
        assertFailsWith<CorpusRefused> { add(store(link.resolve("inner")), files) }
        val other = base.resolve("outer")
        Files.createSymbolicLink(other, base)
        assertFailsWith<CorpusRefused> { add(store(other), makeFrames(base.resolve("x"))) }
        assertTrue(!Files.exists(src.resolve("corpus")))
    }

    @Test
    fun sourceFolderIsUnchanged() {
        val base = tmp()
        val src = base.resolve("src")
        val files = makeFrames(src)
        val before = snapshot(src)
        val s = store(base.resolve("corpus"))
        add(s, files)
        add(s, files, intArrayOf(1, 8, 12))
        assertEquals(before, snapshot(src))
        val dir = s.sequenceDir(s.list().usable.single().id).resolve("frames")
        assertEquals(Files.getLastModifiedTime(files[0]), Files.getLastModifiedTime(dir.resolve(files[0].fileName)))
    }

    @Test
    fun locationComesFromConfigFileOrDataFolder() {
        val base = tmp()
        val dirs = object : AppDirs {
            override val dataDir = base.resolve("data")
            override val cacheDir = base.resolve("cache")
        }
        val config = base.resolve("corpus")
        assertEquals(base.resolve("data/test-corpus"), CorpusLocation.resolve(config, dirs))
        Files.writeString(config, "\n")
        assertEquals(base.resolve("data/test-corpus"), CorpusLocation.resolve(config, dirs))
        Files.writeString(config, "${base.resolve("mine")}\nignored\n")
        assertEquals(base.resolve("mine"), CorpusLocation.resolve(config, dirs))
    }
}
