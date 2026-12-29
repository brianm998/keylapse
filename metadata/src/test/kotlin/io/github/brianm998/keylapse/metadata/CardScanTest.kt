package io.github.brianm998.keylapse.metadata

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.nio.file.attribute.PosixFilePermissions
import java.time.LocalDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CardScanTest {
    private fun card(): Path = Files.createTempDirectory("card test ü")

    private fun put(root: Path, rel: String, text: String = "x"): Path {
        val p = root.resolve(rel)
        Files.createDirectories(p.parent)
        Files.writeString(p, text)
        return p
    }

    private fun snapshot(root: Path): Map<String, Pair<Long, FileTime>> =
        Files.walk(root).use { s ->
            s.filter { Files.isRegularFile(it) }.toList().associate {
                root.relativize(it).toString() to (Files.size(it) to Files.getLastModifiedTime(it))
            }
        }

    private fun rec(path: Path, time: String, offset: String? = null, form: (String) -> String = { it }) =
        ExifRecord(fileName = path.fileName.toString(), dateTime = time, offset = offset, make = "Acme", model = "A", sourceFile = form(path.toAbsolutePath().toString()))

    @Test
    fun `lists nested raws and counts what it skips`() {
        val root = card()
        put(root, "DCIM/101MSDCF/DSC00001.ARW")
        put(root, "DCIM/100MSDCF/DSC00002.arw")
        put(root, "DCIM/100MSDCF/._DSC00002.ARW")
        put(root, "DCIM/100MSDCF/DSC00002.JPG")
        put(root, "DCIM/100MSDCF/C0001.MP4")
        put(root, ".Trashes/DSC00009.ARW")
        put(root, "DCIM/.hidden/DSC00010.ARW")
        val listing = CardScan.list(root)
        assertEquals(listOf("DCIM/100MSDCF/DSC00002.arw", "DCIM/101MSDCF/DSC00001.ARW"), listing.files.map { root.relativize(it).joinToString("/") })
        assertEquals(3, listing.skippedCount)
        assertTrue(listing.issues.isEmpty())
    }

    @Test
    fun `same name in two folders keeps its own times and nothing on the card changes`() = runBlocking {
        val root = card()
        val a = put(root, "DCIM/100MSDCF/DSC00001.ARW", "aaa")
        val b = put(root, "DCIM/101MSDCF/DSC00001.ARW", "bbbb")
        val before = snapshot(root)
        val files = CardScan.list(root).files
        val source = MetadataSource { listOf(rec(b, "2030:01:02 04:00:00"), rec(a, "2030:01:02 03:00:00")) }
        val photos = CardScan.read(root, files, source)
        assertEquals("DCIM/100MSDCF/DSC00001.ARW", photos[0].relativePath)
        assertEquals(LocalDateTime.of(2030, 1, 2, 3, 0, 0), photos[0].localCaptureTime)
        assertEquals(LocalDateTime.of(2030, 1, 2, 4, 0, 0), photos[1].localCaptureTime)
        assertEquals(3L, photos[0].size)
        assertEquals(4L, photos[1].size)
        assertEquals("Acme A", photos[0].camera)
        assertEquals(before, snapshot(root))
    }

    @Test
    fun `local time ignores the offset but capture time applies it`() = runBlocking {
        val root = card()
        val a = put(root, "DCIM/100 MSDCF/DSC ü1.ARW")
        val photo = CardScan.read(root, listOf(a), { listOf(rec(a, "2030:01:02 03:04:05", "+09:00")) }).single()
        assertEquals(LocalDateTime.of(2030, 1, 2, 3, 4, 5), photo.localCaptureTime)
        assertEquals(java.time.Instant.parse("2030-01-01T18:04:05Z"), photo.captureTime)
    }

    @Test
    fun `windows style source files with forward slashes match`() = runBlocking {
        val root = card()
        val a = put(root, "DCIM/100MSDCF/DSC00001.ARW")
        val b = put(root, "DCIM/101MSDCF/DSC00001.ARW")
        val source = MetadataSource {
            listOf(
                rec(a, "2030:01:02 03:00:00") { it.replace('\\', '/') },
                rec(b, "2030:01:02 04:00:00") { it.replace('\\', '/') },
            )
        }
        val photos = CardScan.read(root, listOf(a, b), source)
        assertEquals(3, photos[0].localCaptureTime!!.hour)
        assertEquals(4, photos[1].localCaptureTime!!.hour)
    }

    @Test
    fun `records without a source file match by name only when it is unique`() = runBlocking {
        val root = card()
        val a = put(root, "A/DSC1.ARW")
        val b = put(root, "B/DSC1.ARW")
        val c = put(root, "A/DSC3.ARW")
        val source = MetadataSource {
            listOf(
                ExifRecord("DSC1.ARW", dateTime = "2030:01:02 03:00:00"),
                ExifRecord("DSC3.ARW", dateTime = "2030:01:02 05:00:00"),
            )
        }
        val photos = CardScan.read(root, listOf(a, b, c), source)
        assertNull(photos[0].localCaptureTime)
        assertNotNull(photos[0].error)
        assertNotNull(photos[1].error)
        assertEquals(5, photos[2].localCaptureTime!!.hour)
        assertNull(photos[2].error)
    }

    @Test
    fun `unreadable photos and failing batches are still returned`() = runBlocking {
        val root = card()
        val a = put(root, "A/1.ARW")
        val b = put(root, "A/2.ARW")
        val source = MetadataSource { files ->
            if (files.contains(b)) throw ExifToolException("boom")
            listOf(ExifRecord("1.ARW", error = "Corrupt", sourceFile = a.toString()))
        }
        val photos = CardScan.read(root, listOf(a, b), source, batchSize = 1)
        assertEquals("Corrupt", photos[0].error)
        assertEquals("boom", photos[1].error)
        assertEquals(2, photos.size)
    }

    @Test
    fun `cancelling stops between batches`() {
        val root = card()
        val files = (1..4).map { put(root, "A/$it.ARW") }
        var calls = 0
        assertFailsWith<CancellationException> {
            runBlocking {
                CardScan.read(root, files, { calls++; currentCoroutineContext().cancel(); emptyList() }, batchSize = 1)
            }
        }
        assertEquals(1, calls)
    }

    @Test
    fun `an unreadable folder is reported and the scan goes on`() {
        val root = card()
        put(root, "DCIM/100MSDCF/DSC1.ARW")
        val locked = root.resolve("DCIM/101MSDCF")
        Files.createDirectories(locked)
        if (!Files.getFileStore(root).supportsFileAttributeView("posix")) return
        Files.setPosixFilePermissions(locked, PosixFilePermissions.fromString("---------"))
        try {
            if (Files.isReadable(locked)) return // running as a user that ignores permissions
            val listing = CardScan.list(root)
            assertEquals(1, listing.files.size)
            assertEquals(1, listing.issues.size)
            assertTrue(listing.issues.single().fileName.endsWith("101MSDCF"))
        } finally {
            Files.setPosixFilePermissions(locked, PosixFilePermissions.fromString("rwx------"))
        }
    }
}
