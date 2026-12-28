package io.github.brianm998.keylapse.platform

import java.nio.file.Files
import java.nio.file.Path

/** Whether this system can look for application bundles at all. */
enum class AppLookupSupport { SUPPORTED, NOT_AVAILABLE, NOT_PROVEN }

/**
 * Finding installed applications by bundle ID, so callers never check the operating system.
 * Every method is safe to call on any system and returns empty or null when it cannot answer.
 */
interface AppLookup {
    val support: AppLookupSupport

    /** A sentence for the user when [support] is not [AppLookupSupport.SUPPORTED]. */
    val supportNote: String

    /** Application folders the system index (Spotlight) lists for [bundleId]; null if the index could not be asked. */
    fun indexed(bundleId: String): List<Path>?

    /** Application bundles in the usual install places, looking one folder level down as well. */
    fun usualApps(): List<Path>

    /** Application bundles in or directly below [dir]. */
    fun appsIn(dir: Path): List<Path>

    /** One string value from a property list file (text or binary), or null. */
    fun plistString(plist: Path, key: String): String?

    fun isApp(path: Path): Boolean
}

/** Linux and any system with nothing to look up. */
object UnavailableAppLookup : AppLookup {
    override val support = AppLookupSupport.NOT_AVAILABLE
    override val supportNote = "not available on this system"
    override fun indexed(bundleId: String): List<Path>? = null
    override fun usualApps(): List<Path> = emptyList()
    override fun appsIn(dir: Path): List<Path> = emptyList()
    override fun plistString(plist: Path, key: String): String? = null
    override fun isApp(path: Path) = false
}

object NotProvenAppLookup : AppLookup {
    override val support = AppLookupSupport.NOT_PROVEN
    override val supportNote = "not proven on Windows"
    override fun indexed(bundleId: String): List<Path>? = null
    override fun usualApps(): List<Path> = emptyList()
    override fun appsIn(dir: Path): List<Path> = emptyList()
    override fun plistString(plist: Path, key: String): String? = null
    override fun isApp(path: Path) = false
}

/** Runs a program with an argument list and returns exit code and output, or null if it did not start. */
fun interface OutputRunner {
    fun run(command: List<String>): ProbeOutput?
}

object ProcessOutputRunner : OutputRunner {
    override fun run(command: List<String>): ProbeOutput? =
        RealToolEnvironment.run(Path.of(command.first()), command.drop(1))
}

/**
 * macOS: `mdfind` for the Spotlight index, `plutil` for property lists. `plutil` reads binary
 * and text lists alike. All arguments are lists, never shell strings.
 */
class MacAppLookup(
    private val home: Path,
    private val runner: OutputRunner = ProcessOutputRunner,
    private val applicationDirs: List<Path> = listOf(Path.of("/Applications"), home.resolve("Applications")),
) : AppLookup {
    override val support = AppLookupSupport.SUPPORTED
    override val supportNote = ""

    override fun indexed(bundleId: String): List<Path>? {
        val out = runner.run(listOf(MDFIND, "kMDItemCFBundleIdentifier == '$bundleId'")) ?: return null
        if (out.exitCode != 0) return null
        return out.text.lines().map { it.trim() }.filter { it.endsWith(".app") }.map { Path.of(it) }
    }

    override fun usualApps(): List<Path> = applicationDirs.flatMap { appsIn(it) }

    override fun appsIn(dir: Path): List<Path> {
        if (!Files.isDirectory(dir)) return emptyList()
        val level1 = children(dir)
        return level1.filter { it.fileName.toString().endsWith(".app") } +
            level1.filter { Files.isDirectory(it) && !it.fileName.toString().endsWith(".app") }
                .flatMap { sub -> children(sub).filter { it.fileName.toString().endsWith(".app") } }
    }

    override fun plistString(plist: Path, key: String): String? {
        if (!Files.isRegularFile(plist)) return null
        val out = runner.run(listOf(PLUTIL, "-extract", key, "raw", "-o", "-", "--", plist.toString())) ?: return null
        if (out.exitCode != 0) return null
        return out.text.trim().ifEmpty { null }
    }

    override fun isApp(path: Path) = path.fileName?.toString()?.endsWith(".app") == true && Files.isDirectory(path)

    private fun children(dir: Path): List<Path> = try {
        Files.newDirectoryStream(dir).use { s -> s.sortedBy { it.toString() } }
    } catch (e: java.io.IOException) {
        emptyList()
    }

    companion object {
        const val MDFIND = "/usr/bin/mdfind"
        const val PLUTIL = "/usr/bin/plutil"
    }
}
