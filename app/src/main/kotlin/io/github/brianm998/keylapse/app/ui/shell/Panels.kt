package io.github.brianm998.keylapse.app.ui.shell

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.brianm998.keylapse.app.theme.KeylapseColors

@Composable
internal fun Panel(width: Dp, content: @Composable () -> Unit) {
    Column(Modifier.width(width).fillMaxHeight().background(KeylapseColors.Panel)
        .verticalScroll(rememberScrollState()).padding(8.dp)) { content() }
}

@Composable
internal fun Section(group: Group, layout: PanelLayout, update: (PanelLayout) -> Unit, content: @Composable () -> Unit) {
    val folded = group in layout.collapsed
    Column(Modifier.fillMaxWidth().padding(bottom = 6.dp).border(1.dp, KeylapseColors.Border)) {
        Box(Modifier.fillMaxWidth().clickable { update(layout.toggle(group)) }.padding(9.dp)) {
            Label((if (folded) "▸  " else "▾  ") + group.name.uppercase(), dim = false)
        }
        if (!folded) Column(Modifier.padding(start = 10.dp, end = 10.dp, bottom = 10.dp)) { content() }
    }
}
