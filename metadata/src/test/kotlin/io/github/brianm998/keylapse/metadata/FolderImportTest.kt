package io.github.brianm998.keylapse.metadata

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class FolderImportTest {
    private fun record(i: Int, model: String = "Model A", w: Int = 6000, h: Int = 4000, sub: String? = null) = ExifRecord(
        fileName = "IMG_%04d.ARW".format(i),
        dateTime = "2030:01:02 03:%02d:%02d".format(i / 60 % 60, i % 60),
        subSeconds = sub,
        make = "Acme",
        model = model,
        width = w,
        height = h,
        iso = 100,
        shutter = Shutter(1, 4000),
        aperture = 2.8,
    )

    private fun names(records: List<ExifRecord>) = records.map { it.fileName }

    @Test
    fun `2000 generated records import in capture order`() {
        val records = (1..2000).map { record(it) }.shuffled(java.util.Random(7))
        val result = FolderImport.assemble(names(records), records)
        assertEquals(2000, result.sequence.size)
        assertTrue(result.issues.isEmpty())
        assertEquals("IMG_0001.ARW", result.sequence.frame(1).fileName)
        assertEquals("IMG_2000.ARW", result.sequence.frame(2000).fileName)
        assertEquals("Acme Model A", result.sequence.frame(5).camera)
        assertEquals(6000, result.sequence.frame(5).width)
        assertEquals(2000, result.shutters.size)
    }

    @Test
    fun `sub-seconds order frames in the same second, then the file name`() {
        val a = record(1, sub = "5").copy(fileName = "B.ARW")
        val b = record(1, sub = "05").copy(fileName = "A.ARW")
        val c = record(1, sub = "05").copy(fileName = "C.ARW")
        val d = record(1).copy(fileName = "D.ARW")
        val all = listOf(a, c, d, b)
        val seq = FolderImport.assemble(names(all), all).sequence
        assertEquals(listOf("D.ARW", "A.ARW", "C.ARW", "B.ARW"), seq.frames.map { it.fileName })
        assertEquals(Instant.parse("2030-01-02T03:00:01.050Z"), seq.frames[1].captureTime)
    }

    @Test
    fun `mixed cameras, mixed sizes and unreadable files are flagged by name`() {
        val good = (1..10).map { record(it) }
        val other = record(11, model = "Model B")
        val small = record(12, w = 4000, h = 3000)
        val broken = ExifRecord("IMG_0013.ARW", error = "File format error")
        val all = good + other + small + broken
        val result = FolderImport.assemble(names(all) + "IMG_0014.ARW", all)
        assertEquals(12, result.sequence.size)
        assertEquals(listOf("IMG_0011.ARW"), result.issuesOf(IssueKind.MIXED_CAMERA).map { it.fileName })
        assertEquals(listOf("IMG_0012.ARW"), result.issuesOf(IssueKind.MIXED_SIZE).map { it.fileName })
        assertEquals(listOf("IMG_0013.ARW", "IMG_0014.ARW"), result.issuesOf(IssueKind.UNREADABLE).map { it.fileName })
    }

    @Test
    fun `shutter times stay exact`() {
        assertEquals(Shutter(1, 4000), Shutter.parse("1/4000"))
        assertEquals(Shutter(30, 1), Shutter.parse("30"))
        assertEquals(Shutter(3, 10), Shutter.parse("0.3"))
        assertEquals(Shutter(13, 10), Shutter.parse("1.3"))
        assertEquals(null, Shutter.parse("bulb"))
        val r = record(1).copy(shutter = Shutter(1, 3))
        assertEquals(Shutter(1, 3), FolderImport.assemble(listOf(r.fileName), listOf(r)).shutters[r.fileName])
    }

    @Test
    fun `ExifTool JSON becomes records, with errors kept`() {
        val json = """[
          {"SourceFile":"/x/IMG_1.ARW","DateTimeOriginal":"2030:01:02 03:04:05","SubSecTimeOriginal":"07",
           "Make":"Acme","Model":"Acme One","ImageWidth":6000,"ImageHeight":4000,"ISO":100,
           "ExposureTime":"1/4000","FNumber":2.8},
          {"SourceFile":"/x/IMG_2.ARW","Error":"File format error"}
        ]"""
        val (a, b) = ExifToolJson.parse(json)
        assertEquals("IMG_1.ARW", a.fileName)
        assertEquals("07", a.subSeconds)
        assertEquals(Shutter(1, 4000), a.shutter)
        assertEquals("File format error", b.error)
        assertFailsWith<ExifToolException> { ExifToolJson.parse("not json") }
    }

    @Test
    fun `the size is that of the upright picture`() {
        assertTrue("-Orientation#" in ExifToolArguments.TAGS)
        fun size(tags: String) = ExifToolJson.parse("""[{"SourceFile":"/x/a.ARW",$tags}]""").single().let { it.width to it.height }
        for (n in 1..4) assertEquals(6000 to 4000, size(""""ImageWidth":6000,"ImageHeight":4000,"Orientation":$n"""))
        for (n in 5..8) assertEquals(4000 to 6000, size(""""ImageWidth":6000,"ImageHeight":4000,"Orientation":$n"""))
        for (n in listOf(0, 9)) assertEquals(6000 to 4000, size(""""ImageWidth":6000,"ImageHeight":4000,"Orientation":$n"""))
        assertEquals(6000 to 4000, size(""""ImageWidth":6000,"ImageHeight":4000"""))
        assertEquals(4000 to 6000, size(""""ExifImageWidth":6000,"ExifImageHeight":4000,"Orientation":6"""))
    }

    @Test
    fun `only supported raws are listed and the source folder is not changed`() {
        val dir = Files.createTempDirectory("keylapse-import")
        try {
            listOf("a.ARW", "b.dng", "._a.ARW", "c.jpg", "d.xmp", "e.txt").forEach { Files.writeString(dir.resolve(it), "x") }
            Files.createDirectory(dir.resolve("sub.arw"))
            val before = Files.list(dir).use { s -> s.map { it.fileName.toString() }.sorted().toList() }
            val seen = ArrayList<List<String>>()
            val source = MetadataSource { files ->
                seen += files.map { it.fileName.toString() }
                files.map { ExifRecord(it.fileName.toString(), dateTime = "2030:01:01 00:00:00") }
            }
            val result = runBlocking { FolderImport.import(dir, source) }
            assertEquals(listOf(listOf("a.ARW", "b.dng")), seen)
            assertEquals(2, result.sequence.size)
            assertEquals(before, Files.list(dir).use { s -> s.map { it.fileName.toString() }.sorted().toList() })
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `ExifTool is only given reading options`() {
        val cmd = ExifToolArguments.command("exiftool", Path.of("work", "files.txt"))
        assertEquals("exiftool", cmd[0])
        assertTrue("-json" in cmd)
        ExifToolArguments.requireReadOnly(cmd)
        val writing = listOf(
            "-overwrite_original", "-tagsFromFile", "-o", "-w", "-Artist=me", "-Comment<Model", "-delete_original", "-csv=x.csv",
        )
        for (w in writing) {
            assertFailsWith<IllegalArgumentException>(w) { ExifToolArguments.requireReadOnly(listOf("exiftool", "-json", w)) }
        }
    }

    @Test
    fun `real folder import`() {
        val folder = System.getenv("KEYLAPSE_TEST_SEQUENCE")
        assumeTrue(folder != null, "KEYLAPSE_TEST_SEQUENCE is not set")
        val work = Files.createTempDirectory("keylapse-work")
        try {
            val result = runBlocking { FolderImport.import(Path.of(folder), ExifToolReader(work)) }
            assertNotNull(result)
            assertTrue(result.sequence.size > 0)
            val times = result.sequence.frames.mapNotNull { it.captureTime }
            assertEquals(times.sorted(), times)
        } finally {
            work.toFile().deleteRecursively()
        }
    }
}
