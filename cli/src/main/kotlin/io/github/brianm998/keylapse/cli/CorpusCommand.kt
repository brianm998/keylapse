package io.github.brianm998.keylapse.cli

import io.github.brianm998.keylapse.verify.isAutomatedRun
import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.core.subcommands
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.multiple
import com.github.ajalt.clikt.parameters.arguments.optional
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.int
import io.github.brianm998.keylapse.corpus.CorpusLocation
import io.github.brianm998.keylapse.corpus.CorpusManager
import io.github.brianm998.keylapse.corpus.CorpusPlan
import io.github.brianm998.keylapse.corpus.CorpusRefused
import io.github.brianm998.keylapse.corpus.CorpusStore
import io.github.brianm998.keylapse.corpus.RemovalPlan
import io.github.brianm998.keylapse.corpus.SequenceRow
import io.github.brianm998.keylapse.corpus.SideRemoval
import io.github.brianm998.keylapse.corpus.Stored
import io.github.brianm998.keylapse.core.corpus.SizeClass
import io.github.brianm998.keylapse.corpus.timing.RunTimes
import io.github.brianm998.keylapse.corpus.timing.TimingHistory
import io.github.brianm998.keylapse.corpus.run.CaseSelector
import io.github.brianm998.keylapse.corpus.run.CorpusRunner
import io.github.brianm998.keylapse.corpus.run.JUnitReport
import io.github.brianm998.keylapse.corpus.run.RunOptions
import io.github.brianm998.keylapse.corpus.run.TimeGroup
import io.github.brianm998.keylapse.corpus.github.GithubClient
import io.github.brianm998.keylapse.corpus.github.GithubConfig
import io.github.brianm998.keylapse.corpus.github.GithubCorpus
import io.github.brianm998.keylapse.corpus.github.GithubInterrupted
import io.github.brianm998.keylapse.corpus.github.GithubRefused
import io.github.brianm998.keylapse.platform.Platform
import io.github.brianm998.keylapse.platform.DiskSpace
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/** The corpus folder, the store in it and GitHub when it is set up. [githubProblem] says why [remote] is null. */
class CorpusSetup(val root: Path, val store: CorpusStore, val remote: GithubCorpus?, val githubProblem: String?)

/** What the corpus commands need from outside: the setup, and whether and how a person can be asked. */
class CorpusWiring(
    val setup: (folder: String?) -> CorpusSetup = ::realCorpusSetup,
    /** True when a person can answer a question. Without it a removal needs `--yes`. */
    val hasTerminal: () -> Boolean = { System.console() != null },
    /** Asks the question and returns the answer line, or null at the end of input. */
    val ask: (String) -> String? = { q -> print(q); System.out.flush(); readlnOrNull() },
    /** The engines and the video probe for `corpus run`. The flag says whether Photoshop may be used. */
    val renderSide: (photoshop: Boolean) -> CorpusRenderSide = ::realCorpusRenderSide,
    /** True in CI or a MASON run: `--photoshop` is refused there, because Photoshop appears on screen. */
    val automated: () -> Boolean = { isAutomatedRun() },
    /** A new folder for the outputs of a run. */
    val tempDir: () -> Path = { Files.createTempDirectory("keylapse-corpus-run-") },
    val disk: () -> DiskSpace = { Platform.current().diskSpace },
    /** The kind of machine run times are kept for: `runner` in CI or a MASON run, else `local`. */
    val machine: () -> String = { if (isAutomatedRun()) "runner" else "local" },
)

/** Folder: `--folder`, else the line in `~/.config/keylapse/corpus-folder`, else `test-corpus` in the data folder. GitHub: see [GithubConfig]. */
fun realCorpusSetup(folder: String?): CorpusSetup {
    val platform = Platform.current()
    val dirs = platform.appDirs
    val root = folder?.let { Path.of(it) } ?: CorpusLocation.resolve(dirs.configDir.resolve("corpus-folder"), dirs)
    val store = CorpusStore(root, platform.diskSpace, platform.cloner)
    return try {
        val config = GithubConfig.load(System.getenv(), dirs.configDir.resolve("github.env"))
        val client = GithubClient(config.token)
        CorpusSetup(root, store, GithubCorpus(client, GithubCorpus.resolveRepository(client, config.repository)), null)
    } catch (e: GithubRefused) {
        CorpusSetup(root, store, null, e.message)
    }
}

/** `keylapse corpus ...`: list, add-case, activate, deactivate, remove, fetch, sync and run. */
class CorpusCommand(
    wiring: CorpusWiring = CorpusWiring(),
    print: (String) -> Unit = ::println,
    printError: (String) -> Unit = { System.err.println(it) },
) : CliktCommand(name = "corpus") {
    init {
        subcommands(
            ListSub(wiring, print, printError),
            AddCaseSub(wiring, print, printError),
            ActivationSub("activate", true, wiring, print, printError),
            ActivationSub("deactivate", false, wiring, print, printError),
            RemoveSub(wiring, print, printError),
            FetchSub(wiring, print, printError),
            SyncSub(wiring, print, printError),
            RunSub(wiring, print, printError),
            PlanSub(wiring, print, printError),
        )
    }

    override fun help(context: Context) = "Manage the test corpus: list, add cases, switch cases off, remove, fetch, sync with GitHub and run the cases."

    override fun helpEpilog(context: Context) = """
        A sequence is named by its ID (the start of it is enough, at least 4 characters) or by its label.
        Exit codes: 0 done, 1 failed, 2 bad input, 3 incomplete (a conflict, or a transfer that stopped), 130 you refused the confirmation.
    """.trimIndent()

    override fun run() = Unit
}

/** Shared by the subcommands: the folder option, the error-to-exit-code mapping and the setup. */
private abstract class CorpusSub(
    name: String,
    protected val wiring: CorpusWiring,
    protected val print: (String) -> Unit,
    protected val printError: (String) -> Unit,
) : CliktCommand(name = name) {
    protected val folder by option("--folder", help = "The corpus folder. Default: the line in ~/.config/keylapse/corpus-folder, else test-corpus in the data folder.")

    /** Runs the command with the manager. Returns the exit code. */
    protected abstract fun execute(setup: CorpusSetup, manager: CorpusManager): Int

    final override fun run() {
        val code = try {
            val setup = wiring.setup(folder)
            execute(setup, CorpusManager(setup.store, setup.remote))
        } catch (e: CorpusRefused) {
            printError("Error: ${e.message}")
            EXIT_USAGE
        } catch (e: GithubInterrupted) {
            printError("Stopped: ${e.message}")
            EXIT_INCOMPLETE
        } catch (e: GithubRefused) {
            printError("Error: ${e.message}")
            EXIT_FAILED
        } catch (e: IOException) {
            printError("Error: ${e.message ?: e.javaClass.simpleName}")
            EXIT_FAILED
        } catch (e: io.github.brianm998.keylapse.corpus.CorpusFormatException) {
            printError("Error: ${e.message}")
            EXIT_FAILED
        }
        if (code != EXIT_OK) throw ProgramResult(code)
    }

    protected fun needGithub(setup: CorpusSetup) {
        if (setup.remote == null) throw CorpusRefused(setup.githubProblem ?: "GitHub is not set up.")
    }
}

private fun caseText(from: Int, to: Int) = "$from-$to"

private class ListSub(w: CorpusWiring, p: (String) -> Unit, e: (String) -> Unit) : CorpusSub("list", w, p, e) {
    override fun help(context: Context) = "List sequences and cases: size class, resolution, engines, active or not, and where each is stored."

    private val localOnly by option("--local", help = "Do not ask GitHub.").flag()

    override fun execute(setup: CorpusSetup, manager: CorpusManager): Int {
        runTimes = if (times) RunTimes(TimingHistory(TimingHistory.besideCorpus(setup.root)), wiring.machine()) else null
        val overview = manager.overview(includeGithub = !localOnly)
        if (overview.rows.isEmpty()) print("The corpus is empty (folder ${setup.root}).")
        for (row in overview.rows) printRow(row)
        overview.githubNote?.let { printError("Note: $it") }
        return EXIT_OK
    }

    private val times by option("--times", help = "Also show each case's expected run time: guess or range, number of runs and the latest time.").flag()

    private var runTimes: RunTimes? = null

    private fun printRow(row: SequenceRow) {
        val where = when (row.stored) {
            Stored.LOCAL -> "local"
            Stored.GITHUB -> "GitHub"
            Stored.BOTH -> "local and GitHub"
        }
        if (row.label == null) {
            print("${row.id.take(12)}  [$where]  not usable: ${row.problem}")
            return
        }
        print(
            "${row.label}  ${row.id.take(12)}  ${row.sizeClass.toString().lowercase()}, ${row.resolution!!.megapixels} MP (${row.width}x${row.height}), " +
                "${row.frames} frames  engines: ${row.engines.joinToString()}  stored: $where",
        )
        for (c in row.cases) {
            print("    case ${caseText(c.start, c.end)}  ${if (c.active) "active" else "inactive"}")
            val rt = runTimes ?: continue
            val frames = c.end - c.start + 1
            for (t in rt.summaries(row.id, c.start, c.end, frames, row.width!!.toDouble() * row.height!! / 1e6)) print("        time: ${t.text()}")
        }
        row.problem?.let { print("    problem: $it") }
    }
}

private class AddCaseSub(w: CorpusWiring, p: (String) -> Unit, e: (String) -> Unit) : CorpusSub("add-case", w, p, e) {
    override fun help(context: Context) = "Add a shorter case to a sequence, between two of its keypoints."

    private val sequence by argument(help = "Sequence ID (or its start) or label.")
    private val from by argument(help = "First frame of the case: a keypoint.").int()
    private val to by argument(help = "Last frame of the case: a keypoint.").int()

    override fun execute(setup: CorpusSetup, manager: CorpusManager): Int {
        val updated = manager.addCase(sequence, from, to)
        print("Added case ${caseText(from, to)} to ${updated.label} (${updated.id.take(12)}). It is active. Run corpus sync to send it to GitHub.")
        return EXIT_OK
    }
}

private class ActivationSub(
    name: String,
    private val active: Boolean,
    w: CorpusWiring,
    p: (String) -> Unit,
    e: (String) -> Unit,
) : CorpusSub(name, w, p, e) {
    override fun help(context: Context) =
        if (active) "Switch a case, or a whole sequence, on again." else "Switch a case, or a whole sequence, off. It stays stored but is never run."

    private val sequence by argument(help = "Sequence ID (or its start) or label.")
    private val from by argument(help = "First frame of one case. Leave out both to take every case.").int().optional()
    private val to by argument(help = "Last frame of that case.").int().optional()

    override fun execute(setup: CorpusSetup, manager: CorpusManager): Int {
        val changed = manager.setActive(sequence, from, to, active)
        val what = if (from != null) "case ${caseText(from!!, to ?: from!!)}" else "the sequence"
        print(if (changed == 0) "Nothing to do: $what is already ${if (active) "active" else "inactive"}." else "Switched $changed case(s) of $what ${if (active) "on" else "off"}. Run corpus sync to send it to GitHub.")
        return EXIT_OK
    }
}

private class RemoveSub(w: CorpusWiring, p: (String) -> Unit, e: (String) -> Unit) : CorpusSub("remove", w, p, e) {
    override fun help(context: Context) =
        "Remove a case, or a whole sequence, from this computer and from GitHub. It asks first, and it cannot be undone."

    private val sequence by argument(help = "Sequence ID (or its start) or label.")
    private val from by argument(help = "First frame of one case. Leave out both to remove the whole sequence.").int().optional()
    private val to by argument(help = "Last frame of that case.").int().optional()
    private val localFlag by option("--local", help = "Remove only from this computer.").flag()
    private val githubFlag by option("--github", help = "Remove only from GitHub.").flag()
    private val yes by option("--yes", help = "Do not ask. Needed when there is no terminal.").flag()

    override fun execute(setup: CorpusSetup, manager: CorpusManager): Int {
        if ((from == null) != (to == null)) throw CorpusRefused("Give both the first and the last frame of the case, or neither.")
        val both = localFlag == githubFlag
        val wantLocal = localFlag || both
        val wantGithub = githubFlag || (both && setup.remote != null)
        if (githubFlag && !localFlag) needGithub(setup)
        if (both && setup.remote == null) printError("Note: ${setup.githubProblem ?: "GitHub is not set up"}. Only the local copy is considered.")
        val plan = manager.planRemoval(sequence, from?.let { it to to!! }, wantLocal, wantGithub)
        if (plan.isEmpty) {
            print("Nothing to remove.")
            return EXIT_OK
        }
        show(plan)
        if (!yes) {
            if (!wiring.hasTerminal()) throw CorpusRefused("There is no terminal to ask on. Look at the list above, then run it again with --yes to go ahead.")
            val answer = wiring.ask("Type yes to delete this for good: ")?.trim()?.lowercase()
            if (answer != "yes") {
                print("Not confirmed. Nothing was changed.")
                return EXIT_CANCELLED
            }
        }
        manager.remove(plan) { print(it) }
        print("Removed.")
        return EXIT_OK
    }

    private fun show(plan: RemovalPlan) {
        val what = plan.case?.let { "case ${caseText(it.start, it.end)} of " } ?: ""
        print("This will delete $what${plan.label ?: "sequence"} (${plan.id.take(12)}). It cannot be undone.")
        plan.local?.let { showSide("On this computer", it) }
        plan.github?.let { showSide("On GitHub", it) }
    }

    private fun showSide(title: String, side: SideRemoval) {
        print("$title:")
        for (item in side.items) print("  delete $item")
        if (side.dropsSequence) print("  (the photos go with it: no case is left that uses them)")
        for (u in side.keptUnknown) print("  keep $u (not named in the manifest, never deleted)")
    }
}

private class FetchSub(w: CorpusWiring, p: (String) -> Unit, e: (String) -> Unit) : CorpusSub("fetch", w, p, e) {
    override fun help(context: Context) = "Download the photos that are missing here: every sequence, one sequence or one case."

    private val sequence by argument(help = "Sequence ID (or its start) or label. Default: every sequence on GitHub.").optional()
    private val from by argument(help = "First frame of one case.").int().optional()
    private val to by argument(help = "Last frame of that case.").int().optional()

    override fun execute(setup: CorpusSetup, manager: CorpusManager): Int {
        needGithub(setup)
        val report = manager.fetch(sequence, from, to) { print(it) }
        report.lines.forEach(print)
        print("Fetched ${report.framesFetched} frame(s).")
        return EXIT_OK
    }
}

private class SyncSub(w: CorpusWiring, p: (String) -> Unit, e: (String) -> Unit) : CorpusSub("sync", w, p, e) {
    override fun help(context: Context) =
        "Compare this computer with GitHub, send and receive what differs. A conflict is reported, never guessed."

    override fun execute(setup: CorpusSetup, manager: CorpusManager): Int {
        needGithub(setup)
        val report = manager.sync { print(it) }
        report.lines.forEach(print)
        print("Sent ${report.sent}, received ${report.received}, the same ${report.unchanged}, conflicts ${report.conflicts}.")
        return if (report.conflicts > 0) EXIT_INCOMPLETE else EXIT_OK
    }
}

private class PlanSub(w: CorpusWiring, p: (String) -> Unit, e: (String) -> Unit) : CorpusSub("plan", w, p, e) {
    override fun help(context: Context) =
        "List the small active cases on GitHub that fit the free disk space, without downloading any photo."

    override fun helpEpilog(context: Context) = """
        Prints `case LABEL:FIRST-LAST` for each case that fits and `warning:` for each one left out. Reads only the catalogue.
        Exit codes: 0 the catalogue was read in full, 3 some sequence could not be read.
    """.trimIndent()

    override fun execute(setup: CorpusSetup, manager: CorpusManager): Int {
        needGithub(setup)
        val result = CorpusPlan(setup.remote!!, wiring.disk()).plan(setup.root)
        result.warnings.forEach(print)
        result.cases.forEach { print("case ${it.selector}") }
        print("Planned ${result.cases.size} case(s).")
        return if (result.complete) EXIT_OK else EXIT_INCOMPLETE
    }
}

private class RunSub(w: CorpusWiring, p: (String) -> Unit, e: (String) -> Unit) : CorpusSub("run", w, p, e) {
    override fun help(context: Context) =
        "Render the active cases with every installed engine that has settings for them, and check the output: images, and with --video a video."

    override fun helpEpilog(context: Context) = """
        Output goes to a temporary folder and is deleted after a pass; a failure keeps its log and one image. The corpus is only read.
        Adobe runs use DNG Converter's 8-bit route. Photoshop appears on screen, so it runs only with --photoshop, never in an automated run.
        No corpus on this computer: reported as skipped, exit code 0, unless --require-pass asks for at least one pass. Exit codes: 0 nothing failed, 1 a case failed or --require-pass saw no pass, 2 bad input.
    """.trimIndent()

    private val cases by argument("CASE", help = "A sequence label or ID start, or LABEL:FIRST-LAST for one case. Default: every active case.").multiple()
    private val engine by option("--engine", help = "Only this engine: rawtherapee or adobe.")
    private val size by option("--size", help = "Only sequences of this size class: small, medium or long.")
    private val group by option("--group", help = "Only the cases of this time group, from their measured run times: small, medium or long.")
    private val night by option("--night", help = "With --group long: the date (YYYY-MM-DD) that picks the one long case of the night. Default: today.")
    private val requirePass by option("--require-pass", help = "Exit 1 when nothing passed, also when there is no corpus here or no case matched.").flag()
    private val video by option("--video", help = "Also make a video of each case and check its frame count, size and pixel format.").flag()
    private val photoshop by option("--photoshop", help = "Let the Adobe engine use Photoshop. It appears on screen. Refused in automated runs.").flag()
    private val junit by option("--junit", help = "Where to write the JUnit XML. Default: results.xml in the output folder.")
    private val outDir by option("--out-dir", help = "A folder for the outputs. Default: a new temporary folder.")

    override fun execute(setup: CorpusSetup, manager: CorpusManager): Int {
        val engineId = engine?.let { text -> try { parseEngine(text).id } catch (e: InputError) { throw CorpusRefused(e.message.orEmpty()) } }
        val sizeClass = size?.let { text -> SizeClass.entries.firstOrNull { it.name.equals(text, ignoreCase = true) } ?: throw CorpusRefused("--size '$text' is not a size class; use small, medium or long") }
        val timeGroup = group?.let { text -> TimeGroup.parse(text) ?: throw CorpusRefused("--group '$text' is not a time group; use small, medium or long") }
        val nightDate = night?.let { text -> try { java.time.LocalDate.parse(text) } catch (_: java.time.format.DateTimeParseException) { throw CorpusRefused("--night '$text' is not a date; use YYYY-MM-DD") } }
            ?: java.time.LocalDate.now()
        if (photoshop && wiring.automated()) throw CorpusRefused("--photoshop is refused in an automated run: Photoshop appears on screen. Run it by hand.")
        val selectors = try {
            cases.map(CaseSelector::parse)
        } catch (e: IllegalArgumentException) {
            throw CorpusRefused(e.message.orEmpty())
        }
        val root = outDir?.let { Path.of(it).toAbsolutePath() } ?: wiring.tempDir().toAbsolutePath()
        val corpusRoot = setup.root.toAbsolutePath().normalize()
        if (root.normalize().startsWith(corpusRoot)) throw CorpusRefused("The output folder is inside the corpus folder. The corpus is only read; choose another folder.")
        Files.createDirectories(root)
        val active = manager.runnable()
        val side = if (active.isEmpty()) null else try {
            wiring.renderSide(photoshop)
        } catch (e: WiringException) {
            throw CorpusRefused(e.message.orEmpty())
        }
        val renderer = side?.renderer ?: NoRenderer
        val runner = CorpusRunner(
            renderer, { setup.store.sequenceDir(it.id).resolve(CorpusStore.FRAMES) }, side?.inspector, wiring.disk(),
            timing = RunTimes(TimingHistory(TimingHistory.besideCorpus(setup.root)), wiring.machine()),
        )
        val report = runner.run(active, RunOptions(selectors, engineId, sizeClass, video, timeGroup, nightDate), root)
        report.warnings.forEach(printError)
        val file = junit?.let { Path.of(it) } ?: root.resolve("results.xml")
        JUnitReport.write(file, report)
        for (r in report.results) {
            val tag = r.status.name.lowercase()
            print("$tag  ${r.suite} ${r.name}" + (r.message?.let { ": $it" } ?: "") + r.notes.joinToString("") { "  [note: $it]" })
        }
        print("Passed ${report.passed}, failed ${report.failed}, skipped ${report.skipped}. Results: $file")
        for (k in report.keptFolders) print("Kept for inspection: $k")
        // Nothing to look at in a folder this command made itself: remove it, but only when the results went elsewhere.
        if (junit != null && outDir == null && report.keptFolders.isEmpty()) root.toFile().deleteRecursively()
        return if (report.failed > 0 || (requirePass && report.passed == 0)) EXIT_FAILED else EXIT_OK
    }

    /** Used only when there is no case, so nothing is asked of it. */
    private object NoRenderer : io.github.brianm998.keylapse.corpus.run.CaseRenderer {
        override fun availability(engineId: String) = io.github.brianm998.keylapse.corpus.run.EngineAvailability.Missing("no renderer")
        override fun render(job: io.github.brianm998.keylapse.corpus.run.RenderJob) = error("nothing to render")
    }
}
