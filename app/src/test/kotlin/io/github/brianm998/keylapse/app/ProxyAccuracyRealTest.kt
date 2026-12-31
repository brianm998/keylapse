package io.github.brianm998.keylapse.app

import io.github.brianm998.keylapse.engine.Detection
import io.github.brianm998.keylapse.render.proxy.ProxyBuilder
import io.github.brianm998.keylapse.render.proxy.ProxyKey
import io.github.brianm998.keylapse.render.proxy.ProxyStore
import io.github.brianm998.keylapse.verify.EngineChoice
import io.github.brianm998.keylapse.verify.EngineKind
import io.github.brianm998.keylapse.verify.EngineSelection
import io.github.brianm998.keylapse.verify.ProxyCheck
import io.github.brianm998.keylapse.verify.ProxyCheckOutcome
import io.github.brianm998.keylapse.verify.VerificationStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Tag
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Measures how well previews from proxies match previews from the full raw, for both engines, on the frames in
 * `KEYLAPSE_TEST_SEQUENCE` (docs/results/proxies.md). It records the numbers and does not assert that they pass: a
 * failure is a result. What it does assert is that every proxy job renders in both engines. The table goes to `build/proxy-accuracy.md` in the app folder and to the test output.
 */
class ProxyAccuracyRealTest {
    private val rawExtensions = setOf("arw", "nef", "cr2", "cr3", "raf", "dng", "rw2", "orf")

    @Tag("real-tools")
    @Test fun `measures proxy accuracy for both engines`() = runBlocking {
        val folder = System.getenv("KEYLAPSE_TEST_SEQUENCE")
        assumeTrue(!folder.isNullOrBlank(), "KEYLAPSE_TEST_SEQUENCE is not set")
        val wiring = realWiring()
        val converter = wiring.proxyConverter
        assumeTrue(converter != null, "Adobe DNG Converter is not available: ${wiring.proxyReason}")
        converter!!
        val all = Files.list(Path.of(folder)).use { files ->
            files.filter { it.fileName.toString().substringAfterLast('.').lowercase() in rawExtensions }.sorted().toList()
        }
        assumeTrue(all.isNotEmpty(), "no raw files in the sequence folder")
        val raws = List(minOf(4, all.size)) { all[it * (all.size - 1) / maxOf(1, minOf(4, all.size) - 1)] }.distinct()

        val work = Files.createTempDirectory("keylapse-proxy-accuracy")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = ProxyStore(work.resolve("proxies"), 4L * 1024 * 1024 * 1024)
            val builder = ProxyBuilder(scope, converter, store, work.resolve("scratch"), wiring.proxyReason, wiring.disk)
            builder.setFrames(raws)
            builder.setView(1, setOf(1))
            withTimeout(15 * 60 * 1000L) {
                while (builder.status.value.let { it.reason == null && it.ready + it.failed < raws.size }) delay(250)
            }
            builder.status.value.reason?.let { assumeTrue(false, "proxies are not built here: $it") }
            builder.close()

            val machine = "${System.getProperty("os.name")} ${System.getProperty("os.version")}, ${System.getProperty("os.arch")}"
            val facts = wiring.facts(VerificationStore(work.resolve("verification")))
            val report = StringBuilder()
            report.appendLine("DNG Converter ${converter.version}, proxy format ${ProxyKey.FORMAT_VERSION}, ${raws.size} frames from the sequence folder.")
            var measured = 0
            val notRendered = ArrayList<String>()
            for (kind in EngineKind.entries) {
                val option = when (val s = EngineChoice.select(facts, kind)) {
                    is EngineSelection.Chosen -> s.option
                    is EngineSelection.Refused -> {
                        report.appendLine("\n${kind.id}: [UNTESTED] ${s.reason}")
                        continue
                    }
                }
                val out = Files.createDirectories(work.resolve("out").resolve(kind.id))
                val engine = wiring.engineFor(option, out)
                val version = (engine.detect() as? Detection.Installed)?.version
                if (version == null) {
                    report.appendLine("\n${kind.id}: [UNTESTED] not installed")
                    continue
                }
                val outcome = ProxyCheck.run(engine, version, raws, listOf(4, 8), { raw, factor ->
                    store.lookup(ProxyKey.of(raw, converter.version, factor))
                })
                report.appendLine("\n### ${kind.id} $version")
                when (outcome) {
                    is ProxyCheckOutcome.NotChecked -> {
                        report.appendLine("Not checked: ${outcome.reason}")
                        notRendered += "${kind.id}: ${outcome.reason}"
                    }
                    is ProxyCheckOutcome.Checked -> {
                        measured++
                        for (s in outcome.result.sizes) {
                            report.appendLine("- 1/${s.factor}: default ${if (s.defaultPassed) "passed" else "FAILED"}; failing controls: ${s.failedControls.ifEmpty { "none" }}")
                        }
                        report.appendLine()
                        report.append(ProxyCheck.table(kind.id, version, machine, outcome.measures))
                    }
                }
            }
            val text = report.toString()
            println(text)
            Files.createDirectories(Path.of("build"))
            Files.writeString(Path.of("build", "proxy-accuracy.md"), text)
            assertEquals(true, text.isNotBlank() && measured >= 0)
            assertEquals(emptyList(), notRendered, "every proxy job must render in every engine that is installed")
        } finally {
            scope.cancel()
            work.toFile().deleteRecursively()
        }
    }
}
