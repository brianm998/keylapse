package io.github.brianm998.keylapse.corpus.github

import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class GithubClientTest {
    private val fake = FakeGithub()

    @AfterTest
    fun stop() = fake.stop()

    private fun message(block: () -> Unit): String = assertFailsWith<GithubRefused> { block() }.message!!

    @Test
    fun anExpiredTokenGivesItsOwnMessage() {
        val m = message { fake.client("some-other-token").request("GET", "/repos/alice/keylapse-corpus") }
        assertTrue("expired or been revoked" in m, m)
    }

    @Test
    fun missingRightsAndHiddenRepositoriesGiveTheRightsMessage() {
        fake.intercept = { Reply(403, body = """{"message":"Resource not accessible"}""") }
        val m403 = message { fake.client().request("GET", "/repos/alice/keylapse-corpus") }
        fake.intercept = { null }
        val m404 = message { fake.client().request("GET", "/repos/alice/other") }
        assertTrue("lacks rights" in m403 && "lacks rights" in m404, "$m403 / $m404")
    }

    @Test
    fun rateLimitsGiveTheirOwnMessageWithTheResetTime() {
        fake.intercept = { Reply(429, mapOf("retry-after" to "90")) }
        val m429 = message { fake.client().request("GET", "/x") }
        assertTrue("rate limit" in m429 && "90 seconds" in m429, m429)
        fake.intercept = { Reply(403, mapOf("x-ratelimit-remaining" to "0", "x-ratelimit-reset" to "1800000000")) }
        val m403 = message { fake.client().request("GET", "/x") }
        assertTrue("rate limit" in m403 && "2027-01-15" in m403, m403)
    }

    @Test
    fun aPublicRepositoryIsRefusedBeforeAnyPost() {
        fake.isPrivate = false
        val g = Generated.sequence(Generated.tmp().resolve("src"), 20)
        val corpus = GithubCorpus(fake.client(), "alice/keylapse-corpus", Generated.SMALL_PLANNER)
        val m = message { corpus.upload(g.sequence, g.files, Generated.tmp(), null) }
        assertTrue("public" in m, m)
        assertEquals(emptyList(), fake.apiRequests.filter { it.method != "GET" })
    }

    @Test
    fun aRepositoryThatDoesNotSayItIsPrivateIsRefused() {
        fake.intercept = { if (it.path == "/repos/alice/keylapse-corpus") Reply(200, body = "{}") else null }
        val g = Generated.sequence(Generated.tmp().resolve("src"), 20)
        val m = message { GithubCorpus(fake.client(), "alice/keylapse-corpus", Generated.SMALL_PLANNER).upload(g.sequence, g.files, Generated.tmp(), null) }
        assertTrue("did not say" in m, m)
        assertEquals(emptyList(), fake.apiRequests.filter { it.method != "GET" })
    }

    @Test
    fun redirectLoopsStopAfterTheLimit() {
        fake.intercept = { Reply(302, mapOf("Location" to "/loop")) }
        val m = message { fake.client().request("GET", "/loop") }
        assertTrue("redirected more than ${GithubClient.MAX_REDIRECTS}" in m, m)
        assertEquals(GithubClient.MAX_REDIRECTS + 1, fake.apiRequests.size)
    }

    @Test
    fun aRefusalFromTheFileServerIsNotBlamedOnTheToken() {
        fake.intercept = { if (it.path.startsWith("/repos/alice/keylapse-corpus/releases/assets/")) Reply(302, mapOf("Location" to "${fake.storageUri}/blob/999")) else null }
        val m = message { fake.client().download("/repos/alice/keylapse-corpus/releases/assets/1", Generated.tmp().resolve("x")) }
        assertTrue("file server" in m, m)
    }

    @Test
    fun aBareRepositoryNameIsResolvedThroughTheAccount() {
        assertEquals("alice/keylapse-corpus", GithubCorpus.resolveRepository(fake.client(), "keylapse-corpus"))
        assertEquals("bob/x", GithubCorpus.resolveRepository(fake.client(), "bob/x"))
    }
}
