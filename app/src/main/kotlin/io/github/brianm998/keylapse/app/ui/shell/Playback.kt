package io.github.brianm998.keylapse.app.ui.shell

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import io.github.brianm998.keylapse.app.theme.KeylapseColors
import androidx.compose.ui.Alignment
import androidx.compose.ui.unit.dp

@Composable
internal fun Playback() {
    Row(Modifier.fillMaxWidth().height(34.dp).background(KeylapseColors.Panel).padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Label("Play      |‹      ›|        Frame  – / –")
    }
}
