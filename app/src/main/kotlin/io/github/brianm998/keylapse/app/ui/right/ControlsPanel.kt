package io.github.brianm998.keylapse.app.ui.right

import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.brianm998.keylapse.app.theme.KeylapseColors
import io.github.brianm998.keylapse.app.ui.shell.Label
import io.github.brianm998.keylapse.engine.ControlSpec

/**
 * The collapsible slider groups, built only from the controls the engine publishes. Say which frame is
 * edited, then one group per group name of the list.
 */
@Composable
internal fun ControlsPanel(model: ControlsModel, hover: HoveredValue? = null, lockedAt: (ControlSpec) -> Double? = { null }, actionsFor: (ControlSpec) -> SliderActions) {
    var folded by remember { mutableStateOf(setOf<String>()) }
    Column(Modifier.fillMaxWidth()) {
        Label(model.editNote, dim = false)
        Spacer(Modifier.height(6.dp))
        if (model.groups.isEmpty()) Label("The engine offers no controls")
        for (group in model.groups) {
            val closed = group.name in folded
            Column(Modifier.fillMaxWidth().padding(bottom = 6.dp).border(1.dp, KeylapseColors.Border)) {
                Box(Modifier.fillMaxWidth().clickable { folded = if (closed) folded - group.name else folded + group.name }.padding(9.dp)) {
                    Label((if (closed) "▸  " else "▾  ") + group.name.uppercase(), dim = false)
                }
                if (!closed) {
                    Column(Modifier.padding(start = 10.dp, end = 10.dp, bottom = 8.dp)) {
                        for (spec in group.controls) {
                            ControlSlider(model.state(spec), model, actionsFor(spec), hover, lockedAt(spec))
                        }
                    }
                }
            }
        }
    }
}
