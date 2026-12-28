package io.github.brianm998.keylapse.app.ui.shell

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import io.github.brianm998.keylapse.app.theme.KeylapseColors
import androidx.compose.ui.unit.dp

@Composable
internal fun Thumbnails(height: Dp) {
    Box(Modifier.fillMaxWidth().height(height).background(KeylapseColors.Panel).padding(10.dp)) {
        Label("Thumbnails")
    }
}
