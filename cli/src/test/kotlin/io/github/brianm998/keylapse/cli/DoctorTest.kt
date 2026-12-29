package io.github.brianm998.keylapse.cli

import io.github.brianm998.keylapse.platform.CpuArch
import io.github.brianm998.keylapse.platform.OperatingSystem
import io.github.brianm998.keylapse.platform.Tool
import io.github.brianm998.keylapse.platform.ToolResult
import io.github.brianm998.keylapse.platform.ToolSource
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DoctorTest {
    private val home = Path.of("/Users/someone")
    private val arm = JavaInfo("21.0.5", "aarch64", "/Users/someone/jdk")

    private fun found(t: Tool, intel: Boolean = false) = ToolResult.Found(
        t, home.resolve("bin").resolve(t.baseName), "1.2.3",
        setOf(if (intel) CpuArch.X86_64 else CpuArch.ARM64), ToolSource.PATH, intel,
    )

    private fun all() = Tool.entries.map { found(it) }

    private fun run(results: List<ToolResult>, java: JavaInfo = arm, args: List<String> = listOf("doctor")): Pair<Int, String> {
        val out = StringBuilder()
        val code = runCli(
            args, out = { out.appendLine(it) }, err = { out.appendLine(it) },
            command = buildCli(DoctorCommand({ DoctorInput(OperatingSystem.MACOS, home, results, java) }, { out.appendLine(it) })),
        )
        return code to out.toString()
    }

    @Test fun reportsBundledProgram() {
        val (_, text) = run(listOf(found(Tool.FFMPEG).copy(source = ToolSource.BUNDLED)))
        assertTrue(text.contains("~/bin/ffmpeg"))
        assertTrue(text.contains("version 1.2.3, arm64, BUNDLED"))
    }

    @Test fun allFound() {
        val (code, text) = run(all())
        assertEquals(0, code)
        for (t in Tool.entries) assertTrue(text.contains(t.id), t.id)
        assertTrue(text.contains("~/bin/ffmpeg"))
        assertTrue(text.contains("version 1.2.3, arm64"))
        assertFalse(text.contains("/Users/someone"))
        assertFalse(text.contains("WARNING"))
    }

    @Test fun adobeIsListedAsOptionalAndNeverFails() {
        val adobe = listOf(
            io.github.brianm998.keylapse.engine.adobe.AdobeLookupResult.NotInstalled(io.github.brianm998.keylapse.engine.AdobeProgram.DNG_CONVERTER, listOf("Spotlight")),
            io.github.brianm998.keylapse.engine.adobe.AdobeLookupResult.Unsupported(io.github.brianm998.keylapse.engine.AdobeProgram.PHOTOSHOP, "not available on this system"),
        )
        val text = DoctorFormatter.format(DoctorInput(OperatingSystem.LINUX, home, all(), arm, adobe))
        assertEquals(0, text.exitCode)
        assertTrue(text.text.contains("Adobe DNG Converter: not found (optional)"))
        assertTrue(text.text.contains("Adobe Photoshop: not available on this system (optional)"))
    }

    @Test fun oneMissing() {
        val r = all().map { if (it.tool == Tool.EXIFTOOL) ToolResult.Missing(Tool.EXIFTOOL, emptyList()) else it }
        val (code, text) = run(r)
        assertEquals(1, code)
        assertTrue(text.contains("MISSING  ExifTool: not found."))
        assertTrue(text.contains("brew install exiftool"))
    }

    @Test fun oneBroken() {
        val r = all().map { if (it.tool == Tool.FFPROBE) ToolResult.Broken(Tool.FFPROBE, home.resolve("bin/ffprobe"), "version check exited with 1") else it }
        val (code, text) = run(r)
        assertEquals(1, code)
        assertTrue(text.contains("BROKEN   ffprobe: ~/bin/ffprobe version check exited with 1."))
    }

    @Test fun intelBuildIsWarningOnly() {
        val r = all().map { if (it.tool == Tool.FFMPEG) found(Tool.FFMPEG, intel = true) else it }
        val (code, text) = run(r, java = JavaInfo("21", "x86_64", "/opt/jdk"))
        assertEquals(0, code)
        assertTrue(text.contains("WARNING  FFmpeg is an Intel build"))
        assertTrue(text.contains("The Java running Keylapse is an Intel build"))
    }

    @Test fun unknownCommandAndOptionExitTwo() {
        for (args in listOf(listOf("bogus"), listOf("doctor", "--bogus"), listOf("--bogus"))) {
            val (code, text) = run(all(), args = args)
            assertEquals(2, code, args.toString())
            assertTrue(text.contains("Usage"), text)
        }
    }

    @Test fun shortenOnlyInsideHome() {
        assertEquals("~", DoctorFormatter.shorten(home, home))
        // Absolute includes a drive letter on Windows.
        val outside = Path.of("/usr/bin/x").toAbsolutePath()
        assertEquals(outside.toString(), DoctorFormatter.shorten(outside, home))
    }
}
