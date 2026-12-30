package io.github.brianm998.keylapse.corpus

import io.github.brianm998.keylapse.corpus.github.FakeGithub
import io.github.brianm998.keylapse.corpus.github.Generated
import io.github.brianm998.keylapse.corpus.github.GithubCorpus
import io.github.brianm998.keylapse.platform.DiskSpace
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CorpusPlanTest {
    private val fake = FakeGithub()

    @AfterTest
    fun stop() = fake.stop()

    private val g = Generated.sequence(Generated.tmp().resolve("src"), 20)
    private val corpus = GithubCorpus(fake.client(), "alice/keylapse-corpus", Generated.SMALL_PLANNER)
    private val root = Generated.tmp().resolve("corpus")

    private fun disk(free: Long?) = object : DiskSpace { override fun freeBytes(path: java.nio.file.Path): Long? = free }

    private fun uploaded() = corpus.upload(g.sequence, g.files, Generated.tmp(), null)

    /** Neither a pack nor a frame is requested: no release is read, no storage request is made. */
    private fun assertNothingDownloaded() {
        assertEquals(0, fake.storageRequests.size)
        assertEquals(0, fake.assetDownloads())
        assertTrue(fake.apiRequests.none { "/releases" in it.path }, fake.apiRequests.map { it.path }.toString())
    }

    @Test
    fun aCaseThatFitsIsListed() {
        uploaded()
        fake.apiRequests.clear()
        val r = CorpusPlan(corpus, disk(100L * 1024 * 1024 * 1024)).plan(root)
        assertEquals(listOf("seq-24mp-01:1-20"), r.cases.map { it.selector })
        assertTrue(r.warnings.isEmpty() && r.complete)
        assertNothingDownloaded()
    }

    @Test
    fun aCaseThatDoesNotFitIsLeftOutWithAWarningAndNothingIsDownloaded() {
        uploaded()
        fake.apiRequests.clear()
        val r = CorpusPlan(corpus, disk(1024L * 1024 * 1024)).plan(root)
        assertTrue(r.cases.isEmpty())
        assertEquals(1, r.warnings.size)
        assertTrue("left out before any download" in r.warnings.single() && "seq-24mp-01" in r.warnings.single())
        assertNothingDownloaded()
    }

    @Test
    fun unknownFreeSpaceLeavesTheCaseOut() {
        uploaded()
        val r = CorpusPlan(corpus, disk(null)).plan(root)
        assertFalse(r.cases.isNotEmpty())
        assertEquals(1, r.warnings.size)
    }

    @Test
    fun anEmptyCatalogueIsCompleteAndHasNoCases() {
        val r = CorpusPlan(corpus, disk(Long.MAX_VALUE)).plan(root)
        assertTrue(r.cases.isEmpty() && r.warnings.isEmpty() && r.complete)
    }

    @Test
    fun aSequenceOfAHundredFramesIsNotSmall() {
        val big = Generated.sequence(Generated.tmp().resolve("big"), 100)
        corpus.upload(big.sequence, big.files, Generated.tmp(), null)
        val r = CorpusPlan(corpus, disk(Long.MAX_VALUE)).plan(root)
        assertTrue(r.cases.isEmpty())
        assertTrue("not small" in r.warnings.single())
    }
}
