package io.github.brianm998.keylapse.cli

import io.github.brianm998.keylapse.engine.adobe.AdobeApps
import io.github.brianm998.keylapse.engine.adobe.AdobeLookupResult
import io.github.brianm998.keylapse.engine.adobe.Readiness
import io.github.brianm998.keylapse.platform.CpuArch
import io.github.brianm998.keylapse.platform.OperatingSystem
import io.github.brianm998.keylapse.platform.Tool
import io.github.brianm998.keylapse.platform.ToolResult
import java.nio.file.Path

/** What the doctor knows about the Java running Keylapse. */
data class JavaInfo(val version: String, val arch: String, val home: String) {
    fun isIntel(): Boolean = arch.lowercase() in setOf("x86_64", "amd64", "x64")
}

/** Everything the report is built from, so tests can fake discovery. */
data class DoctorInput(
    val os: OperatingSystem,
    val home: Path,
    val results: List<ToolResult>,
    val java: JavaInfo,
    val adobe: List<AdobeLookupResult> = emptyList(),
)

data class DoctorReport(val text: String, val exitCode: Int)

/** Formats discovery results as text. Does no discovery itself. */
object DoctorFormatter {
    fun format(input: DoctorInput): DoctorReport {
        val lines = ArrayList<String>()
        var problems = 0
        var warnings = 0
        lines += "Keylapse doctor"
        lines += ""
        for (r in input.results) {
            when (r) {
                is ToolResult.Found -> {
                    val intel = r.intelOnly
                    lines += "OK       ${r.tool.id}: ${shorten(r.path, input.home)}"
                    lines += "         version ${r.version}, ${archText(r.architectures)}, ${r.source}"
                    if (intel) {
                        warnings++
                        lines += "WARNING  ${r.tool.id} is an Intel build. Install the Apple silicon build: ${whereToGet(r.tool, input.os)}"
                    }
                }
                is ToolResult.Missing -> {
                    problems++
                    lines += "MISSING  ${r.tool.id}: not found."
                    lines += "         Get it: ${whereToGet(r.tool, input.os)}"
                }
                is ToolResult.Broken -> {
                    problems++
                    lines += "BROKEN   ${r.tool.id}: ${shorten(r.path, input.home)} ${r.reason}."
                    lines += "         Reinstall it: ${whereToGet(r.tool, input.os)}"
                }
            }
        }
        lines += ""
        lines += "Optional (Adobe):"
        for (r in input.adobe) adobeLines(r, input.home, lines)
        for (w in AdobeApps.cameraRawWarnings(input.adobe)) {
            warnings++
            lines += "WARNING  $w"
        }
        lines += ""
        val java = input.java
        lines += "Java: ${java.version}, ${java.arch}, ${shorten(Path.of(java.home), input.home)}"
        if (input.os == OperatingSystem.MACOS && java.isIntel()) {
            warnings++
            lines += "WARNING  The Java running Keylapse is an Intel build. Install an Apple silicon JDK 21."
        }
        lines += ""
        lines += when {
            problems > 0 -> "$problems problem(s) found. Fix them before rendering."
            warnings > 0 -> "All tools are usable, with $warnings warning(s)."
            else -> "All tools are usable."
        }
        return DoctorReport(lines.joinToString("\n"), if (problems > 0) 1 else 0)
    }

    private fun adobeLines(r: AdobeLookupResult, home: Path, lines: MutableList<String>) {
        val name = AdobeApps.label(r.program)
        when (r) {
            is AdobeLookupResult.Found -> {
                val s = r.selected
                lines += "OK       $name: ${shorten(s.app, home)} (optional)"
                lines += "         version ${s.version}" + (s.cameraRaw?.let { ", Camera Raw $it" } ?: "")
                if (r.installs.size > 1) {
                    lines += "         ${r.installs.size} versions found: " + r.installs.joinToString(", ") { it.version } +
                        ". The newest is used unless you choose another."
                }
                if (r.readiness == Readiness.INSTALLED_NOT_PROVEN) {
                    lines += "         installed, not yet proven: a test render must pass before it is used."
                }
            }
            is AdobeLookupResult.NotInstalled ->
                lines += "NONE     $name: not found (optional). Looked in ${r.searched.joinToString(", ")}."
            is AdobeLookupResult.Unsupported ->
                lines += "NONE     $name: ${r.reason} (optional)."
        }
    }

    /** Replaces the user's home folder with `~`. */
    fun shorten(path: Path, home: Path): String {
        val p = path.toAbsolutePath().normalize()
        val h = home.toAbsolutePath().normalize()
        if (p == h) return "~"
        if (!p.startsWith(h)) return p.toString()
        return "~/" + h.relativize(p).joinToString("/") { it.toString() }
    }

    private fun archText(a: Set<CpuArch>): String = when {
        a == setOf(CpuArch.NEUTRAL) -> "script (any processor)"
        else -> a.joinToString(" + ") {
            when (it) {
                CpuArch.X86_64 -> "x86_64 (Intel)"
                CpuArch.ARM64 -> "arm64"
                CpuArch.X86 -> "x86 (32-bit)"
                CpuArch.NEUTRAL -> "script"
                CpuArch.OTHER -> "other"
            }
        }
    }

    fun whereToGet(tool: Tool, os: OperatingSystem): String = when (tool) {
        Tool.RAWTHERAPEE -> when (os) {
            OperatingSystem.MACOS -> "download RawTherapee from https://rawtherapee.com/downloads/ (Apple silicon build)"
            OperatingSystem.LINUX -> "install the rawtherapee package (for example sudo apt install rawtherapee), or see https://rawtherapee.com/downloads/"
            OperatingSystem.WINDOWS -> "download RawTherapee from https://rawtherapee.com/downloads/"
        }
        Tool.EXIFTOOL -> when (os) {
            OperatingSystem.MACOS -> "brew install exiftool, or https://exiftool.org/"
            OperatingSystem.LINUX -> "install libimage-exiftool-perl (sudo apt install libimage-exiftool-perl), or https://exiftool.org/"
            OperatingSystem.WINDOWS -> "download the Windows executable from https://exiftool.org/"
        }
        Tool.FFMPEG, Tool.FFPROBE -> when (os) {
            OperatingSystem.MACOS -> "brew install ffmpeg (includes ffprobe), or https://ffmpeg.org/download.html"
            OperatingSystem.LINUX -> "install the ffmpeg package (sudo apt install ffmpeg), or https://ffmpeg.org/download.html"
            OperatingSystem.WINDOWS -> "download FFmpeg from https://ffmpeg.org/download.html and put ffmpeg.exe and ffprobe.exe on PATH"
        }
    }
}
