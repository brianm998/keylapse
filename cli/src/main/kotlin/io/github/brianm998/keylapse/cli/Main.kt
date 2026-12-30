package io.github.brianm998.keylapse.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.CliktError
import com.github.ajalt.clikt.core.PrintHelpMessage
import com.github.ajalt.clikt.core.PrintMessage
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.core.UsageError
import com.github.ajalt.clikt.core.parse
import com.github.ajalt.clikt.core.subcommands
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import kotlin.system.exitProcess

const val VERSION = "1.0.0"

/** Exit code for unknown commands and options. */
const val EXIT_USAGE = 2

/** The root command. Subcommands (`doctor`, `render`, `verify`, `corpus`) are added in [buildCli]. */
class KeylapseCommand : CliktCommand(name = "keylapse") {
    private val showVersion by option("--version", help = "Print the version and exit").flag()

    override val invokeWithoutSubcommand = true

    override fun help(context: com.github.ajalt.clikt.core.Context) = "Keylapse $VERSION: RAW time-lapse video with keyframed edits."

    override fun run() {
        if (showVersion) throw PrintMessage("keylapse $VERSION")
        if (currentContext.invokedSubcommand == null) throw PrintHelpMessage(currentContext)
    }
}

fun buildCli(doctor: DoctorCommand = DoctorCommand(), render: RenderCommand = RenderCommand(), verify: VerifyCommand = VerifyCommand(), corpus: CorpusCommand = CorpusCommand()): KeylapseCommand =
    KeylapseCommand().subcommands(doctor, render, verify, corpus)

/** Runs the command line and returns the exit code, writing to [out] and [err]. */
fun runCli(
    args: List<String>,
    out: (String) -> Unit = ::println,
    err: (String) -> Unit = { System.err.println(it) },
    command: KeylapseCommand = buildCli(),
): Int = try {
    command.parse(args)
    0
} catch (e: PrintHelpMessage) {
    out(e.context?.command?.getFormattedHelp() ?: "")
    0
} catch (e: PrintMessage) {
    out(e.message.orEmpty())
    0
} catch (e: ProgramResult) {
    e.statusCode
} catch (e: UsageError) {
    err(e.context?.command?.getFormattedHelp(e) ?: ("Error: " + e.message.orEmpty()))
    EXIT_USAGE
} catch (e: CliktError) {
    err(e.message.orEmpty())
    EXIT_USAGE
}

fun main(args: Array<String>) {
    exitProcess(runCli(args.toList(), out = { println(it) }))
}
