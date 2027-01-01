package io.github.brianm998.keylapse.app.ui.left

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.brianm998.keylapse.app.ToolProblem
import io.github.brianm998.keylapse.app.state.BitDepth
import io.github.brianm998.keylapse.app.state.Session
import io.github.brianm998.keylapse.app.state.StepKind
import io.github.brianm998.keylapse.app.state.ViewMode
import io.github.brianm998.keylapse.app.theme.KeylapseColors
import io.github.brianm998.keylapse.app.ui.shell.Group
import io.github.brianm998.keylapse.app.ui.shell.Label
import io.github.brianm998.keylapse.app.ui.shell.Panel
import io.github.brianm998.keylapse.app.ui.shell.PanelLayout
import io.github.brianm998.keylapse.app.ui.shell.Section
import io.github.brianm998.keylapse.app.ui.shell.ShellContext
import io.github.brianm998.keylapse.app.ui.start.Note
import io.github.brianm998.keylapse.app.ui.start.ToolHelp
import io.github.brianm998.keylapse.verify.EngineKind

/** What the left panel can ask for. [from] connects it to a [Session]; tests give their own. */
class LeftPanelActions(
    val chooseFrame: (Int) -> Unit = {},
    val jumpToHistory: (Int) -> Unit = {},
    val chooseEngine: (EngineKind) -> Unit = {},
    val runCheck: () -> Unit = {},
    val acceptVersionChange: () -> Unit = {},
    val declineVersionChange: () -> Unit = {},
    val suggestKeyframes: () -> Unit = {},
    val markAllReviewed: () -> Unit = {},
    val showFrameView: () -> Unit = {},
    val openExport: () -> Unit = {},
    val previewSequence: () -> Unit = {},
) {
    companion object {
        fun from(session: Session, export: (() -> Unit)? = null, suggest: (() -> Unit)? = null) = LeftPanelActions(
            chooseFrame = session.app::chooseFrame,
            jumpToHistory = session.app::jumpToHistory,
            chooseEngine = { session.engines.chooseInBackground(it) },
            runCheck = session::runEngineCheck,
            acceptVersionChange = { session.engines.acceptVersionChangeInBackground() },
            declineVersionChange = session.engines::declineVersionChange,
            suggestKeyframes = suggest ?: {},
            markAllReviewed = { session.app.markAllReviewed() },
            showFrameView = { session.app.setViewMode(ViewMode.FRAME) },
            openExport = export ?: {},
            previewSequence = { session.app.sequencePreview.request() },
        )
    }
}

/** The left panel fed by a [Session]: it follows the open sequence, the engine, the history and the current frame. */
@Composable
internal fun SessionLeftPanel(width: Dp, layout: PanelLayout, update: (PanelLayout) -> Unit, shell: ShellContext, steps: StepsFeed? = null) {
    val session = shell.session
    val sequence by session.app.sequence.collectAsState()
    val details by session.details.collectAsState()
    val report by session.sourceReport.collectAsState()
    val engine by session.engines.status.collectAsState()
    val history by session.app.history.collectAsState()
    val frame by session.app.currentFrame.collectAsState()
    val model = LeftPanelModel.build(sequence, details, report, engine, history, frame)
    val actions = remember(session, shell.suggest, shell.exports) {
        LeftPanelActions.from(session, export = shell.exports?.let { e -> { e.open() } }, suggest = shell.suggest?.let { s -> { s.open(); Unit } })
    }
    LeftPanel(width, layout, update, model, actions, shell.toolProblems, steps)
}

/** The left panel: sequence details, engine, keyframes, history and the current frame's metadata. */
@Composable
internal fun LeftPanel(
    width: Dp,
    layout: PanelLayout,
    update: (PanelLayout) -> Unit,
    model: LeftPanelModel? = null,
    actions: LeftPanelActions = LeftPanelActions(),
    toolProblems: List<ToolProblem> = emptyList(),
    steps: StepsFeed? = null,
) {
    Panel(width) {
        if (model == null) {
            Section(Group.Sequence, layout, update) { Label("No sequence open") }
            Section(Group.Engine, layout, update) { Label("No engine selected") }
            Section(Group.Keyframes, layout, update) { Label("No keyframes") }
            Section(Group.History, layout, update) { Label("No edits") }
            return@Panel
        }
        if (steps != null && model.project != null) {
            Section(Group.Steps, layout, update) { StepsGroup(model.project, steps) { kind -> openStep(kind, layout, update, actions) } }
        }
        Section(Group.Sequence, layout, update) { SequenceGroup(model) }
        Section(Group.Engine, layout, update) { EngineGroup(model, actions, toolProblems) }
        Section(Group.Keyframes, layout, update) { KeyframeGroup(model, actions) }
        Section(Group.History, layout, update) { HistoryGroup(model, actions) }
        Section(Group.Metadata, layout, update) { MetadataGroup(model) }
    }
}

@Composable
private fun Rows(rows: List<Pair<String, String>>) {
    for ((name, value) in rows) {
        Row(Modifier.fillMaxWidth().padding(vertical = 1.dp)) {
            Box(Modifier.width(78.dp)) { Label(name) }
            Note(value, bright = true, modifier = Modifier.weight(1f))
        }
    }
}

@Composable
private fun SequenceGroup(model: LeftPanelModel) {
    if (!model.hasSequence) {
        Label("No sequence open")
        return
    }
    Rows(model.sequence)
    for (note in model.sourceNotes) Note(note, bright = true, modifier = Modifier.padding(top = 6.dp))
    for (group in model.issues) {
        Note(group.title, bright = true, modifier = Modifier.padding(top = 6.dp))
        for (line in group.lines.take(ISSUE_LINES)) Note(line)
        if (group.lines.size > ISSUE_LINES) Note("and ${group.lines.size - ISSUE_LINES} more")
    }
}

@Composable
private fun EngineGroup(model: LeftPanelModel, actions: LeftPanelActions, toolProblems: List<ToolProblem>) {
    val engine = model.engine
    val ref = engine.installed
    Rows(listOf("Engine" to (ref?.let { "${it.id} ${it.version}" } ?: "none"), "Final bit depth" to (engine.bitDepth?.text ?: NONE)))
    val depth = engine.bitDepth
    if (depth is BitDepth.NotChecked || depth is BitDepth.CheckFailed) {
        if (model.hasSequence) {
            ActionButton(if (depth is BitDepth.NotChecked) "Run the check" else "Run the check again", actions.runCheck)
        } else {
            Note("Open a sequence to run the check.")
        }
    }
    engine.checkError?.let { Note(it, bright = true, modifier = Modifier.padding(top = 4.dp)) }
    engine.versionChange?.let { change ->
        Column(Modifier.fillMaxWidth().padding(top = 6.dp).background(KeylapseColors.Selected, RoundedCornerShape(4.dp)).padding(8.dp)) {
            Note(change.warning, bright = true)
            ActionButton("Use ${change.installed.version} and render every frame again", actions.acceptVersionChange)
            ActionButton("Close the project", actions.declineVersionChange)
        }
    }
    engine.problem?.let { Note(it, bright = true, modifier = Modifier.padding(top = 4.dp)) }
    engine.switchProblem?.let { Note("Not switched: $it", bright = true, modifier = Modifier.padding(top = 4.dp)) }
    Spacer(Modifier.height(6.dp))
    for (row in engine.rows) {
        val pick = Modifier.fillMaxWidth().let { if (row.available && !row.selected) it.clickable { actions.chooseEngine(row.kind) } else it }
        Column(pick.padding(vertical = 3.dp)) {
            Label((if (row.selected) "●  " else "○  ") + row.name + if (row.isDefault) "  (default)" else if (!row.available) "  (not available)" else "", dim = !row.available)
            Note(row.note)
        }
    }
    if (engine.rows.none { it.available }) ToolHelp(toolProblems)
}

@Composable
private fun KeyframeGroup(model: LeftPanelModel, actions: LeftPanelActions) {
    if (model.hasSequence) ActionButton("Suggest keyframes…", actions.suggestKeyframes)
    if (model.keyframes.isEmpty()) {
        Label(if (model.hasSequence) "No keyframes yet" else "No keyframes")
        return
    }
    model.reviewSummary?.let { summary ->
        Note(summary, bright = true, modifier = Modifier.padding(top = 4.dp))
        ActionButton("Mark all reviewed", actions.markAllReviewed)
    }
    for (row in model.keyframes) {
        Box(Modifier.fillMaxWidth().background(if (row.isCurrent) KeylapseColors.Selected else KeylapseColors.Panel)
            .clickable { actions.chooseFrame(row.frame) }.padding(vertical = 3.dp, horizontal = 4.dp)) {
            Label((if (row.unreviewed) "◇ " else "") + "Frame ${row.frame}: ${row.controls}" + if (row.unreviewed) "  (to review)" else "", dim = !row.isCurrent)
        }
    }
}

@Composable
private fun HistoryGroup(model: LeftPanelModel, actions: LeftPanelActions) {
    if (model.history.isEmpty()) {
        Label("No edits")
        return
    }
    for (row in model.history) {
        Box(Modifier.fillMaxWidth().background(if (row.isCurrent) KeylapseColors.Selected else KeylapseColors.Panel)
            .clickable { actions.jumpToHistory(row.index) }.padding(vertical = 3.dp, horizontal = 4.dp)) {
            Label(row.label, dim = row.isUndone || !row.isCurrent)
        }
    }
}

@Composable
private fun MetadataGroup(model: LeftPanelModel) {
    if (model.metadata.isEmpty()) Label("No frame") else Rows(model.metadata)
}

@Composable
internal fun ActionButton(text: String, onClick: () -> Unit) {
    Box(Modifier.padding(top = 6.dp).background(KeylapseColors.Selected, RoundedCornerShape(4.dp))
        .clickable(onClick = onClick).padding(horizontal = 10.dp, vertical = 5.dp)) {
        Note(text, bright = true)
    }
}

private const val ISSUE_LINES = 6
private const val NONE = "—"
