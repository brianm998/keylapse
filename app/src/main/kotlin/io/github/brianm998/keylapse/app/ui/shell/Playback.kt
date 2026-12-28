package io.github.brianm998.keylapse.app.ui.shell

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import io.github.brianm998.keylapse.app.thumbs.FrameBrowser
import androidx.compose.ui.Modifier
import io.github.brianm998.keylapse.app.theme.KeylapseColors
import androidx.compose.ui.Alignment
import androidx.compose.ui.unit.dp

@Composable
internal fun Playback(browser: FrameBrowser?) {
    Row(Modifier.fillMaxWidth().height(34.dp).background(KeylapseColors.Panel).padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically) {
        val position = browser?.let { "${it.app.currentFrame.collectAsState().value} / ${it.count}" } ?: "– / –"
        Label("Play      |‹      ›|        Frame  $position")
    }
}
