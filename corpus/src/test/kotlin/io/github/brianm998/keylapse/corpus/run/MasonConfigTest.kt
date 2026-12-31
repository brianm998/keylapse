package io.github.brianm998.keylapse.corpus.run

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Reads the repository's .mason/mason.toml as text: no corpus suite is in the ordinary path until the corpus has cases, and nothing starts Photoshop. */
class MasonConfigTest {
    private val text: String? = generateSequence(Path.of("").toAbsolutePath()) { it.parent }
        .map { it.resolve(".mason/mason.toml") }.firstOrNull { Files.isRegularFile(it) }?.let(Files::readString)

    private fun section(name: String): String {
        val t = text!!
        val start = t.indexOf("[$name]")
        assertTrue(start >= 0, "no [$name]")
        val end = Regex("""^\[""", RegexOption.MULTILINE).find(t, start + 1)?.range?.first ?: t.length
        return t.substring(start, end)
    }

    private fun lines(s: String) = s.lines().filterNot { it.trimStart().startsWith("#") }.joinToString("\n")

    @Test
    fun `corpus suites run only here, never start Photoshop and are red without a pass`() {
        if (text == null) return // not run from a checkout
        for (g in listOf("small", "medium", "long")) {
            val s = lines(section("suite.corpus-$g"))
            assertTrue(s.contains("remote = false"), s)
            assertTrue(s.contains("-Pkeylapse.corpus.group=$g"), s)
            assertTrue(s.contains("corpus-run = 1"), s)
            assertTrue(s.contains("min_tests = 1"), s)
            assertFalse(s.contains("photoshop", ignoreCase = true), s)
        }
    }

    @Test
    fun `an ordinary change names no corpus suite but corpus-small stays defined`() {
        if (text == null) return
        val impact = lines(text.substringAfter("[impact]"))
        val ordinary = lines(section("step.test")) + impact
        assertFalse(ordinary.contains("corpus-"))
        assertTrue(lines(section("suite.corpus-small")).contains("command"))
    }
}
