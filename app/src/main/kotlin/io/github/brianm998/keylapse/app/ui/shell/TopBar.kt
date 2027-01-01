package io.github.brianm998.keylapse.app.ui.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import io.github.brianm998.keylapse.app.state.ViewMode
import io.github.brianm998.keylapse.app.theme.KeylapseColors

@Composable
internal fun TopBar(mode: ViewMode, select: (ViewMode) -> Unit, title: String = "No sequence", onExport: (() -> Unit)? = null, detached: Boolean = false) {
    Row(Modifier.fillMaxWidth().height(40.dp).background(KeylapseColors.Panel).padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f)) { Label(title) }
        views.forEach { (id, view) ->
            if (detached && id == ViewMode.FRAME) return@forEach
            val selected = id == mode
            Box(Modifier.background(if (selected) KeylapseColors.Selected else KeylapseColors.Panel, RoundedCornerShape(4.dp))
                .selectable(selected, role = Role.Tab) { select(id) }.padding(horizontal = 14.dp, vertical = 4.dp)) {
                Label(view.title, dim = !selected)
            }
        }
        Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
            if (onExport == null) Label("Export")
            else Box(Modifier.clickable(role = Role.Button, onClick = onExport).padding(horizontal = 10.dp, vertical = 4.dp)) { Label("Export", dim = false) }
        }
    }
}
