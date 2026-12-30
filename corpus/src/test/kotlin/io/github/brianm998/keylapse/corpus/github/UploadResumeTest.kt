package io.github.brianm998.keylapse.corpus.github

import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class UploadResumeTest {
    private val fake = FakeGithub()

    @AfterTest
    fun stop() = fake.stop()

    private val g = Generated.sequence(Generated.tmp().resolve("src"), 100)
    private val staging = Generated.tmp().resolve("staging")
    private fun corpus() = GithubCorpus(fake.client(), "alice/keylapse-corpus", Generated.SMALL_PLANNER)
    private fun assetCount() = fake.releases.values.sumOf { it.assets.size }
    private fun catalogue() = fake.files.keys.toList()

    @Test
    fun aStoppedUploadContinuesWithTheMissingPacksOnly() {
        val plan = corpus().plan(g.sequence, null)
        assertTrue(plan.packCount >= 6 && plan.releaseCount >= 2, "${plan.packCount} packs in ${plan.releaseCount} releases")
        fake.cutUploadAfter = 3
        assertFailsWith<GithubInterrupted> { corpus().upload(g.sequence, g.files, staging, null) }
        assertEquals(3, assetCount())
        assertEquals(emptyList(), catalogue())
        assertEquals(emptyList(), Files.list(staging).use { it.toList() }, "no staging file is left behind")

        fake.cutUploadAfter = null
        val before = fake.uploadRequests()
        val r = corpus().upload(g.sequence, g.files, staging, null)
        assertEquals(3, r.packsSkipped)
        assertEquals(plan.packCount - 3, r.packsUploaded)
        assertEquals(plan.packCount - 3, fake.uploadRequests() - before)
        assertEquals(plan.packCount, assetCount())
        assertEquals(listOf(RemoteCatalogue.packsPath(g.sequence.id), RemoteCatalogue.sequencePath(g.sequence.id)), catalogue())

        // a third run changes nothing and sends no upload
        val again = fake.uploadRequests()
        val r3 = corpus().upload(g.sequence, g.files, staging, null)
        assertEquals(0, r3.packsUploaded)
        assertEquals(again, fake.uploadRequests())
    }

    @Test
    fun theCatalogueIsWrittenOnlyAfterEveryPack() {
        val plan = corpus().plan(g.sequence, null)
        fake.failingAsset = plan.packs[4].name
        val e = assertFailsWith<GithubRefused> { corpus().upload(g.sequence, g.files, staging, null) }
        assertTrue("status 500" in e.message!!, e.message)
        assertEquals(emptyList(), catalogue())
        fake.failingAsset = null
        corpus().upload(g.sequence, g.files, staging, null)
        assertEquals(2, catalogue().size)
    }

    @Test
    fun aHalfFinishedAssetIsReplaced() {
        val plan = corpus().plan(g.sequence, null)
        val tag = plan.packs[0].release
        val release = FakeGithub.Release(77, tag).also { fake.releases[tag] = it }
        release.assets += FakeGithub.Asset(78, plan.packs[0].name, ByteArray(10), state = "starter")
        corpus().upload(g.sequence, g.files, staging, null)
        val stored = fake.releases.getValue(tag).assets.single { it.name == plan.packs[0].name }
        assertEquals(plan.packs[0].size, stored.bytes.size.toLong())
        assertNotEquals(78L, stored.id)
    }

    @Test
    fun anUploadOverTheCapIsRefusedBeforeAnyPost() {
        val e = assertFailsWith<GithubRefused> { corpus().upload(g.sequence, g.files, staging, capBytes = 10_000) }
        assertTrue("cap" in e.message!!, e.message)
        assertEquals(emptyList(), fake.apiRequests.filter { it.method != "GET" })
        assertEquals(emptyList(), fake.apiRequests, "not even the repository was asked")
    }

    @Test
    fun cancellingBetweenPacksKeepsTheFinishedOnes() {
        var n = 0
        assertFailsWith<GithubInterrupted> { corpus().upload(g.sequence, g.files, staging, null, isCancelled = { n++ >= 2 }) }
        assertEquals(2, assetCount())
        assertEquals(emptyList(), catalogue())
    }

    @Test
    fun aStoppedDownloadContinuesToo() {
        corpus().upload(g.sequence, g.files, staging, null)
        val packDir = Generated.tmp().resolve("packs")
        val frames = Generated.tmp().resolve("frames")
        fake.cutDownloadAt = 500
        assertFailsWith<GithubInterrupted> { corpus().fetchCase(g.sequence.id, 1, 100, packDir, frames) }
        assertEquals(emptyList(), Files.list(packDir).use { it.toList() }, "the interrupted .part file is discarded")
        val r = corpus().fetchCase(g.sequence.id, 1, 100, packDir, frames)
        assertEquals(corpus().plan(g.sequence, null).packCount, r.packsDownloaded)
        assertEquals(100, r.frames.size)
    }
}
