package io.github.brianm998.keylapse.corpus.github

import io.github.brianm998.keylapse.corpus.FrameHashing
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class FetchCaseTest {
    private val fake = FakeGithub()

    @AfterTest
    fun stop() = fake.stop()

    private val g = Generated.sequence(Generated.tmp().resolve("src"), 200)
    private val corpus = GithubCorpus(fake.client(), "alice/keylapse-corpus", Generated.SMALL_PLANNER)
    private val packDir = Generated.tmp().resolve("packs")
    private val frameDir = Generated.tmp().resolve("frames")

    private fun covering(start: Int, end: Int) = corpus.plan(g.sequence, null).packs.filter { it.lastFrame >= start && it.firstFrame <= end }

    @Test
    fun aCaseDownloadsOnlyItsPacksAndTheFramesMatchTheLocalCopies() {
        corpus.upload(g.sequence, g.files, Generated.tmp(), null)
        val covering = covering(121, 148)
        assertTrue(covering.size in 2..3 && covering.size < corpus.plan(g.sequence, null).packCount)
        val r = corpus.fetchCase(g.sequence.id, 121, 148, packDir, frameDir)
        assertEquals(covering.size, r.packsDownloaded)
        assertEquals(covering.size, fake.assetDownloads())
        assertEquals(covering.map { it.name }.sorted(), Files.list(packDir).use { s -> s.map { it.fileName.toString() }.sorted().toList() })
        assertEquals(28, r.frames.size)
        r.frames.forEachIndexed { i, f ->
            assertEquals(g.sequence.frames[120 + i].sha256, FrameHashing.sha256(f))
            assertEquals(FrameHashing.sha256(g.files[120 + i]), FrameHashing.sha256(f))
        }
        assertEquals(28, Files.list(frameDir).use { it.count() }.toInt())
    }

    @Test
    fun verifiedPacksAreKeptAndDamagedOnesAreFetchedAgain() {
        corpus.upload(g.sequence, g.files, Generated.tmp(), null)
        corpus.fetchCase(g.sequence.id, 121, 125, packDir, frameDir)
        val first = fake.assetDownloads()
        assertEquals(1, first)
        val r = corpus.fetchCase(g.sequence.id, 121, 148, packDir, frameDir)
        assertEquals(1, r.packsReused)
        assertEquals(covering(121, 148).size - 1, r.packsDownloaded)
        // damage a stored pack: it is downloaded again
        val damaged = packDir.resolve(covering(121, 125).single().name)
        Files.write(damaged, Files.readAllBytes(damaged).also { it[it.size - 3] = (it[it.size - 3] + 1).toByte() })
        val before = fake.assetDownloads()
        corpus.fetchCase(g.sequence.id, 121, 125, packDir, frameDir)
        assertEquals(before + 1, fake.assetDownloads())
    }

    @Test
    fun aConnectionCutMidPackLeavesNoPartFileAndTheRerunFetchesOnlyWhatIsMissing() {
        corpus.upload(g.sequence, g.files, Generated.tmp(), null)
        corpus.fetchCase(g.sequence.id, 121, 125, packDir, frameDir)
        val kept = fake.assetDownloads()
        fake.cutDownloadAt = 300
        assertFailsWith<GithubInterrupted> { corpus.fetchCase(g.sequence.id, 121, 148, packDir, frameDir) }
        assertTrue(Files.list(packDir).use { s -> s.allMatch { !it.fileName.toString().endsWith(".part") } })
        val r = corpus.fetchCase(g.sequence.id, 121, 148, packDir, frameDir)
        assertEquals(1, r.packsReused)
        assertEquals(covering(121, 148).size - 1, r.packsDownloaded)
        assertEquals(kept + 1 + covering(121, 148).size - 1, fake.assetDownloads())
    }

    @Test
    fun anUnfinishedUploadIsNotOffered() {
        fake.cutUploadAfter = 2
        assertFailsWith<GithubInterrupted> { corpus.upload(g.sequence, g.files, Generated.tmp(), null) }
        val e = assertFailsWith<GithubRefused> { corpus.fetchCase(g.sequence.id, 1, 5, packDir, frameDir) }
        assertTrue("not finished" in e.message!!, e.message)
        assertEquals(0, fake.assetDownloads())
    }

    @Test
    fun casesOutsideTheSequenceAndOddIdsAreRefused() {
        corpus.upload(g.sequence, g.files, Generated.tmp(), null)
        assertFailsWith<GithubRefused> { corpus.fetchCase(g.sequence.id, 150, 201, packDir, frameDir) }
        assertFailsWith<GithubRefused> { corpus.fetchCase("../../x", 1, 5, packDir, frameDir) }
    }
}
