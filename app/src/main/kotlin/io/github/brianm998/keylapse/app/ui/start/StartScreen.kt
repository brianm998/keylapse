package io.github.brianm998.keylapse.app.ui.start

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.draganddrop.dragAndDropTarget
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draganddrop.DragAndDropEvent
import androidx.compose.ui.draganddrop.DragAndDropTarget
import androidx.compose.ui.draganddrop.awtTransferable
import androidx.compose.ui.unit.dp
import io.github.brianm998.keylapse.app.ToolProblem
import io.github.brianm998.keylapse.app.state.ImportState
import io.github.brianm998.keylapse.app.state.SequenceStatusStore
import io.github.brianm998.keylapse.app.state.Session
import io.github.brianm998.keylapse.app.theme.KeylapseColors
import io.github.brianm998.keylapse.app.ui.left.ActionButton
import io.github.brianm998.keylapse.app.ui.shell.Label
import java.awt.datatransfer.DataFlavor
import java.nio.file.Path

/** Does what the user asked: opens the folder or project. Shared by the dialog, recent list, menu and dropping. */
fun Session.perform(action: DropAction, onCard: ((Path) -> Unit)? = null) {
    when (action) {
        is DropAction.ImportCard -> if (onCard != null) onCard(action.folder) else importFolder(action.folder)
        is DropAction.ImportFolder -> importFolder(action.folder)
        is DropAction.OpenProject -> openProject(action.file)
        is DropAction.Refuse -> failWith(action.message)
    }
}

/** Lets the user drop a folder (or a project file) anywhere on the window. */
@OptIn(ExperimentalFoundationApi::class, ExperimentalComposeUiApi::class)
fun Modifier.folderDrop(session: Session, onCard: ((Path) -> Unit)? = null): Modifier = dragAndDropTarget(
    shouldStartDragAndDrop = { it.awtTransferable.isDataFlavorSupported(DataFlavor.javaFileListFlavor) },
    target = object : DragAndDropTarget {
        override fun onDrop(event: DragAndDropEvent): Boolean {
            val files = runCatching { event.awtTransferable.getTransferData(DataFlavor.javaFileListFlavor) as? List<*> }.getOrNull()
                ?: return false
            session.perform(DropAction.of(files.filterIsInstance<java.io.File>().map { it.toPath() }), onCard)
            return true
        }
    },
)

/** Shown in the middle of the window while no sequence is open. */
@Composable
fun StartScreen(session: Session, chooser: FolderChooser, toolProblems: List<ToolProblem>, onImportFromCard: (() -> Unit)? = null) {
    val state by session.importState.collectAsState()
    val recent by session.recent.collectAsState()
    val status by session.status.collectAsState()
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Column(Modifier.widthIn(max = 520.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Note("Open a folder of raw photos", bright = true)
            Note("Choose the folder, or drop it on this window.")
            val running = state as? ImportState.Running
            if (running == null) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ActionButton("Open folder…") { chooser.choose()?.let { session.importFolder(it) } }
                    if (onImportFromCard != null) ActionButton("Import from card…", onImportFromCard)
                }
            } else {
                Progress(running, session)
            }
            when (val s = state) {
                is ImportState.Failed -> Note(s.message, bright = true)
                ImportState.Cancelled -> Note("Cancelled. Nothing was changed in the source folder.", bright = true)
                else -> {}
            }
            if (recent.isNotEmpty()) {
                Note("Recent", bright = true, modifier = Modifier.padding(top = 12.dp))
                for (entry in recent) {
                    Box(Modifier.fillMaxWidth().clickable { session.openProject(entry.file) }.padding(vertical = 3.dp)) {
                        Column {
                            Label(entry.label, dim = false)
                            status[SequenceStatusStore.key(entry.file)]?.let { Label(it.line(), dim = true) }
                        }
                    }
                }
            }
            ToolHelp(toolProblems)
        }
    }
}

@Composable
private fun Progress(running: ImportState.Running, session: Session) {
    Note(if (running.total > 0) "${running.what}: ${running.done} of ${running.total}" else running.what, bright = true)
    LinearProgressIndicator(
        progress = { running.fraction },
        modifier = Modifier.fillMaxWidth(),
        color = KeylapseColors.Text,
        trackColor = KeylapseColors.Selected,
    )
    ActionButton("Cancel", session::cancel)
}
