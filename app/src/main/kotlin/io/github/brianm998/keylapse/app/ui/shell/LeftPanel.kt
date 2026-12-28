package io.github.brianm998.keylapse.app.ui.shell

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import io.github.brianm998.keylapse.app.theme.KeylapseColors

@Composable
internal fun LeftPanel(width: Dp, layout: PanelLayout, update: (PanelLayout) -> Unit) {
    Panel(width) {
        Section(Group.Sequence, layout, update) { Label("No sequence open") }
        Section(Group.Engine, layout, update) { Label("No engine selected") }
        Section(Group.Keyframes, layout, update) { Label("No keyframes") }
        Section(Group.History, layout, update) { Label("No edits") }
    }
}
