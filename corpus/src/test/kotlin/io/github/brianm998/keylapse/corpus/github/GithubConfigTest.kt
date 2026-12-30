package io.github.brianm998.keylapse.corpus.github

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class GithubConfigTest {
    @Test
    fun environmentBeatsFileAndFileFillsTheRest() {
        val dir = Generated.tmp()
        val file = dir.resolve("github.env")
        Files.writeString(file, "# comment\nexport KEYLAPSE_CORPUS_TOKEN=\"from-file\"\nKEYLAPSE_CORPUS_REPO=bob/other\nGITHUB_TOKEN=unrelated\n")
        val both = GithubConfig.load(mapOf("KEYLAPSE_CORPUS_TOKEN" to "from-env"), file)
        assertEquals("bob/other", both.repository)
        assertEquals("from-env", both.token.reveal())
        assertEquals("from-file", GithubConfig.load(emptyMap(), file).token.reveal())
    }

    @Test
    fun anOlderGithubTokenLineInTheFileIsUsedLast() {
        val dir = Generated.tmp()
        val file = dir.resolve("github.env")
        Files.writeString(file, "GITHUB_TOKEN=old-name\n")
        assertEquals("old-name", GithubConfig.load(emptyMap(), file).token.reveal())
        assertEquals("from-env", GithubConfig.load(mapOf("KEYLAPSE_CORPUS_TOKEN" to "from-env"), file).token.reveal())
        Files.writeString(file, "GITHUB_TOKEN=old-name\nKEYLAPSE_CORPUS_TOKEN=new-name\n")
        assertEquals("new-name", GithubConfig.load(emptyMap(), file).token.reveal())
    }

    @Test
    fun repositoryDefaultsAndMissingTokenNamesTheVariableOnly() {
        assertEquals("keylapse-corpus", GithubConfig.load(mapOf("KEYLAPSE_CORPUS_TOKEN" to "t0k3n"), null).repository)
        val e = assertFailsWith<GithubRefused> { GithubConfig.load(emptyMap(), Generated.tmp().resolve("none.env")) }
        assertTrue("KEYLAPSE_CORPUS_TOKEN" in e.message!!)
    }

    @Test
    fun tokenPrintsAsMaskAndBadTokensAreRefusedWithoutEchoing() {
        val c = GithubConfig(GithubToken("secret-value"), "a/b")
        assertFalse("secret-value" in c.toString() || "secret-value" in c.token.toString())
        val e = assertFailsWith<GithubRefused> { GithubToken("bad value\nX: y") }
        assertFalse("bad value" in e.message!!)
    }
}
