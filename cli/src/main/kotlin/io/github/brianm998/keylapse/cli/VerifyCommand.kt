package io.github.brianm998.keylapse.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.options.option
import io.github.brianm998.keylapse.engine.Detection
import io.github.brianm998.keylapse.engine.finalsRef
import io.github.brianm998.keylapse.metadata.FolderImport
import io.github.brianm998.keylapse.project.WorkingFolder
import io.github.brianm998.keylapse.verify.EngineChoice
import io.github.brianm998.keylapse.verify.VerificationStore
import kotlinx.coroutines.CancellationException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively

/** `keylapse verify <folder>`: runs the engine checks now, on request, and stores the result for this machine. */
class VerifyCommand(
    private val wiring: () -> Wiring = ::realWiring,
    private val print: (String) -> Unit = ::println,
    private val printError: (String) -> Unit = { System.err.println(it) },
) : CliktCommand(name = "verify") {
    override fun help(context: Context) =
        "Check an engine on this machine: 16-bit output, working settings and preview match. The result is stored; a render uses it."

    private val folder by argument(help = "Folder with the raw files. The first frame is used as the sample. It is only read, never changed.")
    private val engine by option("--engine", help = "rawtherapee or adobe. Default: chosen from what is installed and checked on this machine.")
    private val finals by option(
        "--finals",
        help = "The program that makes the Adobe engine's finals: photoshop or lightroom. Lightroom Classic is new and still being tested: quit it first, " +
            "and leave it alone until the check has finished; your own catalog is opened again at the end. Default: chosen from what is installed and checked.",
    )
    private val workDir by option("--work-dir", help = "Folder for working files. Default: the cache folder. Must be outside the source folder.")

    @OptIn(ExperimentalPathApi::class)
    override fun run() {
        val code = runStoppable {
            try {
                verify()
            } catch (e: InputError) {
                printError("Error: ${e.message}")
                EXIT_USAGE
            } catch (e: WiringException) {
                printError("Error: ${e.message}")
                EXIT_FAILED
            } catch (e: CancellationException) {
                printError("Cancelled. Nothing was stored.")
                EXIT_CANCELLED
            } catch (e: Exception) {
                printError("Error: ${e.message ?: e.javaClass.simpleName}")
                EXIT_FAILED
            }
        }
        if (code != EXIT_OK) throw ProgramResult(code)
    }

    @OptIn(ExperimentalPathApi::class)
    private suspend fun verify(): Int {
        val requested = engine?.let(::parseEngine)
        val program = finals?.let(::parseFinals)
        val source = RenderRunner.checkFolder(Path.of(folder))
        val wiring = wiring()
        val store = VerificationStore(wiring.verificationFolder)
        val selected = selectEngine(wiring, store, requested, program)
        val work = WorkingFolder.create(workDir?.let { Path.of(it) } ?: wiring.defaultWorkBase, "verify", source)
        val directory = work.finals.resolve("verify")
        try {
            val imported = FolderImport.import(source, wiring.metadata(work.settings))
            if (imported.sequence.size == 0) throw InputError("No raw files could be read directly in $source.")
            val sample = source.resolve(imported.sequence.frame(1).fileName)
            val probe = selected.engineFor(directory)
            val installed = when (val d = probe.detect()) {
                is Detection.Installed -> d
                Detection.NotInstalled -> throw WiringException("The ${probe.id} engine is not installed. Run 'keylapse doctor'.")
                is Detection.Broken -> throw WiringException("The ${probe.id} engine does not work: ${d.reason}. Run 'keylapse doctor'.")
            }
            if (selected.eightBit) {
                print("${probe.id} ${installed.version}: only ${EngineChoice.EIGHT_BIT_LABEL} output is possible without Photoshop, so there is no 16-bit check to run.")
                return EXIT_OK
            }
            val maker = probe.finalsRef(installed.version)
            print("Checking ${maker.id} ${maker.version}: 16-bit output, working settings and preview match")
            val record = wiring.verifier(store).verify(probe, installed.version, sample)
            print("16-bit check: ${record.bitDepth}. ${record.bitDepthMessage}")
            print("Settings check: ${record.settings}. ${record.settingsMessage}")
            print("Preview match: ${record.previewMatch}. ${record.previewMatchMessage}")
            if (record.passed) {
                print("${maker.id} ${maker.version} passed and may be described as 16-bit on this machine.")
                return EXIT_OK
            }
            printError("${maker.id} ${maker.version} did not pass, so it is not called 16-bit. The result is stored.")
            return EXIT_FAILED
        } finally {
            try {
                if (Files.exists(directory)) directory.deleteRecursively()
            } catch (_: java.io.IOException) {
            }
        }
    }
}
