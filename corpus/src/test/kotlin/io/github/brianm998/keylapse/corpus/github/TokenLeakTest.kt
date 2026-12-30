package io.github.brianm998.keylapse.corpus.github

import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TokenLeakTest {
    private val token = "ghp_LEAKCHECK_9f8e7d6c5b4a39281706" // mason:allow-secret
    private val fake = FakeGithub(token = token)

    @AfterTest
    fun stop() = fake.stop()

    private fun chain(t: Throwable): List<Throwable> = generateSequence(t) { it.cause }.toList()

    @Test
    fun theTokenAppearsOnlyInTheAuthorizationHeaderToTheApiOrigin() {
        val texts = ArrayList<String>()
        val g = Generated.sequence(Generated.tmp().resolve("src"), 60)
        val corpus = GithubCorpus(fake.client(), "alice/keylapse-corpus", Generated.SMALL_PLANNER)
        fun failure(block: () -> Unit) {
            val e = runCatching(block).exceptionOrNull() ?: error("expected a failure")
            chain(e).forEach { texts += it.toString(); texts += it.message.orEmpty(); texts += it.stackTraceToString().lineSequence().first() }
        }
        val progress = { s: String -> texts += s }

        failure { fake.client("wrong-token").request("GET", "/repos/alice/keylapse-corpus") }
        fake.intercept = { Reply(429, mapOf("x-ratelimit-reset" to "1800000000", "retry-after" to "5")) }
        failure { fake.client().request("GET", "/x") }
        fake.intercept = { null }
        fake.isPrivate = false
        failure { corpus.upload(g.sequence, g.files, Generated.tmp(), null) }
        fake.isPrivate = true
        fake.cutUploadAfter = 1
        failure { corpus.upload(g.sequence, g.files, Generated.tmp(), null, progress = progress) }
        fake.cutUploadAfter = null
        corpus.upload(g.sequence, g.files, Generated.tmp(), null, progress = progress)
        fake.cutDownloadAt = 200
        failure { corpus.fetchCase(g.sequence.id, 1, 60, Generated.tmp(), Generated.tmp(), progress = progress) }
        corpus.fetchCase(g.sequence.id, 1, 60, Generated.tmp(), Generated.tmp(), progress = progress)
        texts += fake.client().toString()
        texts += GithubConfig(GithubToken(token), "alice/x").toString()
        texts += GithubToken(token).toString()

        assertTrue(texts.size > 10)
        texts.forEach { assertFalse(token in it, "the token is in: $it") }

        assertTrue(fake.apiRequests.size > 20)
        for (r in fake.apiRequests.filter { it.header("authorization") != "Bearer wrong-token" }) {
            assertEquals("Bearer $token", r.header("authorization"), "an API request without the token: ${r.method} ${r.path}")
            assertFalse(token in r.uri.toString())
            assertFalse(token in (r.headers - "authorization").toString(), "token in a header other than Authorization")
        }
        // the file storage is another origin: it gets requests, none with the token anywhere
        assertTrue(fake.storageRequests.isNotEmpty())
        for (r in fake.storageRequests) {
            assertEquals(null, r.header("authorization"))
            assertFalse(token in r.everything())
        }
    }
}
