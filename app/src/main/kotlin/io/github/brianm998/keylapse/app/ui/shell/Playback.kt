package io.github.brianm998.keylapse.app.ui.shell

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.layout.SubcomposeLayout
import io.github.brianm998.keylapse.app.playback.engineLabel
import io.github.brianm998.keylapse.app.thumbs.EngineProgress
import io.github.brianm998.keylapse.project.Project
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import io.github.brianm998.keylapse.app.state.AppState
import io.github.brianm998.keylapse.app.state.FrameFilter
import io.github.brianm998.keylapse.app.state.PlaybackState
import io.github.brianm998.keylapse.app.state.SequencePreview
import io.github.brianm998.keylapse.app.state.SequencePreviewState
import io.github.brianm998.keylapse.app.state.deflickerNotice
import io.github.brianm998.keylapse.app.ui.right.deflickerStatusLine
import androidx.compose.ui.semantics.Role
import io.github.brianm998.keylapse.app.thumbs.FrameBrowser
import io.github.brianm998.keylapse.app.theme.KeylapseColors
import io.github.brianm998.keylapse.app.ui.frame.Action
import io.github.brianm998.keylapse.app.ui.frame.Viewer

@Composable
internal fun Playback(
    viewer: Viewer?, browser: FrameBrowser? = null, engines: EngineSwitchModel? = null,
    updateAndPreview: () -> Unit = {},
) {
    // The bar itself is fixed; only the transport controls scroll, so the selector stays visible at the right end.
    // The selector keeps its intrinsic width. When it does not fit in full, its gaps and the keyframe count are dropped
    // (a compact form), so the result never depends on one platform's font widths.
    val left: @Composable () -> Unit = {
        Row(Modifier.horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
            if (viewer == null) Idle(browser) else Transport(viewer, browser, updateAndPreview)
        }
    }
    val bar = Modifier.fillMaxWidth().height(34.dp).background(KeylapseColors.Panel).padding(horizontal = 14.dp)
    SubcomposeLayout(bar) { constraints ->
        val width = constraints.maxWidth
        val height = constraints.maxHeight
        val loose = Constraints(maxHeight = height)
        fun right(compact: Boolean) = subcompose(compact) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (engines != null) EngineSwitch(engines, compact)
                if (browser != null) FilterSwitch(browser, compact)
            }
        }.map { it.measure(loose) }
        var group = right(false)
        if (group.sumOf { it.width } > width) group = right(true)
        val rightWidth = group.sumOf { it.width }
        val leftPlaceable = subcompose("left", left).map {
            it.measure(Constraints(maxWidth = (width - rightWidth).coerceAtLeast(0), maxHeight = height))
        }
        layout(width, height) {
            leftPlaceable.forEach { it.place(0, (height - it.height) / 2) }
            group.forEach { it.place((width - rightWidth).coerceAtLeast(0), (height - it.height) / 2) }
        }
    }
}

@Composable
private fun Idle(browser: FrameBrowser?) {
    val position = browser?.let { "${it.current} / ${it.count}" } ?: "– / –"
    Label("Play      |‹      ›|        frame index: $position")
    if (browser != null) { BoostButton(browser.app); DeflickerButton(browser.app) }
}

@Composable
private fun Transport(viewer: Viewer, browser: FrameBrowser?, updateAndPreview: () -> Unit) {
    val player = viewer.player
    val state by viewer.app.playback.collectAsState()
    val playing = state == PlaybackState.PLAYING
    Action(if (playing) "Pause" else "Play") { if (playing) player.pause() else player.play() }
    Action("Previous") { player.step(-1) }
    Action("Next") { player.step(1) }
    val project by viewer.app.sequence.collectAsState()
    // Reading the sequence makes these recompose when keyframes change.
    val hasPrevious = project != null && viewer.app.previousKeyframe() != null
    val hasNext = project != null && viewer.app.nextKeyframe() != null
    Box(Modifier.alpha(if (hasPrevious) 1f else 0.4f)) { Action("◆‹ Keyframe") { if (hasPrevious) viewer.app.jumpToPreviousKeyframe() } }
    Box(Modifier.alpha(if (hasNext) 1f else 0.4f)) { Action("Keyframe ›◆") { if (hasNext) viewer.app.jumpToNextKeyframe() } }
    FrameIndexField(viewer.app, viewer.count, browser)
    Box {
        var expanded by remember { mutableStateOf(false) }
        Action("${player.fps} fps ▾") { expanded = true }
        DropdownMenu(expanded, onDismissRequest = { expanded = false }) {
            for (rate in listOf(12, 24, 25, 30, 48, 60)) {
                DropdownMenuItem(text = { Label("$rate fps", rate != player.fps) }, onClick = {
                    player.rate(rate)
                    expanded = false
                })
            }
        }
    }
    Action("Loop", player.loop) { player.loop = !player.loop }
    BoostButton(viewer.app)
    DeflickerButton(viewer.app)
    SequencePreviewControl(viewer.app, updateAndPreview)
    if (player.dropped > 0) Label("   ${player.dropped} dropped")
}

/**
 * Preview Sequence: the button, and while it waits the progress with Play now and Cancel. The frames that failed are
 * listed before and after playing; a click on a number goes to that frame. Only the first few numbers are shown.
 */
@Composable
internal fun SequencePreviewControl(app: AppState, updateAndPreview: () -> Unit = {}) {
    val state by app.sequencePreview.state.collectAsState()
    val project = app.sequence.collectAsState().value?.project
    val notice = project?.let { deflickerNotice(it) }
    Label("   ")
    when (val s = state) {
        is SequencePreviewState.UpdatingDeflicker -> {
            val progress = app.deflicker.controls.collectAsState().value.progress
            Label("Preview Sequence: ${progress?.let { deflickerStatusLine(it) } ?: "Updating deflicker…"}  ")
            Action("Cancel") { app.sequencePreview.cancel() }
        }
        is SequencePreviewState.Waiting -> {
            Label("Preview Sequence: ${SequencePreview.waitingText(s)}  ")
            Action("Play now") { app.sequencePreview.playNow() }
            Action("Cancel") { app.sequencePreview.cancel() }
            FailedFrames(app, s.failed)
        }
        is SequencePreviewState.Playing -> {
            Label("Preview Sequence  ")
            FailedFrames(app, s.failed)
        }
        is SequencePreviewState.Finished -> {
            Action("Preview Sequence") { app.sequencePreview.request() }
            UpdateNotice(notice, updateAndPreview)
            FailedFrames(app, s.failed)
        }
        is SequencePreviewState.Idle -> {
            Action("Preview Sequence") { app.sequencePreview.request() }
            UpdateNotice(notice, updateAndPreview)
            s.message?.let { Label("  $it") }
        }
    }
}

/** "Deflicker is out of date" or "Deflicker not applied", with the one-click way to bring the sequence up to date. */
@Composable
private fun UpdateNotice(notice: String?, updateAndPreview: () -> Unit) {
    if (notice == null) return
    Label("  $notice  ")
    Action("Update and preview") { updateAndPreview() }
}

@Composable
private fun FailedFrames(app: AppState, failed: List<Int>) {
    if (failed.isEmpty()) return
    Label("  ${SequencePreview.failedText(failed)}: ")
    for (frame in failed.take(MAX_FAILED_SHOWN)) Action("$frame") { app.chooseFrame(frame) }
    if (failed.size > MAX_FAILED_SHOWN) Label(" and ${failed.size - MAX_FAILED_SHOWN} more")
}

private const val MAX_FAILED_SHOWN = 8

/** The Boost switch; the View menu item and its shortcut change the same state. Disabled with the reason when the engine lacks a control. */
@Composable
internal fun BoostButton(app: AppState) {
    val on by app.boost.collectAsState()
    val blocked by app.boostBlocked.collectAsState()
    Label("   ")
    Box(Modifier.alpha(if (blocked == null) 1f else 0.4f)) {
        Action("Boost", on, Role.Switch) { app.toggleBoost() }
    }
    if (blocked != null) Label("  $blocked")
}

/**
 * The Deflicker switch: the Frame view and playback show the corrected pictures (on) or the same edit without the
 * deflicker correction (off). A view setting only. Dimmed and inert while the active engine has no offsets.
 */
@Composable
internal fun DeflickerButton(app: AppState) {
    val shown by app.deflickerShown.collectAsState()
    val open by app.sequence.collectAsState()
    val usable = open?.project?.deflicker?.offsets?.isNotEmpty() == true
    Label("  ")
    Box(Modifier.alpha(if (usable) 1f else 0.4f)) {
        Action("Deflicker", shown && usable, Role.Switch) { if (usable) app.toggleDeflicker() }
    }
}

/** The `All frames | Keyframes` segmented control, with the number of frames shown beside it when the filter is on. It is a view setting only. */
@Composable
internal fun FilterSwitch(browser: FrameBrowser, compact: Boolean = false) {
    val filter by browser.app.frameFilter.collectAsState()
    fun choose(value: FrameFilter) {
        browser.app.setFrameFilter(value)
        browser.focus.requestFocus()
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        // The keyframe number sits left of the control so the two choices never move.
        if (!compact) KeyframeNumber(browser)
        Row(Modifier.clip(RoundedCornerShape(5.dp)).border(1.dp, KeylapseColors.Selected, RoundedCornerShape(5.dp))) {
            Action("All frames", filter == FrameFilter.ALL, Role.RadioButton) { choose(FrameFilter.ALL) }
            Action("Keyframes", filter == FrameFilter.KEYFRAMES, Role.RadioButton) { choose(FrameFilter.KEYFRAMES) }
        }
    }
}

/**
 * The current keyframe's number and the number of keyframes, such as `21/30`, in a width that fits the widest
 * text for that count, so nothing beside it moves. Reads the current frame here so playback recomposes only this.
 */
@Composable
private fun KeyframeNumber(browser: FrameBrowser) {
    val list = browser.keyframeList
    if (list.size == 0) return
    val text = keyframeNumberText(list.positionOf(browser.current), list.size)
    Box {
        // Invisible copy of the widest text reserves the width.
        Box(Modifier.alpha(0f)) { Label(keyframeNumberWidest(list.size)) }
        Label(text)
    }
    Label("   ")
}

/** `K/N` for the 0-based [position] among [size] keyframes, `–/N` when the current frame is not one, nothing without keyframes. */
internal fun keyframeNumberText(position: Int, size: Int): String =
    if (size <= 0) "" else "${if (position >= 0) (position + 1).toString() else "–"}/$size"

/** The widest text [keyframeNumberText] gives for [size] keyframes: every digit as 8, which is among the widest. */
internal fun keyframeNumberWidest(size: Int): String = if (size <= 0) "" else "8".repeat(size.toString().length) + "/" + size

/** The engines that are set up (have a keyframe), in a fixed order that does not change with the active one. */
internal fun setUpEngineIds(project: Project?): List<String> = project?.setUpEngines?.map { it.id }?.sorted().orEmpty()

/** The set-up engine after the active one, wrapping round; null when fewer than two are set up. */
internal fun nextSetUpEngine(project: Project?): String? {
    val ids = setUpEngineIds(project)
    if (ids.size < 2 || project == null) return null
    return ids[(ids.indexOf(project.engine.id) + 1) % ids.size]
}

/** What the engine switch needs: the sequence, the previews' progress and the one way to switch (the left panel's). */
internal class EngineSwitchModel(
    val app: AppState,
    val progress: StateFlow<Map<String, EngineProgress>> = MutableStateFlow(emptyMap()),
    val choose: (String) -> Unit,
)

/**
 * The segmented control of the engines that are set up; nothing with fewer than two. An engine whose previews are
 * not all finished shows how many are, such as "412 of 832", in its own choice.
 */
@Composable
internal fun EngineSwitch(model: EngineSwitchModel, compact: Boolean = false) {
    val sequence by model.app.sequence.collectAsState()
    val progress by model.progress.collectAsState()
    val project = sequence?.project
    val ids = setUpEngineIds(project)
    if (project == null || ids.size < 2) return
    val total = project.frames.size
    // The count sits inside its engine's choice, so it is always beside the engine it belongs to.
    fun name(id: String) = progress[id]?.ready?.takeIf { it < total }?.let { "${engineLabel(id)}  $it of $total" } ?: engineLabel(id)
    Row(verticalAlignment = Alignment.CenterVertically) {
        if (!compact) Label("   ")
        Row(Modifier.clip(RoundedCornerShape(5.dp)).border(1.dp, KeylapseColors.Selected, RoundedCornerShape(5.dp))) {
            for (id in ids) Action(name(id), id == project.engine.id, Role.RadioButton) { if (id != project.engine.id) model.choose(id) }
        }
        if (compact) Spacer(Modifier.width(6.dp)) else Label("   ")
    }
}
