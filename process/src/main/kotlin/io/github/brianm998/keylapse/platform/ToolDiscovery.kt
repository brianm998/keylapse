package io.github.brianm998.keylapse.platform

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/** What discovery needs from the machine; tests inject a fake. */
interface ToolEnvironment {
    fun isExecutableFile(path: Path): Boolean

    /** The first [max] bytes of the file, or null if unreadable. */
    fun readHead(path: Path, max: Int): ByteArray?

    /** Runs the program and returns exit code and combined output, or null if it did not start or timed out. */
    fun run(path: Path, args: List<String>): ProbeOutput?
}

data class ProbeOutput(val exitCode: Int, val text: String)

object RealToolEnvironment : ToolEnvironment {
    override fun isExecutableFile(path: Path) = Files.isRegularFile(path) && Files.isExecutable(path)

    override fun readHead(path: Path, max: Int): ByteArray? = try {
        Files.newInputStream(path).use { it.readNBytes(max) }
    } catch (e: java.io.IOException) {
        null
    }

    override fun run(path: Path, args: List<String>): ProbeOutput? = try {
        val p = ProcessBuilder(listOf(path.toString()) + args).redirectErrorStream(true).start()
        p.outputStream.close()
        val text = p.inputStream.readNBytes(64 * 1024).toString(Charsets.UTF_8)
        if (!p.waitFor(15, TimeUnit.SECONDS)) {
            p.destroyForcibly()
            null
        } else {
            ProbeOutput(p.exitValue(), text)
        }
    } catch (e: java.io.IOException) {
        null
    }
}

enum class ToolSource { USER_PATH, BUNDLED, PATH, USUAL_PLACE }

sealed interface ToolResult {
    val tool: Tool

    data class Found(
        override val tool: Tool,
        val path: Path,
        val version: String,
        val architectures: Set<CpuArch>,
        val source: ToolSource,
        /** True on a Mac for a program that only has x86_64 code. Scripts are never flagged. */
        val intelOnly: Boolean,
    ) : ToolResult

    data class Missing(override val tool: Tool, val searched: List<Path>) : ToolResult
    data class Broken(override val tool: Tool, val path: Path, val reason: String) : ToolResult
}

class ToolDiscovery(
    private val os: OperatingSystem,
    private val locator: ToolLocator,
    private val env: ToolEnvironment = RealToolEnvironment,
    private val bundled: Path? = null,
) {
    /**
     * Looks in [userPath] (a program file, or a folder holding it), then the bundle, the folders of
     * [pathVariable], then the usual places. A user-set program that exists but does not work
     * is reported as broken rather than silently replaced.
     */
    fun find(tool: Tool, userPath: Path? = null, pathVariable: String? = null): ToolResult {
        val searched = ArrayList<Path>()
        val names = locator.executableNames(tool)

        fun candidates(dirs: List<Path>) = dirs.flatMap { d -> names.map { d.resolve(it) } }

        val stages = buildList {
            if (userPath != null) {
                add(ToolSource.USER_PATH to (listOf(userPath) + candidates(listOf(userPath))))
            }
            if (bundled != null && tool != Tool.RAWTHERAPEE) {
                add(ToolSource.BUNDLED to candidates(listOf(bundled)))
            }
            val pathDirs = pathVariable.orEmpty().split(locator.pathSeparator)
                .filter { it.isNotBlank() }.map { Path.of(it.trim().trim('"')) }
            add(ToolSource.PATH to candidates(pathDirs))
            add(ToolSource.USUAL_PLACE to candidates(locator.usualDirs(tool)))
        }
        var firstBroken: ToolResult.Broken? = null
        for ((source, paths) in stages) {
            for (p in paths) {
                searched.add(p)
                if (!env.isExecutableFile(p)) continue
                when (val r = probe(tool, p, source)) {
                    is ToolResult.Found -> return r
                    is ToolResult.Broken -> {
                        if (source == ToolSource.USER_PATH) return r
                        if (firstBroken == null) firstBroken = r
                    }
                    else -> {}
                }
            }
        }
        return firstBroken ?: ToolResult.Missing(tool, searched)
    }

    fun findAll(userPaths: Map<Tool, Path> = emptyMap(), pathVariable: String? = null): List<ToolResult> =
        Tool.entries.map { find(it, userPaths[it], pathVariable) }

    private fun probe(tool: Tool, path: Path, source: ToolSource): ToolResult {
        val head = env.readHead(path, HEAD_BYTES) ?: return ToolResult.Broken(tool, path, "cannot read file")
        val archs = ExecutableHeader.architectures(head)
            ?: return ToolResult.Broken(tool, path, "not a recognised program file")
        val out = env.run(path, tool.versionArgs)
            ?: return ToolResult.Broken(tool, path, "did not start or did not finish")
        if (out.exitCode != 0) return ToolResult.Broken(tool, path, "version check exited with ${out.exitCode}")
        val version = parseVersion(out.text) ?: return ToolResult.Broken(tool, path, "no version in output")
        val intel = os == OperatingSystem.MACOS && archs == setOf(CpuArch.X86_64)
        return ToolResult.Found(tool, path, version, archs, source, intel)
    }

    companion object {
        const val HEAD_BYTES = 4096
        private val VERSION = Regex("""\d+(\.\d+)+""")

        fun parseVersion(text: String): String? {
            val line = text.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() } ?: return null
            return VERSION.find(line)?.value ?: line.take(80)
        }
    }
}
