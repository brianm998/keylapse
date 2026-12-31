package io.github.brianm998.keylapse.cli

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals

class VersionTest {
    @Test
    fun `the command version is the VERSION file at the repository root`() {
        var dir: Path? = Path.of("").toAbsolutePath()
        while (dir != null && !Files.exists(dir.resolve("VERSION"))) dir = dir.parent
        val expected = Files.readAllLines(dir!!.resolve("VERSION")).first().trim()
        assertEquals(expected, VERSION)
    }
}
