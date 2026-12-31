package io.github.brianm998.keylapse.cli

import io.github.brianm998.keylapse.core.ControlKey
import io.github.brianm998.keylapse.core.InterpolationKind
import io.github.brianm998.keylapse.core.Keyframe
import io.github.brianm998.keylapse.core.KeyframeLayer
import io.github.brianm998.keylapse.core.Keyframes
import io.github.brianm998.keylapse.core.SettingValue
import io.github.brianm998.keylapse.core.corpus.CorpusCase
import io.github.brianm998.keylapse.corpus.CorpusSequence
import io.github.brianm998.keylapse.corpus.CorpusStore
import io.github.brianm998.keylapse.corpus.EngineSettings
import io.github.brianm998.keylapse.platform.CloneMethod
import io.github.brianm998.keylapse.platform.DiskSpace
import io.github.brianm998.keylapse.platform.FileCloner
import io.github.brianm998.keylapse.project.EngineRef
import io.github.brianm998.keylapse.corpus.timing.TimingHistory
import io.github.brianm998.keylapse.corpus.timing.TimingKey
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlin.io.path.writeBytes
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The corpus commands on a generated corpus in a temporary folder. GitHub is not set up. */
class CorpusCommandTest {
    private val root = Files.createTempDirectory("kl-cli-corpus").toRealPath().resolve("corpus")
    private val store = CorpusStore(
        root,
        object : DiskSpace { override fun freeBytes(path: Path): Long? = null },
        object : FileCloner {
            override fun clone(source: Path, target: Path): CloneMethod {
                Files.copy(source, target, StandardCopyOption.COPY_ATTRIBUTES)
                return CloneMethod.COPIED
            }
        },
        margin = 0,
    )
    private val sequence: CorpusSequence = run {
        val src = Files.createTempDirectory("kl-cli-src").toRealPath()
        val files = (1..12).map { i -> src.resolve("IMG_%04d.raw".format(i)).also { it.writeBytes(ByteArray(300) { b -> (i * 5 + b).toByte() }) } }
        val key = ControlKey("exposure", InterpolationKind.LINEAR, SettingValue.Numeric(0.0))
        val engines = listOf(
            EngineSettings(EngineRef("rawtherapee", "5.9"), keyframes = KeyframeLayer(listOf(Keyframes(key, listOf(1, 6, 12).map { Keyframe(it, SettingValue.Numeric(0.0)) })))),
        )
        store.add(files, "seq-24mp-01", 6000, 4000, engines, listOf(CorpusCase(1, 6), CorpusCase(6, 12))).sequence
    }

    private fun run(terminal: Boolean, answer: String?, vararg args: String): Pair<Int, String> {
        val out = StringBuilder()
        val wiring = CorpusWiring(
            setup = { CorpusSetup(root, store, null, "No corpus token: set KEYLAPSE_CORPUS_TOKEN.") },
            hasTerminal = { terminal },
            ask = { q -> out.append(q); answer },
            machine = { "local" },
        )
        val code = runCli(
            listOf("corpus", *args), out = { out.appendLine(it) }, err = { out.appendLine(it) },
            command = buildCli(corpus = CorpusCommand(wiring, { out.appendLine(it) }, { out.appendLine(it) })),
        )
        return code to out.toString()
    }

    private fun files(): List<String> = Files.walk(root).use { s -> s.filter { Files.isRegularFile(it) }.map { root.relativize(it).toString() }.sorted().toList() }

    @Test
    fun listShowsCasesAndWhereTheyAreStored() {
        val (code, text) = run(true, null, "list")
        assertEquals(0, code)
        assertTrue(text.contains("seq-24mp-01"), text)
        assertTrue(text.contains("small, 24 MP"), text)
        assertTrue(text.contains("stored: local"), text)
        assertTrue(text.contains("case 1-6  active") && text.contains("case 6-12  active"), text)
    }

    @Test
    fun listTimesShowsTheGuessThenTheRange() {
        assertFalse(run(true, null, "list").second.contains("time:"))
        val guess = run(true, null, "list", "--times").second
        assertTrue(guess.contains("time: guess") && guess.contains("0 runs, latest none"), guess)
        val history = TimingHistory(TimingHistory.besideCorpus(root))
        val key = TimingKey("${sequence.id}:1-6", "rawtherapee", "5.9", "local")
        listOf(60.0, 62.0, 61.0, 63.0).forEach { history.record(key, it) }
        history.record(TimingKey("${sequence.id}:1-6", "rawtherapee", "5.9", "runner"), 5.0)
        val range = run(true, null, "list", "--times").second
        assertTrue(range.contains("rawtherapee 5.9: range") && range.contains("4 runs, latest 1 min 3 s"), range)
        assertTrue(range.contains("0 runs, latest none"), "case 6-12 is still a guess: $range")
        assertEquals(listOf("corpus-run-times.json"), root.parent.toFile().list()!!.filter { it.endsWith(".json") })
    }

    @Test
    fun deactivateAndActivateSwitchACase() {
        assertEquals(0, run(true, null, "deactivate", "seq-24mp-01", "1", "6").first)
        assertTrue(run(true, null, "list").second.contains("case 1-6  inactive"))
        assertEquals(listOf(CorpusCase(6, 12)), store.list().usable.single().cases.filter { it.active })
        assertEquals(0, run(true, null, "activate", sequence.id.take(8), "1", "6").first)
        assertTrue(run(true, null, "list").second.contains("case 1-6  active"))
        assertEquals(0, run(true, null, "add-case", sequence.id.take(8), "1", "12").first)
        assertEquals(2, run(true, null, "add-case", sequence.id.take(8), "2", "12").first) // not a keypoint
    }

    @Test
    fun removeNeedsYesWithoutATerminalAndRefusingChangesNothing() {
        val before = files()
        val (noTerminal, text) = run(false, null, "remove", "seq-24mp-01")
        assertEquals(EXIT_USAGE, noTerminal)
        assertTrue(text.contains("cannot be undone") && text.contains("--yes"), text)
        assertEquals(before, files())
        val (refused, asked) = run(true, "no", "remove", "seq-24mp-01")
        assertEquals(EXIT_CANCELLED, refused)
        assertTrue(asked.contains("Nothing was changed"), asked)
        assertEquals(before, files())
    }

    @Test
    fun removeWithConfirmationDeletesOneCaseThenTheSequence() {
        assertEquals(0, run(true, "yes", "remove", "seq-24mp-01", "1", "6", "--local").first)
        assertEquals(13, files().size)
        val (code, text) = run(false, null, "remove", "seq-24mp-01", "--yes")
        assertEquals(0, code, text)
        assertTrue(text.contains("the photos go with it"), text)
        assertFalse(Files.exists(root.resolve(sequence.id)))
    }

    @Test
    fun githubCommandsExplainWhatIsMissingWhenGithubIsNotSetUp() {
        val (code, text) = run(true, null, "sync")
        assertEquals(EXIT_USAGE, code)
        assertTrue(text.contains("KEYLAPSE_CORPUS_TOKEN"), text)
        assertEquals(EXIT_USAGE, run(true, null, "remove", "seq-24mp-01", "--github").first)
        val (planCode, planText) = run(true, null, "plan")
        assertEquals(EXIT_USAGE, planCode)
        assertTrue(planText.contains("KEYLAPSE_CORPUS_TOKEN"), planText)
    }
}
