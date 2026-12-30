package io.github.brianm998.keylapse.app

import io.github.brianm998.keylapse.app.state.GithubEnvFile
import io.github.brianm998.keylapse.platform.OperatingSystem
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.*

class GithubEnvFileTest {
    private val os = OperatingSystem.fromName(System.getProperty("os.name"))
    private val posix = os != OperatingSystem.WINDOWS

    @Test
    fun createdOwnerOnly(@TempDir dir: Path) {
        val env = GithubEnvFile(dir.resolve("cfg"), os)
        assertFalse(env.hasKey())
        env.save("ghp_abc123")
        assertTrue(env.hasKey())
        assertEquals("KEYLAPSE_CORPUS_TOKEN=ghp_abc123\n", Files.readString(env.path))
        if (posix) assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(env.path)))
    }

    @Test
    fun existingFileKeepsOtherLines(@TempDir dir: Path) {
        val env = GithubEnvFile(dir, os)
        Files.writeString(env.path, "# mine\nA=1\nGITHUB_TOKEN=old\nB=two words\n")
        if (posix) Files.setPosixFilePermissions(env.path, PosixFilePermissions.fromString("rw-r--r--"))
        env.save("new1")
        assertEquals("# mine\nA=1\nB=two words\nKEYLAPSE_CORPUS_TOKEN=new1\n", Files.readString(env.path))
        if (posix) assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(env.path)))
        env.remove()
        assertEquals("# mine\nA=1\nB=two words\n", Files.readString(env.path))
        assertFalse(env.hasKey())
    }

    @Test
    fun anOlderKeyLineCountsAndIsReplacedByTheNewName(@TempDir dir: Path) {
        val env = GithubEnvFile(dir, os)
        Files.writeString(env.path, "GITHUB_TOKEN=old\n")
        assertTrue(env.hasKey())
        env.save("fresh")
        assertEquals("KEYLAPSE_CORPUS_TOKEN=fresh\n", Files.readString(env.path))
    }

    @Test
    fun failedWriteKeepsOldFile(@TempDir dir: Path) {
        val good = GithubEnvFile(dir, os)
        Files.writeString(good.path, "A=1\nGITHUB_TOKEN=old\n")
        val failing = GithubEnvFile(dir, os) { _, text -> throw IOException("cannot write $text") }
        val e = assertFailsWith<IOException> { failing.save("secretvalue") }
        assertFalse(e.message!!.contains("secretvalue"))
        assertEquals("A=1\nGITHUB_TOKEN=old\n", Files.readString(good.path))
        Files.list(dir).use { assertEquals(listOf("github.env"), it.map { p -> p.fileName.toString() }.toList()) }
    }

    @Test
    fun rejectsKeysThatBreakTheFile(@TempDir dir: Path) {
        val env = GithubEnvFile(dir, os)
        assertFailsWith<IllegalArgumentException> { env.save("a\nB=1") }
        assertFailsWith<IllegalArgumentException> { env.save("  ") }
        assertFalse(Files.exists(env.path))
    }

    @Test
    fun keyNeverLogged(@TempDir dir: Path) {
        val key = "ghp_TOPSECRET987"
        val out = ByteArrayOutputStream()
        val oldOut = System.out
        val oldErr = System.err
        val stream = PrintStream(out, true)
        System.setOut(stream)
        System.setErr(stream)
        val messages = StringBuilder()
        try {
            val env = GithubEnvFile(dir, os)
            env.save(key)
            env.remove()
            runCatching { GithubEnvFile(dir, os) { _, t -> throw IOException(t) }.save(key) }
                .onFailure { messages.append(it.message).append(it.cause?.message) }
            runCatching { env.save("bad $key") }.onFailure { messages.append(it.message) }
        } finally {
            System.setOut(oldOut)
            System.setErr(oldErr)
        }
        assertFalse(out.toString().contains(key))
        assertFalse(messages.toString().contains(key))
    }
}
