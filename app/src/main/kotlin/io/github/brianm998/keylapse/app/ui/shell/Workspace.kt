package io.github.brianm998.keylapse.app.ui.shell

import androidx.compose.foundation.focusable
import androidx.compose.foundation.lazy.rememberLazyListState
import io.github.brianm998.keylapse.app.ui.curves.CurvesStrip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import io.github.brianm998.keylapse.app.thumbs.FrameBrowser
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import io.github.brianm998.keylapse.app.ui.right.HoveredValue
import io.github.brianm998.keylapse.app.state.AppState
import io.github.brianm998.keylapse.app.thumbs.rememberBrowser
import io.github.brianm998.keylapse.app.thumbs.rememberShape
import io.github.brianm998.keylapse.app.thumbs.rememberPreviews
import io.github.brianm998.keylapse.app.ui.strip.ThumbnailStrip
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import io.github.brianm998.keylapse.app.ToolProblem
import io.github.brianm998.keylapse.app.state.CardImportController
import io.github.brianm998.keylapse.app.state.TestDataCopyController
import io.github.brianm998.keylapse.app.ui.testdata.TestDataOverlay
import io.github.brianm998.keylapse.app.state.ExportController
import io.github.brianm998.keylapse.app.ui.cardimport.CardImportOverlay
import io.github.brianm998.keylapse.app.state.Session
import io.github.brianm998.keylapse.app.state.SuggestController
import io.github.brianm998.keylapse.app.thumbs.Tile
import io.github.brianm998.keylapse.app.ui.suggest.SuggestOverlay
import io.github.brianm998.keylapse.app.ui.engine.SwitchEngineOverlay
import io.github.brianm998.keylapse.app.ui.export.ExportOverlay
import io.github.brianm998.keylapse.app.ui.export.ExportStrip
import io.github.brianm998.keylapse.app.state.ViewMode
import io.github.brianm998.keylapse.app.ui.left.LeftPanel
import io.github.brianm998.keylapse.app.ui.left.StepsFeed
import io.github.brianm998.keylapse.app.ui.left.reveal
import io.github.brianm998.keylapse.app.state.StepKind
import io.github.brianm998.keylapse.app.state.ExportRun
import io.github.brianm998.keylapse.app.ui.left.SessionLeftPanel
import io.github.brianm998.keylapse.app.ui.start.FolderChooser
import io.github.brianm998.keylapse.app.ui.start.StartScreen
import io.github.brianm998.keylapse.app.ui.start.folderDrop
import io.github.brianm998.keylapse.app.theme.KeylapseColors
import io.github.brianm998.keylapse.app.theme.KeylapseTheme
import io.github.brianm998.keylapse.app.ui.frame.FrameView
import io.github.brianm998.keylapse.app.ui.frame.Viewer
import io.github.brianm998.keylapse.app.state.deflickerEngine
import io.github.brianm998.keylapse.app.ui.frame.rememberViewer
import io.github.brianm998.keylapse.verify.EngineKind
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import java.awt.Cursor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

// Shrink both neighbours towards their minima before temporarily folding either one.
internal fun PanelLayout.fit(first: Area, second: Area, space: Int): Pair<Int, Int> {
    fun preferred(area: Area) = if (area in hidden) 0 else sizes.getValue(area)
    val a = preferred(first)
    val b = preferred(second)
    val minA = minOf(a, first.range.first)
    val minB = minOf(b, second.range.first)
    if (space < minA + minB) {
        return if (minA > 0 && space >= minA) minOf(a, space) to 0
        else 0 to if (space >= minB) minOf(b, space) else 0
    }
    if (space >= a + b) return a to b
    val left = minA + (space - minA - minB) * (a - minA) / (a + b - minA - minB)
    return left to space - left
}

/** What the workspace needs to open and show a real sequence. Without it the workspace is the empty shell. */
class ShellContext(
    val session: Session,
    val chooser: FolderChooser,
    val toolProblems: List<ToolProblem>,
    /** The export of the open sequence. Without it the Export button does nothing. */
    val exports: ExportController? = null,
    /** Asks where to save the video; null when cancelled. */
    val chooseExportFolder: (startFolder: String) -> java.nio.file.Path? = { null },
    /** The card import dialog; without it the import buttons do nothing. */
    val cardImport: CardImportController? = null,
    /** Asks for a folder with a title; null when cancelled. */
    val chooseImportFolder: (title: String, startFolder: String) -> java.nio.file.Path? = { _, _ -> null },
    val copyToClipboard: (String) -> Unit = {},
    /** Quits the app. Called once the user has agreed to stop a running export. */
    val quit: () -> Unit = {},
    /** The Suggest Keyframes dialog of the open sequence. Without it the menu item and button do nothing. */
    internal val suggest: SuggestController? = null,
    /** The Export Test Data dialog. Without it the menu item does nothing. */
    val testData: TestDataCopyController? = null,
)

@Composable
fun Workspace(
    mode: ViewMode = ViewMode.FRAME,
    layout: PanelLayout = PanelLayout(),
    select: (ViewMode) -> Unit = {},
    update: (PanelLayout) -> Unit = {},
    shell: ShellContext? = null,
    app: AppState? = shell?.session?.app,
    /** Holds the frame window while the frame is popped out: called with its title and content (see [FrameWindowContent]). */
    frameWindow: @Composable (title: String, content: @Composable () -> Unit) -> Unit = { _, _ -> },
) {
    KeylapseTheme {
        // Only what the views are built from: a slider step publishes a new project but leaves this equal, so nothing here recomposes.
        val sequence = app?.let { rememberShape(it).value?.sequence }
        val metadata = shell?.session?.details?.collectAsState()?.value?.infos.orEmpty()
        val previews = shell?.session?.let { rememberPreviews(it, sequence) }
        val queues = previews?.active?.collectAsState()?.value
        val queue = queues?.normal
        val browser = app?.let { rememberBrowser(it, queue, metadata, queues?.boosted, previews?.let { p -> p::setView }) }
        val hover = remember { HoveredValue() }
        // The preview handler runs before the frame browser sees Up and Down.
        val navigation = if (browser == null) Modifier else Modifier.focusRequester(browser.focus)
            .onPreviewKeyEvent(hover::handle).onKeyEvent(browser::navigate).focusable()
        // With nothing focused no key arrives: take the focus when the pointer comes to a value, unless the user is typing.
        LaunchedEffect(browser, hover.hovered?.cliName) {
            if (hover.hovered != null && !hover.typing) runCatching { browser?.focus?.requestFocus() }
        }
        val status = shell?.session?.engines?.status?.collectAsState()?.value
        val controls = remember(status?.installed, status?.option) { shell?.session?.engines?.controls().orEmpty() }
        val boostValues = remember(status?.installed, status?.option) { shell?.session?.engines?.boostValues() }
        LaunchedEffect(app, status?.installed, status?.option) {
            if (app != null && shell != null) app.setBoostBlocked(withContext(Dispatchers.IO) { shell.session.engines.boostBlock() })
        }
        val stripState = rememberLazyListState()
        // A frame that has stayed the current one with playback stopped counts as reviewed (see AppState.reviewTick).
        if (app != null) LaunchedEffect(app) { while (true) { delay(250); app.reviewTick() } }
        val viewer = shell?.let { rememberViewer(it.session, mode, previews) }
        val detached = app?.frameDetached?.collectAsState()?.value == true
        val name = sequence?.project?.sourceFolder?.let { java.nio.file.Path.of(it).fileName?.toString() }
        // One viewer for both windows: no second viewer and no second preview queues.
        if (detached && viewer != null) frameWindow("Keylapse – ${name ?: "Frame"}") { FrameWindowContent(viewer, browser) }
        val dropping = if (shell != null) Modifier.folderDrop(shell.session, shell.cardImport?.let { it::openWith }) else Modifier
        shell?.exports?.let { exports ->
            LaunchedEffect(sequence?.file) { exports.checkForResume(); exports.recompute(); exports.loadRecords() }
        }
        // The Recent list shows the last known state of each sequence; the session keeps it and writes it sparingly.
        if (shell != null && sequence != null) {
            val id = sequence.project.engine.id
            val progress = previews?.progress
            val records = shell.exports?.records
            LaunchedEffect(shell, sequence.file, id, progress, records) {
                combine(progress ?: MutableStateFlow(emptyMap()), records ?: MutableStateFlow(emptyMap())) { p, r -> p[id] to r[id] }
                    .collect { (p, r) -> shell.session.updateLive(sequence.file, p, r) }
            }
        }
        val steps = if (shell == null) null else remember(shell, previews) {
            StepsFeed(
                previews?.progress ?: MutableStateFlow(emptyMap()), previews?.held ?: MutableStateFlow(false),
                shell.session.app.deflicker.controls, shell.exports?.run ?: MutableStateFlow(ExportRun.Idle),
                shell.exports?.records ?: MutableStateFlow(emptyMap()),
            )
        }
        BoxWithConstraints(navigation.fillMaxSize().background(KeylapseColors.Background).then(dropping)) {
            val horizontal = maxWidth.value.toInt() - 320
            val vertical = maxHeight.value.toInt() - 40 - 34 - 180
            val (left, right) = layout.fit(Area.LEFT, Area.RIGHT, horizontal)
            val (curves, strip) = layout.fit(Area.CURVES, Area.STRIP, vertical)
            Column(Modifier.fillMaxSize()) {
                TopBar(mode, select, name ?: "No sequence",
                    onExport = shell?.exports?.takeIf { sequence != null }?.let { it::open }, detached = detached)
                shell?.exports?.let { ExportStrip(it) }
                Row(Modifier.weight(1f).fillMaxWidth()) {
                    if (left > 0) {
                        if (shell == null) LeftPanel((left - 6).dp, layout, update)
                        else SessionLeftPanel((left - 6).dp, layout, update, shell, steps)
                        Handle(Area.LEFT, left, horizontal - right, layout, update)
                    }
                    Box(Modifier.weight(1f).fillMaxHeight().background(KeylapseColors.Canvas).padding(10.dp)) {
                        if (shell != null && sequence == null) StartScreen(shell.session, shell.chooser, shell.toolProblems, shell.cardImport?.let { it::open })
                        else views.getValue(mode).Content(viewer, browser, controls)
                    }
                    if (right > 0) {
                        Handle(Area.RIGHT, right, horizontal - left, layout, update)
                        // The histogram reads the photo itself, so the photo's change reaches the panel and not this function.
                        val preview = { viewer?.picture(shell?.session?.app?.currentFrame?.value ?: 1)?.bitmap }
                        RightPanel((right - 6).dp, layout, update, shell?.let { RightPanelContext(it.session, controls, preview, viewer, hover, boostValues) })
                    }
                }
                val engineSwitch = if (shell == null || app == null) null else remember(shell, app, previews) {
                    EngineSwitchModel(app, previews?.progress ?: MutableStateFlow(emptyMap())) { id ->
                        EngineKind.parse(id)?.let(shell.session.engines::chooseInBackground)
                    }
                }
                Playback(viewer, browser, engineSwitch, updateAndPreview = shell?.let { sh -> { sh.session.app.sequencePreview.updateAndPreview(sh.session::deflickerEngine) } } ?: {})
                if (curves > 0) {
                    Handle(Area.CURVES, curves, vertical - strip, layout, update)
                    if (browser != null && app != null) {
                        CurvesStrip(app, stripState, (strip - 6).dp, (curves - 6).dp, metadata, queue, controls)
                    } else Curves((curves - 6).dp)
                }
                if (strip > 0) {
                    Handle(Area.STRIP, strip, vertical - curves, layout, update)
                    if (browser != null) ThumbnailStrip(browser, (strip - 6).dp, stripState)
                    else Spacer(Modifier.fillMaxWidth().height((strip - 6).dp).background(KeylapseColors.Panel))
                }
            }
            shell?.suggest?.let { suggest ->
                val shown by suggest.state.collectAsState()
                val frames = shown.plan?.map { it.frame }?.toSet().orEmpty()
                DisposableEffect(browser, frames) {
                    browser?.extra = frames
                    onDispose { browser?.extra = emptySet() }
                }
                SuggestOverlay(suggest) { frame, modifier ->
                    if (browser != null) browser.Tile(frame, modifier) else Box(modifier.background(KeylapseColors.Graph))
                }
            }
            shell?.exports?.let { ExportOverlay(it, shell.chooseExportFolder, shell.copyToClipboard, shell.quit, showDeflicker = { update(layout.reveal(StepKind.Deflicker)) }) }
            shell?.let { SwitchEngineOverlay(it.session.engines) }
            shell?.cardImport?.let { CardImportOverlay(it, shell.chooseImportFolder) }
            shell?.testData?.let { TestDataOverlay(it, shell.quit) }
        }
    }
}

/** The frame window's content: only the photo and its zoom controls. Testable without a `Window`. */
@Composable
internal fun FrameWindowContent(viewer: Viewer, browser: FrameBrowser? = null, focus: FocusRequester = remember { FocusRequester() }) {
    // Its own focus requester: browser.focus belongs to the main window. Up and Down follow the single-photo rule (columns = 0).
    val keys = if (browser == null) Modifier
    else Modifier.focusRequester(focus).onKeyEvent { browser.navigate(it, 0) }.focusable()
    LaunchedEffect(browser) {
        // A request before the node is placed can succeed without taking the focus, so ask again on the next frames.
        if (browser != null) repeat(3) { withFrameNanos { }; runCatching { focus.requestFocus() } }
    }
    KeylapseTheme {
        Box(keys.fillMaxSize().background(KeylapseColors.Canvas).padding(10.dp)) { FrameView(viewer, detached = true) }
    }
}

@Composable
private fun Handle(area: Area, size: Int, limit: Int, layout: PanelLayout, update: (PanelLayout) -> Unit) {
    val side = area == Area.LEFT || area == Area.RIGHT
    val density = LocalDensity.current.density
    val cursor = if (side) Cursor.E_RESIZE_CURSOR else Cursor.N_RESIZE_CURSOR
    val bounds = if (side) Modifier.width(6.dp).fillMaxHeight() else Modifier.height(6.dp).fillMaxWidth()
    // Several pointer events can arrive before the next composition.
    var target by remember(area) { mutableFloatStateOf(size.toFloat()) }
    val drag = rememberDraggableState { delta ->
        val signed = if (area == Area.LEFT) delta else -delta
        target = (target + signed / density).coerceIn(
            area.range.first.toFloat(), minOf(limit, area.range.last).toFloat(),
        )
        update(layout.resize(area, target.roundToInt()))
    }
    Spacer(
        bounds.background(KeylapseColors.Border)
            .pointerHoverIcon(PointerIcon(Cursor.getPredefinedCursor(cursor)))
            .draggable(
                drag,
                if (side) Orientation.Horizontal else Orientation.Vertical,
                onDragStarted = { target = size.toFloat() },
            ),
    )
}
