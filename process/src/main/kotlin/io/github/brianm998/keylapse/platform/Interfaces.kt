package io.github.brianm998.keylapse.platform

import java.nio.file.Path

/** The external programs Keylapse runs. Names and version flags are data. */
enum class Tool(val id: String, val baseName: String, val versionArgs: List<String>, val scriptLike: Boolean = false) {
    // Without arguments rawtherapee-cli prints its banner and exits 0 (5.13 on a Mac). Its "-v" and "--version"
    // print the banner too but exit 255 and 2, which discovery rightly reads as a failure.
    RAWTHERAPEE("RawTherapee", "rawtherapee-cli", emptyList()),
    EXIFTOOL("ExifTool", "exiftool", listOf("-ver"), scriptLike = true),
    FFMPEG("FFmpeg", "ffmpeg", listOf("-version")),
    FFPROBE("ffprobe", "ffprobe", listOf("-version")),
}

/** Where to look for programs on one system. */
interface ToolLocator {
    /** File names to try for a tool, in order. */
    fun executableNames(tool: Tool): List<String>

    /** Usual install folders for a tool, in order. */
    fun usualDirs(tool: Tool): List<Path>

    /** The PATH separator. */
    val pathSeparator: String
}

interface AppDirs {
    /** Settings and other data that must be kept. */
    val dataDir: Path

    /** Data that can be rebuilt, such as previews. */
    val cacheDir: Path

    /** User-edited configuration shared with the command line tools: `~/.config/keylapse` on every system. */
    val configDir: Path
        get() = Path.of(System.getProperty("user.home"), ".config", "keylapse")
}

interface DiskSpace {
    /** Free bytes on the volume holding [path] (or its nearest existing parent), or null if unknown. */
    fun freeBytes(path: Path): Long?
}

enum class CloneMethod { CLONED, COPIED }

interface FileCloner {
    /**
     * Copies [source] to [target], as a copy-on-write clone when the system and volume allow it,
     * otherwise as an ordinary copy. Throws [SourceFolderViolation] if [target] is inside a
     * source folder. Never overwrites an existing target.
     */
    fun clone(source: Path, target: Path): CloneMethod
}

/** Runs a program with an argument list and reports its exit code (null if it could not start). */
fun interface CommandRunner {
    fun run(command: List<String>): Int?
}

/**
 * Opens a finished file in the system's default program, or shows it in the file manager.
 * Each returns null when the request was handed over, or the reason it failed, in words for the user.
 * Paths are made absolute. Neither waits for the viewer to close.
 */
interface FileOpener {
    fun open(path: Path): String?

    fun reveal(path: Path): String?

    /** The words on the button that calls [reveal]. */
    val revealLabel: String
}

/** Starts a program with an argument list, never a shell string. Null when it started, else the reason. */
fun interface ProgramLauncher {
    /**
     * Does not wait for the program to end, since a viewer may stay open. A program that ends within a moment with
     * a non-zero code is a failure only when [trustExit] is set; Windows Explorer exits non-zero when it works.
     */
    fun launch(command: List<String>, trustExit: Boolean): String?
}

/** The system's own "open with the default program" call (`java.awt.Desktop` on Windows). True when it was handed over. */
fun interface DesktopOpener {
    fun open(file: java.io.File): Boolean
}
