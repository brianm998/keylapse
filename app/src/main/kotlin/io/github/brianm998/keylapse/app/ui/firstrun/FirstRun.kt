package io.github.brianm998.keylapse.app.ui.firstrun

import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.ui.Alignment
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.unit.dp
import io.github.brianm998.keylapse.app.Wiring
import io.github.brianm998.keylapse.app.theme.KeylapseColors
import io.github.brianm998.keylapse.app.theme.KeylapseTheme
import io.github.brianm998.keylapse.engine.*
import io.github.brianm998.keylapse.metadata.FolderImport
import io.github.brianm998.keylapse.project.WorkingFolder
import io.github.brianm998.keylapse.verify.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.ResourceBundle
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import io.github.brianm998.keylapse.app.ui.start.AwtFilePanel
import io.github.brianm998.keylapse.app.ui.start.MacFileChooser
import io.github.brianm998.keylapse.platform.FileDialogKind
import io.github.brianm998.keylapse.platform.Platform
import java.io.FilenameFilter
import javax.swing.JFileChooser
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively

private val copy = ResourceBundle.getBundle("FirstRun")
internal fun guideText(key: String): String = copy.getString(key)

internal class GuidePreference(data: Path) {
    private val marker = data.resolve("guide-seen")
    fun firstStart() = !Files.isRegularFile(marker)
    fun dismiss() {
        try {
            Files.createDirectories(marker.parent)
            if (firstStart()) Files.createFile(marker)
        } catch (e: IOException) {
            System.err.println(e.message)
        }
    }
}

internal data class GuideEntry(
    val key: String,
    val installed: Boolean,
    val instructions: String,
    val permission: String? = null,
)

internal fun guideEntries(facts: EngineFacts) = buildList {
    add(GuideEntry("raw", facts.rawTherapeeInstalled, guideText("raw.${facts.host}")))
    if (AdobeSupport.offered(AdobeProgram.DNG_CONVERTER, facts.host)) {
        add(GuideEntry("dng", facts.dngConverterInstalled, guideText("dng.install")))
    }
    if (AdobeSupport.offered(AdobeProgram.PHOTOSHOP, facts.host)) {
        add(GuideEntry("ps", facts.photoshopInstalled, guideText("ps.install"),
            if (facts.host == HostSystem.MACOS) guideText("permission") else null))
    }
    if (AdobeSupport.offered(AdobeProgram.LIGHTROOM, facts.host)) {
        add(GuideEntry("lr", facts.lightroomInstalled, guideText("lr.install"), guideText("lr.permission")))
    }
}

/** Accepts exactly the names [FolderImport.isSupportedRaw] accepts. A convenience; [checkSample] validates. */
internal val rawNameFilter = FilenameFilter { _, name -> FolderImport.isSupportedRaw(name) }

/** The native panel on macOS, Swing elsewhere. */
internal fun chooseSample(
    owner: java.awt.Window,
    kind: FileDialogKind = Platform.current().fileDialog,
): Path? = when (kind) {
    FileDialogKind.NATIVE_PANEL ->
        MacFileChooser { title, accept -> AwtFilePanel(owner).show(title, accept) }
            .choose(guideText("check"), rawNameFilter)
    FileDialogKind.SWING -> {
        val chooser = JFileChooser().apply { dialogTitle = guideText("check") }
        if (chooser.showOpenDialog(owner) == JFileChooser.APPROVE_OPTION) chooser.selectedFile.toPath() else null
    }
}

/** Probe Photoshop or Lightroom before it qualifies for normal selection. Only the verifier can record a pass. */
@OptIn(ExperimentalPathApi::class)
internal suspend fun checkSample(wiring: Wiring, entry: GuideEntry, sample: Path): String = withContext(Dispatchers.IO) {
    try {
        val raw = sample.toRealPath()
        if (!Files.isRegularFile(raw) || !FolderImport.isSupportedRaw(raw.fileName.toString())) {
            return@withContext guideText("invalid")
        }
        val store = VerificationStore(wiring.verificationFolder)
        val facts = wiring.facts(store)
        require(entry in guideEntries(facts) && entry.installed)
        val options = EngineChoice.decide(facts.copy(photoshopWorking = entry.key == "ps"))
        val kind = if (entry.key == "raw") EngineKind.RAWTHERAPEE else EngineKind.ADOBE
        val base = options.options.singleOrNull { it.engine == kind }
        val option = if (entry.key != "lr") checkNotNull(base) else EngineChoice.lightroomFinals(facts, base) ?: return@withContext guideText("lr.needs")
        val lightroom = wiring.lightroom.takeIf { entry.key == "lr" }
        val told = CopyOnWriteArrayList<String>()
        val work = WorkingFolder.create(wiring.workBase, "check-${UUID.randomUUID()}", raw.parent)
        try {
            val engine = wiring.engineFor(option, work.root)
            val detection = engine.detect()
            when {
                detection is Detection.Broken -> guideText("failed") + " — " + detection.reason
                detection !is Detection.Installed -> guideText("missing")
                option.isEightBitFinal -> when (val result = engine.canOpen(raw)) {
                    OpenResult.Ok -> guideText("opened")
                    is OpenResult.Unsupported -> guideText("failed") + " — " + result.reason
                }
                else -> {
                    var text = ""
                    suspend fun verify() {
                        val result = wiring.verifier(store).verify(engine, detection.version, raw)
                        text = if (result.passed) guideText("passed") + " · " + engine.finalsRef(detection.version).version
                        else listOf(guideText("failed"), result.bitDepthMessage, result.settingsMessage).joinToString(" ")
                    }
                    try {
                        lightroom?.messages?.listen { told += it }.use { if (lightroom != null) lightroom.asOneRun { verify() } else verify() }
                    } catch (e: EngineStoppedException) {
                        text = guideText("failed") + " — " + e.message
                    }
                    (listOf(text) + told).joinToString(" ")
                }
            }
        } finally {
            work.root.deleteRecursively()
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        guideText("failed") + " — " + (e.message ?: e.javaClass.simpleName)
    }
}

@Composable
internal fun FirstRunGuide(
    entries: List<GuideEntry>,
    checking: GuideEntry?,
    results: Map<GuideEntry, String>,
    check: (GuideEntry) -> Unit,
    dismiss: () -> Unit,
) = KeylapseTheme {
    val browser = LocalUriHandler.current
    Column(Modifier.fillMaxSize().background(KeylapseColors.Background).padding(20.dp)) {
        Text(guideText("title"), style = MaterialTheme.typography.headlineSmall, color = KeylapseColors.Text)
        val scroll = rememberScrollState()
        Box(Modifier.weight(1f)) {
            Column(Modifier.verticalScroll(scroll).padding(top = 12.dp, bottom = 12.dp, end = 12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)) {
                for (key in listOf("intro", "depth", "sample")) GuideNote(guideText(key))
                for (entry in entries) {
                    Column(Modifier.fillMaxWidth().background(KeylapseColors.Panel).padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        val status = guideText(if (entry.installed) "found" else "missing")
                        Text(guideText(entry.key) + " · " + status, color = KeylapseColors.Text,
                            style = MaterialTheme.typography.titleMedium)
                        GuideNote(entry.instructions)
                        entry.permission?.let { GuideNote(it) }
                        val url = guideText(entry.key + ".url")
                        var showUrl by remember { mutableStateOf(false) }
                        Row {
                            TextButton(onClick = {
                                try {
                                    browser.openUri(url)
                                } catch (_: Exception) {
                                    showUrl = true
                                }
                            }) { Text(guideText("install"), color = KeylapseColors.ExposureStep) }
                            if (entry.installed) {
                                Button(onClick = { check(entry) }, enabled = checking == null) {
                                    Text(guideText(if (entry == checking) "checking" else "check"))
                                }
                            }
                        }
                        if (showUrl) SelectionContainer { GuideNote(url) }
                        results[entry]?.let { GuideNote(it) }
                    }
                }
            }
            VerticalScrollbar(rememberScrollbarAdapter(scroll), Modifier.align(Alignment.CenterEnd).fillMaxHeight())
        }
        Button(onClick = dismiss) { Text(guideText(if (results.isEmpty()) "skip" else "done")) }
    }
}

@Composable
private fun GuideNote(text: String) {
    Text(text, color = KeylapseColors.Text, style = MaterialTheme.typography.bodyMedium)
}
