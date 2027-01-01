package io.github.brianm998.keylapse.app.ui.left

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.brianm998.keylapse.app.state.DeflickerControls
import io.github.brianm998.keylapse.app.state.ExportRun
import io.github.brianm998.keylapse.app.state.PreviewEstimate
import io.github.brianm998.keylapse.app.state.SequenceSteps
import io.github.brianm998.keylapse.app.state.Step
import io.github.brianm998.keylapse.app.state.StepKind
import io.github.brianm998.keylapse.app.state.StepState
import io.github.brianm998.keylapse.app.theme.KeylapseColors
import io.github.brianm998.keylapse.app.thumbs.EngineProgress
import io.github.brianm998.keylapse.app.ui.shell.Area
import io.github.brianm998.keylapse.app.ui.shell.Group
import io.github.brianm998.keylapse.app.ui.shell.Label
import io.github.brianm998.keylapse.app.ui.shell.PanelLayout
import io.github.brianm998.keylapse.app.ui.start.Note
import io.github.brianm998.keylapse.project.Project
import io.github.brianm998.keylapse.project.RenderEntry
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine

/** The live facts behind the Steps group. Each is collected inside the group, so progress recomposes nothing else. */
internal class StepsFeed(
    val progress: StateFlow<Map<String, EngineProgress>> = MutableStateFlow(emptyMap()),
    /** True while rendering is held back (playback, a slider drag). */
    val held: Flow<Boolean> = MutableStateFlow(false),
    val deflicker: StateFlow<DeflickerControls> = MutableStateFlow(DeflickerControls()),
    val export: StateFlow<ExportRun> = MutableStateFlow(ExportRun.Idle),
    val records: StateFlow<Map<String, RenderEntry>> = MutableStateFlow(emptyMap()),
    val nowMillis: () -> Long = System::currentTimeMillis,
)

@Composable
internal fun StepsGroup(project: Project, feed: StepsFeed, click: (StepKind) -> Unit) {
    val id = project.engine.id
    val all by feed.progress.collectAsState()
    val controls by feed.deflicker.collectAsState()
    val run by feed.export.collectAsState()
    val records by feed.records.collectAsState()
    val held by feed.held.collectAsState(false)
    val progress = all[id]
    val estimate = remember(feed, id) { PreviewEstimate() }
    // The estimate needs the time of each change, so it is fed from the flow and not from the composition.
    var left by remember(estimate) { mutableStateOf<Long?>(null) }
    val frames = project.frames.size
    LaunchedEffect(estimate, feed, frames) {
        combine(feed.progress, feed.held) { p, h -> p[id] to h }.collect { (p, h) ->
            if (p != null) {
                estimate.observe(feed.nowMillis(), p.ready, p.waiting, h)
                left = estimate.secondsLeft((frames - p.ready - p.failed).coerceAtLeast(0), h)
            }
        }
    }
    val steps = SequenceSteps.derive(project, progress, controls, records[id], run, left.takeUnless { held })
    for (step in steps) StepRow(step) { click(step.kind) }
}

@Composable
private fun StepRow(step: Step, click: () -> Unit) {
    val attention = step.state == StepState.NeedsAttention
    Row(
        Modifier.fillMaxWidth().clickable(onClick = click).padding(vertical = 3.dp, horizontal = 4.dp)
            .semantics(mergeDescendants = true) { contentDescription = step.description },
    ) {
        Box(Modifier.width(18.dp)) { Label(step.state.symbol, dim = step.state == StepState.NotStarted) }
        Box(Modifier.width(78.dp)) { Label(step.kind.title, dim = false) }
        Note(step.text, bright = attention || step.state == StepState.Working, modifier = Modifier.weight(1f))
    }
}

/** What a click on [kind] reveals in the layout; the part that is not layout is [LeftPanelActions]. */
internal fun PanelLayout.reveal(kind: StepKind): PanelLayout = when (kind) {
    StepKind.Keyframes -> expand(Group.Keyframes)
    StepKind.Deflicker -> show(Area.RIGHT).expand(Group.Deflicker)
    StepKind.Preview, StepKind.Export -> this
}

internal fun openStep(kind: StepKind, layout: PanelLayout, update: (PanelLayout) -> Unit, actions: LeftPanelActions) {
    val revealed = layout.reveal(kind)
    if (revealed != layout) update(revealed)
    when (kind) {
        StepKind.Preview -> { actions.showFrameView(); actions.previewSequence() }
        StepKind.Export -> actions.openExport()
        else -> {}
    }
}
