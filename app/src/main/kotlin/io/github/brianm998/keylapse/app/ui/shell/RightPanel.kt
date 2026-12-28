package io.github.brianm998.keylapse.app.ui.shell

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import io.github.brianm998.keylapse.app.theme.KeylapseColors
import androidx.compose.ui.unit.dp

@Composable
internal fun RightPanel(width: Dp, layout: PanelLayout, update: (PanelLayout) -> Unit) {
    Panel(width) {
        Section(Group.Histogram, layout, update) {
            Spacer(Modifier.fillMaxWidth().height(90.dp).background(KeylapseColors.Graph))
        }
        Section(Group.Basic, layout, update) {
            Label("Exposure")
            Label("Temperature")
            Label("Tint")
        }
        Section(Group.Deflicker, layout, update) { Label("Smoothing") }
    }
}
