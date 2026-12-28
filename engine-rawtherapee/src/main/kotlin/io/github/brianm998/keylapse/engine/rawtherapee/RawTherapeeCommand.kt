package io.github.brianm998.keylapse.engine.rawtherapee

import io.github.brianm998.keylapse.platform.*
import io.github.brianm998.keylapse.process.*
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path
import kotlin.time.Duration.Companion.seconds

internal class RawTherapeeCommand(
    val directory: Path,
    private val program: (Path) -> List<String>,
) {
    val environment = mapOf(
        "RT_SETTINGS" to Files.createDirectory(directory.resolve("settings")).toString(),
        "RT_CACHE" to Files.createDirectory(directory.resolve("cache")).toString(),
    )

    fun arguments(path: Path, output: Path, preview: Boolean): List<String> =
        program(path) + listOf("-q", "-Y") +
            (if (preview) listOf("-f", "-j90") else listOf("-t", "-b16")) +
            listOf("-s", "-o", output.toString(), "-c")

    // ToolDiscovery's probe is synchronous. Use the same isolation and bounded runner as renders.
    val probe = object : ToolEnvironment by RealToolEnvironment {
        override fun run(path: Path, args: List<String>): ProbeOutput? = runBlocking {
            val spec = ProcessSpec(program(path.toAbsolutePath()) + args, directory, environment, totalTimeout = 15.seconds)
            val result = JobLog(directory.resolve("version.log"), tailLines = 200).use { log ->
                ProcessRunner().run(spec, log) { Verdict.Accepted }
            }
            val code = result.exitCode ?: return@runBlocking null
            val version = result.tail.firstNotNullOfOrNull { banner.find(it)?.groupValues?.get(1) }
            ProbeOutput(code, version.orEmpty())
        }
    }

    private val banner = Regex("""(?i)RawTherapee(?:,?\s+version)?\s+(\d+(?:\.\d+)+)""")
}
