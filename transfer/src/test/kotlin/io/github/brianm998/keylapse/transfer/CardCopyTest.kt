package io.github.brianm998.keylapse.transfer

import io.github.brianm998.keylapse.metadata.CardPhoto
import io.github.brianm998.keylapse.platform.DiskSpace
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDateTime
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class CardCopyTest {
    private val roomy = object : DiskSpace {
        override fun freeBytes(path: Path): Long? = 1L shl 40
    }

    private fun tmp(): Path = Files.createTempDirectory("kl-transfer").toRealPath()

    private fun bytes(seed: Int, n: Int) = ByteArray(n) { (it * 31 + seed).toByte() }

    private fun card(root: Path, vararg files: Triple<String, ByteArray, LocalDateTime?>): List<CardPhoto> {
        val dir = Files.createDirectories(root.resolve("DCIM").resolve("100TEST"))
        return files.mapIndexed { i, (name, data, time) ->
            val p = dir.resolve(name)
            Files.write(p, data)
            val mod = Instant.parse("2026-01-01T10:00:00Z").plusSeconds(i * 60L)
            Files.setLastModifiedTime(p, FileTime.from(mod))
            CardPhoto(p, "DCIM/100TEST/$name", data.size.toLong(), mod, time, null, null, null)
        }
    }

    private fun t(s: Int) = LocalDateTime.of(2026, 1, 1, 10, 0, s)

    private fun snapshot(root: Path): List<String> = Files.walk(root).use { s ->
        s.filter { Files.isRegularFile(it) }.sorted().map {
            val h = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(it)).joinToString("") { b -> "%02x".format(b) }
            "${root.relativize(it)} ${Files.size(it)} ${Files.getLastModifiedTime(it)} $h"
        }.toList()
    }

    private fun noParts(dest: Path) {
        Files.list(dest).use { s -> assertTrue(s.noneMatch { it.fileName.toString().endsWith(".keylapse-part") }) }
    }

    @Test
    fun copiesByteIdenticalWithModificationTimeAndLeavesCardUntouched() {
        val base = tmp()
        val photos = card(base.resolve("card"), Triple("A.ARW", bytes(1, 5000), t(2)), Triple("B.ARW", bytes(2, 9000), t(1)))
        val dest = base.resolve("out")
        val before = snapshot(base.resolve("card"))
        val r = CardCopy(roomy).copy(base.resolve("card"), dest, photos)
        assertTrue(r.complete)
        assertEquals(2, r.copied.size)
        // capture order: B first
        assertEquals("B.ARW", r.copied[0].photo.path.fileName.toString())
        for (c in r.copied) {
            assertContentEquals(Files.readAllBytes(c.photo.path), Files.readAllBytes(c.target))
            assertEquals(c.photo.modified, Files.getLastModifiedTime(c.target).toInstant())
        }
        assertEquals("20260101-100001_B.ARW", r.copied[0].target.fileName.toString())
        assertEquals(before, snapshot(base.resolve("card")))
        noParts(dest)
    }

    @Test
    fun secondRunCopiesNothing() {
        val base = tmp()
        val photos = card(base.resolve("card"), Triple("A.ARW", bytes(1, 100), t(1)), Triple("B.ARW", bytes(2, 100), null))
        val dest = base.resolve("out")
        val first = CardCopy(roomy).copy(base.resolve("card"), dest, photos)
        assertEquals(1, first.withoutCaptureTime.size)
        val r = CardCopy(roomy).copy(base.resolve("card"), dest, photos)
        assertTrue(r.complete)
        assertEquals(0, r.copied.size)
        assertEquals(2, r.alreadyThere.size)
    }

    @Test
    fun existingFileWithDifferentContentIsKeptAndPhotoGetsAnotherName() {
        val base = tmp()
        val photos = card(base.resolve("card"), Triple("A.ARW", bytes(1, 100), null))
        val dest = Files.createDirectories(base.resolve("out"))
        val other = bytes(9, 100)
        Files.write(dest.resolve("A.ARW"), other)
        Files.write(dest.resolve("A-2.ARW"), bytes(8, 100))
        val r = CardCopy(roomy).copy(base.resolve("card"), dest, photos)
        assertTrue(r.complete)
        assertEquals(1, r.renamed.size)
        assertEquals("A-3.ARW", r.copied[0].target.fileName.toString())
        assertContentEquals(other, Files.readAllBytes(dest.resolve("A.ARW")))
        assertContentEquals(photos[0].path.let { Files.readAllBytes(it) }, Files.readAllBytes(dest.resolve("A-3.ARW")))
    }

    @Test
    fun identicalExistingFileIsSkipped() {
        val base = tmp()
        val data = bytes(1, 100)
        val photos = card(base.resolve("card"), Triple("A.ARW", data, null))
        val dest = Files.createDirectories(base.resolve("out"))
        Files.write(dest.resolve("A.ARW"), data)
        val mark = FileTime.from(Instant.parse("2020-01-01T00:00:00Z"))
        Files.setLastModifiedTime(dest.resolve("A.ARW"), mark)
        val r = CardCopy(roomy).copy(base.resolve("card"), dest, photos)
        assertEquals(1, r.alreadyThere.size)
        assertEquals(0, r.copied.size)
        assertEquals(mark, Files.getLastModifiedTime(dest.resolve("A.ARW")))
    }

    @Test
    fun twoPhotosWithTheSameNameAreBothKept() {
        val base = tmp()
        val dir2 = Files.createDirectories(base.resolve("card").resolve("DCIM").resolve("101TEST"))
        val photos = card(base.resolve("card"), Triple("A.ARW", bytes(1, 100), null))
        val p2 = dir2.resolve("A.ARW")
        Files.write(p2, bytes(2, 100))
        val second = CardPhoto(p2, "DCIM/101TEST/A.ARW", 100, Instant.now(), null, null, null, null)
        val r = CardCopy(roomy).copy(base.resolve("card"), base.resolve("out"), photos + second)
        assertTrue(r.complete)
        assertEquals(setOf("A.ARW", "A-2.ARW"), r.copied.map { it.target.fileName.toString() }.toSet())
    }

    @Test
    fun fileThatAppearsDuringCopyIsNotReplaced() {
        val base = tmp()
        val photos = card(base.resolve("card"), Triple("A.ARW", bytes(1, 100), null))
        val dest = base.resolve("out")
        val appeared = bytes(7, 50)
        var injected = false
        val hooks = object : CopyHooks() {
            override fun beforeMove(target: Path) {
                if (!injected) {
                    injected = true
                    Files.write(target, appeared)
                }
            }
        }
        val r = CardCopy(roomy, hooks = hooks).copy(base.resolve("card"), dest, photos)
        assertTrue(r.complete)
        assertContentEquals(appeared, Files.readAllBytes(dest.resolve("A.ARW")))
        assertEquals("A-2.ARW", r.copied[0].target.fileName.toString())
        assertEquals(1, r.renamed.size)
        noParts(dest)
    }

    @Test
    fun identicalFileThatAppearsDuringCopyCountsAsAlreadyThere() {
        val base = tmp()
        val data = bytes(1, 100)
        val photos = card(base.resolve("card"), Triple("A.ARW", data, null))
        val dest = base.resolve("out")
        var injected = false
        val hooks = object : CopyHooks() {
            override fun beforeMove(target: Path) {
                if (!injected) {
                    injected = true
                    Files.write(target, data)
                }
            }
        }
        val r = CardCopy(roomy, hooks = hooks).copy(base.resolve("card"), dest, photos)
        assertEquals(1, r.alreadyThere.size)
        assertEquals(0, r.copied.size)
        noParts(dest)
    }

    @Test
    fun corruptWriteIsRetriedOnce() {
        val base = tmp()
        val photos = card(base.resolve("card"), Triple("A.ARW", bytes(1, 100), t(1)), Triple("B.ARW", bytes(2, 100), t(2)))
        val dest = base.resolve("out")
        var corruptA = 1
        val hooks = object : CopyHooks() {
            override fun wrapOutput(part: Path, out: OutputStream): OutputStream {
                if (!part.fileName.toString().contains("A.ARW") || corruptA == 0) return out
                corruptA--
                return object : OutputStream() {
                    override fun write(b: Int) = out.write(b xor 1)
                    override fun write(b: ByteArray, off: Int, len: Int) {
                        val c = b.copyOfRange(off, off + len)
                        c[0] = (c[0].toInt() xor 1).toByte()
                        out.write(c)
                    }
                    override fun close() = out.close()
                }
            }
        }
        val r = CardCopy(roomy, hooks = hooks).copy(base.resolve("card"), dest, photos)
        assertTrue(r.complete)
        assertEquals(2, r.copied.size)
        noParts(dest)
    }

    @Test
    fun alwaysCorruptPhotoFailsAndOthersAreCopied() {
        val base = tmp()
        val photos = card(base.resolve("card"), Triple("A.ARW", bytes(1, 100), t(1)), Triple("B.ARW", bytes(2, 100), t(2)))
        val dest = base.resolve("out")
        val hooks = object : CopyHooks() {
            override fun wrapOutput(part: Path, out: OutputStream): OutputStream {
                if (!part.fileName.toString().contains("A.ARW")) return out
                return object : OutputStream() {
                    override fun write(b: Int) = out.write(b xor 1)
                    override fun write(b: ByteArray, off: Int, len: Int) {
                        val c = b.copyOfRange(off, off + len)
                        c[0] = (c[0].toInt() xor 1).toByte()
                        out.write(c)
                    }
                    override fun close() = out.close()
                }
            }
        }
        val r = CardCopy(roomy, hooks = hooks).copy(base.resolve("card"), dest, photos)
        assertFalse(r.complete)
        assertEquals(listOf("DCIM/100TEST/A.ARW"), r.failed.map { it.cardPath })
        assertEquals(1, r.copied.size)
        assertFalse(Files.exists(dest.resolve("20260101-100001_A.ARW")))
        noParts(dest)
    }

    @Test
    fun cancelKeepsFinishedCopiesAndSecondRunFinishes() {
        val base = tmp()
        val big = 6 * 1024 * 1024
        val photos = card(
            base.resolve("card"),
            Triple("A.ARW", bytes(1, big), t(1)), Triple("B.ARW", bytes(2, big), t(2)), Triple("C.ARW", bytes(3, big), t(3)),
        )
        val dest = base.resolve("out")
        var calls = 0
        // Cancel inside the second photo's copy.
        val r = CardCopy(roomy).copy(base.resolve("card"), dest, photos, isCancelled = { ++calls > 4 })
        assertTrue(r.cancelled)
        assertFalse(r.complete)
        assertTrue(r.copied.isNotEmpty() && r.copied.size < 3)
        noParts(dest)
        val again = CardCopy(roomy).copy(base.resolve("card"), dest, photos)
        assertTrue(again.complete)
        assertEquals(r.copied.size, again.alreadyThere.size)
        assertEquals(3, again.alreadyThere.size + again.copied.size)
        noParts(dest)
    }

    @Test
    fun onlyLeftoversForNamesBeingWrittenAreRemoved() {
        val base = tmp()
        val photos = card(base.resolve("card"), Triple("A.ARW", bytes(1, 100), null))
        val dest = Files.createDirectories(base.resolve("out"))
        Files.write(dest.resolve(".A.ARW.keylapse-part"), bytes(5, 10))
        Files.write(dest.resolve(".Z.ARW.keylapse-part"), bytes(5, 10))
        CardCopy(roomy).copy(base.resolve("card"), dest, photos)
        assertFalse(Files.exists(dest.resolve(".A.ARW.keylapse-part")))
        assertTrue(Files.exists(dest.resolve(".Z.ARW.keylapse-part")))
    }

    @Test
    fun cardThatDisappearsGivesOneMessage() {
        val base = tmp()
        val cardRoot = base.resolve("card")
        val photos = card(cardRoot, Triple("A.ARW", bytes(1, 100), t(1)), Triple("B.ARW", bytes(2, 100), t(2)), Triple("C.ARW", bytes(3, 100), t(3)))
        val dest = base.resolve("out")
        val hooks = object : CopyHooks() {
            override fun openInput(path: Path): InputStream {
                if (path.fileName.toString() == "B.ARW") {
                    Files.walk(cardRoot).use { s -> s.sorted(Comparator.reverseOrder()).forEach { Files.delete(it) } }
                    throw IOException("gone")
                }
                return super.openInput(path)
            }
        }
        val r = CardCopy(roomy, hooks = hooks).copy(cardRoot, dest, photos)
        assertFalse(r.complete)
        assertNotNull(r.stopped)
        assertTrue(r.failed.isEmpty())
        assertEquals(1, r.copied.size)
        assertEquals(2, r.notAttempted.size)
        noParts(dest)
    }

    @Test
    fun fullDiskStopsTheImport() {
        val base = tmp()
        val photos = card(base.resolve("card"), Triple("A.ARW", bytes(1, 100), t(1)), Triple("B.ARW", bytes(2, 100), t(2)))
        val hooks = object : CopyHooks() {
            override fun wrapOutput(part: Path, out: OutputStream): OutputStream = object : OutputStream() {
                override fun write(b: Int) = throw IOException("No space left on device")
            }
        }
        val r = CardCopy(roomy, hooks = hooks).copy(base.resolve("card"), base.resolve("out"), photos)
        assertNotNull(r.stopped)
        assertTrue(r.failed.isEmpty())
        assertEquals(2, r.notAttempted.size)
        noParts(base.resolve("out"))
    }

    private fun refusedBeforeCreating(cardRoot: Path, dest: Path, photos: List<CardPhoto>, disk: DiskSpace = roomy, parent: Path? = null) {
        val before = parent?.let { Files.walk(it).use { s -> s.toList().size } }
        assertFailsWith<CopyRefused> { CardCopy(disk).copy(cardRoot, dest, photos) }
        if (parent != null) assertEquals(before, Files.walk(parent).use { it.toList().size })
    }

    @Test
    fun refusesTooLittleSpace() {
        val base = tmp()
        val photos = card(base.resolve("card"), Triple("A.ARW", bytes(1, 100), null))
        val tight = object : DiskSpace {
            override fun freeBytes(path: Path): Long? = 100
        }
        val dest = base.resolve("out")
        refusedBeforeCreating(base.resolve("card"), dest, photos, tight)
        assertFalse(Files.exists(dest))
    }

    @Test
    fun unknownSpaceIsOnlyAWarning() {
        val base = tmp()
        val photos = card(base.resolve("card"), Triple("A.ARW", bytes(1, 100), null))
        val unknown = object : DiskSpace {
            override fun freeBytes(path: Path): Long? = null
        }
        val r = CardCopy(unknown).copy(base.resolve("card"), base.resolve("out"), photos)
        assertTrue(r.complete)
        assertEquals(1, r.warnings.size)
    }

    @Test
    fun refusesDestinationOnTheCard() {
        val base = tmp()
        val photos = card(base.resolve("card"), Triple("A.ARW", bytes(1, 100), null))
        val dest = base.resolve("card").resolve("DCIM").resolve("new")
        refusedBeforeCreating(base.resolve("card"), dest, photos, parent = base.resolve("card"))
        assertFalse(Files.exists(dest))
        refusedBeforeCreating(base.resolve("card"), base.resolve("card"), photos, parent = base.resolve("card"))
    }

    @Test
    fun refusesCardInsideDestination() {
        val base = tmp()
        val photos = card(base.resolve("dest").resolve("card"), Triple("A.ARW", bytes(1, 100), null))
        refusedBeforeCreating(base.resolve("dest").resolve("card"), base.resolve("dest"), photos, parent = base)
    }

    @Test
    fun refusesSymbolicLinkToTheCard() {
        val base = tmp()
        val photos = card(base.resolve("card"), Triple("A.ARW", bytes(1, 100), null))
        val link = base.resolve("link")
        try {
            Files.createSymbolicLink(link, base.resolve("card"))
        } catch (e: Exception) {
            return // no permission for links here (Windows without developer mode)
        }
        val dest = link.resolve("DCIM").resolve("new")
        refusedBeforeCreating(base.resolve("card"), dest, photos, parent = base.resolve("card"))
        assertFailsWith<CopyRefused> { CardCopy(roomy).copy(link, base.resolve("card").resolve("x"), photos) }
    }

    @Test
    fun refusesSourceFolderOfTheProject() {
        val base = tmp()
        val photos = card(base.resolve("card"), Triple("A.ARW", bytes(1, 100), null))
        val src = Files.createDirectories(base.resolve("sources"))
        Files.write(src.resolve(".keylapse-source"), ByteArray(0))
        assertFailsWith<CopyRefused> { CardCopy(roomy).copy(base.resolve("card"), src.resolve("in"), photos) }
        assertFalse(Files.exists(src.resolve("in")))
    }
}
