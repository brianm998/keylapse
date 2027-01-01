package io.github.brianm998.keylapse.app

import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.*
import io.github.brianm998.keylapse.app.ui.about.AboutDialog
import io.github.brianm998.keylapse.app.state.AppState
import io.github.brianm998.keylapse.app.state.CardImportController
import io.github.brianm998.keylapse.app.state.EngineController
import io.github.brianm998.keylapse.app.state.ExportController
import io.github.brianm998.keylapse.app.state.ImportState
import io.github.brianm998.keylapse.app.state.Session
import io.github.brianm998.keylapse.app.state.ViewMode
import io.github.brianm998.keylapse.app.state.SuggestController
import io.github.brianm998.keylapse.app.ui.start.TitledFolderChooser
import io.github.brianm998.keylapse.app.ui.start.startFolderOf
import io.github.brianm998.keylapse.app.ui.shell.*
import io.github.brianm998.keylapse.platform.Platform
import io.github.brianm998.keylapse.app.state.GithubEnvFile
import io.github.brianm998.keylapse.app.state.SettingsStore
import io.github.brianm998.keylapse.app.state.GithubTestDataUpload
import io.github.brianm998.keylapse.app.state.TestDataController
import io.github.brianm998.keylapse.app.state.TestDataCopyController
import io.github.brianm998.keylapse.app.state.TestDataMenu
import io.github.brianm998.keylapse.app.ui.settings.SettingsWindowContent
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyShortcut
import io.github.brianm998.keylapse.app.ui.firstrun.*
import io.github.brianm998.keylapse.verify.EngineKind
import io.github.brianm998.keylapse.verify.VerificationStore
import kotlinx.coroutines.launch
import java.awt.Dimension
import java.awt.GraphicsEnvironment
import java.awt.Rectangle
import java.awt.Toolkit
import java.awt.event.InputEvent
import java.io.IOException

@Composable
fun ApplicationScope.KeylapseWindow() {
    val store = remember { LayoutStore(Platform.current().appDirs) }
    val displays = remember { GraphicsEnvironment.getLocalGraphicsEnvironment() }
    val saved = remember { store.load(displays.screenDevices.map { it.defaultConfiguration.bounds }) }
    val desktop = remember { displays.maximumWindowBounds }
    val state = rememberWindowState(
        position = saved?.let { WindowPosition(it.x.dp, it.y.dp) } ?: WindowPosition(Alignment.Center),
        width = (saved?.width ?: minOf(1280, desktop.width)).dp,
        height = (saved?.height ?: minOf(840, desktop.height)).dp,
    )
    val scope = rememberCoroutineScope()
    val app = remember { AppState(scope).apply { saved?.let { setViewMode(it.view) } } }
    val wiring = remember { realWiring() }
    val engines = remember { EngineController(scope, wiring, app) }
    val guide = remember { GuidePreference(Platform.current().appDirs.dataDir) }
    var showAbout by remember { mutableStateOf(false) }
    var showSettings by remember { mutableStateOf(false) }
    var showGuide by remember { mutableStateOf(guide.firstStart()) }
    val entries = remember { guideEntries(wiring.facts(VerificationStore(wiring.verificationFolder))) }
    var checking by remember { mutableStateOf<GuideEntry?>(null) }
    val results = remember { mutableStateMapOf<GuideEntry, String>() }
    fun dismissGuide() {
        showGuide = false
        guide.dismiss()
    }
    val session = remember { Session(scope, wiring, app, engines) }
    val exports = remember { ExportController(scope, session) }
    val settingsStore = remember { SettingsStore(Platform.current().appDirs.dataDir).also { io.github.brianm998.keylapse.app.live.DragTiming.enabled = it.load().dragTimesLogged } }
    val testData = remember { TestDataController(session) { settingsStore.load().debugBehaviours } }
    val testDataCopy = remember {
        val dirs = Platform.current().appDirs
        TestDataCopyController(
            scope, session, testData, settingsStore::load, dirs.dataDir,
            disk = object : io.github.brianm998.keylapse.platform.DiskSpace {
                override fun freeBytes(path: java.nio.file.Path): Long? {
                    var p: java.nio.file.Path? = path.toAbsolutePath()
                    while (p != null && !java.nio.file.Files.exists(p)) p = p.parent
                    return p?.let { runCatching { wiring.disk.availableBytes(it) }.getOrNull() }
                }
            },
            cloner = Platform.current().cloner,
            upload = GithubTestDataUpload(dirs.configDir.resolve("github.env"), { settingsStore.load().repository }),
        )
    }
    val suggest = remember { SuggestController(scope, session) }
    val imports = remember { CardImportController(scope, wiring, session = session).also { c -> session.openGuard = c::refusal } }
    LaunchedEffect(Unit) { engines.refresh() }
    var layout by remember { mutableStateOf(saved?.arrangement ?: PanelLayout()) }
    val meta = remember { Toolkit.getDefaultToolkit().menuShortcutKeyMaskEx == InputEvent.META_DOWN_MASK }
    val commands = remember {
        shortcuts(meta, app, nextEngine = {
            nextSetUpEngine(app.sequence.value?.project)?.let { id -> EngineKind.parse(id)?.let { engines.chooseInBackground(it) } }
        }) { layout = layout.toggle(it) }
    }
    var normal by remember {
        val width = state.size.width.value.toInt()
        val height = state.size.height.value.toInt()
        mutableStateOf(Rectangle(
            saved?.x ?: (desktop.x + (desktop.width - width) / 2),
            saved?.y ?: (desktop.y + (desktop.height - height) / 2),
            width, height,
        ))
    }
    fun quit() {
        suggest.stopForQuit()
        exports.stopForQuit()
        imports.stopForQuit()
        testDataCopy.stopForQuit()
        app.close()
        session.flushStatus()
        normal.let {
            try {
                store.save(WindowLayout(it.x, it.y, it.width, it.height, layout, (if (app.frameDetached.value) ViewMode.FRAME else app.viewMode.value),
                    state.placement == WindowPlacement.Maximized))
            } catch (e: IOException) {
                System.err.println("Could not save window settings: ${e.message}")
            }
        }
        exitApplication()
    }
    // Quitting during an export asks first; the question is in the export overlay.
    Window(onCloseRequest = { if (exports.requestQuit() && testDataCopy.requestQuit()) quit() }, state = state, title = "Keylapse") {
        val clipboard = LocalClipboardManager.current
        val folderChooser = remember(window) { TitledFolderChooser.of(Platform.current().fileDialog, window) }
        val shell = ShellContext(
            session, folderChooser, wiring.toolProblems, exports,
            chooseExportFolder = { start -> folderChooser.choose("Choose where to save the video", startFolderOf(start)) },
            cardImport = imports,
            chooseImportFolder = { title, start -> folderChooser.choose(title, startFolderOf(start)) },
            copyToClipboard = { clipboard.setText(AnnotatedString(it)) },
            quit = ::quit,
            suggest = suggest,
            testData = testDataCopy,
        )
        LaunchedEffect(Unit) {
            window.minimumSize = Dimension(640, 480)
            if (saved?.maximized == true) state.placement = WindowPlacement.Maximized
        }
        LaunchedEffect(state.position, state.size, state.placement, state.isMinimized) {
            if (!state.isMinimized && state.placement == WindowPlacement.Floating && window.isShowing) {
                normal = window.bounds
            }
        }
        MenuBar {
            val recent by session.recent.collectAsState()
            val busy by session.importState.collectAsState()
            Menu("File") {
                Item("Open Folder…", shortcut = openFolderShortcut(meta), onClick = { folderChooser.choose()?.let { session.importFolder(it) } })
                Menu("Open Recent", enabled = recent.isNotEmpty()) {
                    recent.forEach { Item(it.label, onClick = { session.openProject(it.file) }) }
                }
                Item("Export…", enabled = app.sequence.collectAsState().value != null, onClick = exports::open)
                // Shown only with Debug behaviours on; the controller decides, and says why when it is disabled.
                val testDataMenu = remember(showSettings, app.sequence.collectAsState().value, exports.run.collectAsState().value) { testData.menu() }
                if (testDataMenu !is TestDataMenu.Hidden) {
                    Item("Export Test Data…", enabled = testDataMenu is TestDataMenu.Ready, onClick = { testDataCopy.open() })
                    (testDataMenu as? TestDataMenu.Disabled)?.let { Item("(${it.reason})", enabled = false, onClick = {}) }
                }
                Item("Import from Card…", onClick = imports::open)
                Item("Cancel Import", enabled = busy is ImportState.Running, onClick = session::cancel)
                // Cmd+comma on a Mac, Ctrl+comma elsewhere. Compose has no app-menu hook, so it sits in File [UNTESTED on a Mac].
                Item("Settings…", shortcut = KeyShortcut(Key.Comma, meta = meta, ctrl = !meta), onClick = { showSettings = true })
                Item("Quit", onClick = { if (exports.requestQuit() && testDataCopy.requestQuit()) quit() })
            }
            commands.groupBy { it.menu }.forEach { (name, items) ->
                Menu(name) {
                    items.forEach { Item(it.label, shortcut = it.keys, onClick = it.invoke) }
                    if (name == "Edit") {
                        Separator()
                        Item("Suggest Keyframes…", enabled = app.sequence.collectAsState().value != null, onClick = { suggest.open() })
                    }
                }
            }
            Menu(guideText("help")) {
                Item("About Keylapse", onClick = { showAbout = true })
                Item(guideText("menu"), onClick = { showGuide = true })
            }
        }
        if (showAbout) {
            DialogWindow(
                onCloseRequest = { showAbout = false }, title = "About Keylapse",
                state = rememberDialogState(width = 680.dp, height = 540.dp),
            ) { AboutDialog(wiring.tools) }
        }
        if (showSettings) {
            DialogWindow(
                onCloseRequest = { showSettings = false }, title = "Settings",
                state = rememberDialogState(width = 560.dp, height = 560.dp),
            ) {
                val dirs = Platform.current().appDirs
                SettingsWindowContent(
                    settingsStore,
                    remember { GithubEnvFile(dirs.configDir, Platform.current().os) },
                )
            }
        }
        if (showGuide) {
            DialogWindow(
                onCloseRequest = ::dismissGuide,
                title = guideText("menu"),
                state = rememberDialogState(width = 570.dp, height = 660.dp),
            ) {
                FirstRunGuide(entries, checking, results, check = { entry ->
                    chooseSample(window)?.let { sample ->
                        checking = entry
                        results.remove(entry)
                        scope.launch {
                            try {
                                results[entry] = checkSample(wiring, entry, sample)
                                engines.refresh()
                            } finally {
                                checking = null
                            }
                        }
                    }
                }, dismiss = ::dismissGuide)
            }
        }
        val mode by app.viewMode.collectAsState()
        val raise by app.frameRaise.collectAsState()
        Workspace(mode, layout, app::setViewMode, { layout = it }, shell) { title, content ->
            Window(onCloseRequest = app::closeFrameWindow, title = title, state = rememberWindowState(width = 960.dp, height = 680.dp)) {
                // A request for Frame while popped out brings this window forward [UNTESTED: real window focus].
                LaunchedEffect(raise) { if (raise > 0) { window.toFront(); window.requestFocus() } }
                content()
            }
        }
    }
}

fun main() = application { KeylapseWindow() }
