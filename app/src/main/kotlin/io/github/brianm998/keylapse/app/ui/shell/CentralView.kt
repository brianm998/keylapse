package io.github.brianm998.keylapse.app.ui.shell

import io.github.brianm998.keylapse.app.ui.frame.*
import io.github.brianm998.keylapse.app.ui.compare.CompareView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import io.github.brianm998.keylapse.app.thumbs.*
import io.github.brianm998.keylapse.app.ui.grid.FrameGrid
import androidx.compose.ui.Alignment
import io.github.brianm998.keylapse.engine.ControlSpec
import io.github.brianm998.keylapse.app.ui.keyframes.KeyframesView
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.brianm998.keylapse.app.state.ViewMode
import io.github.brianm998.keylapse.app.theme.KeylapseColors

internal interface CentralView {
    val title: String
    @Composable fun Content(viewer: Viewer?, browser: FrameBrowser?, controls: List<ControlSpec>)
}

internal val views = mapOf(
    ViewMode.FRAME to object : CentralView {
        override val title = "Frame"
        @Composable override fun Content(viewer: Viewer?, browser: FrameBrowser?, controls: List<ControlSpec>) {
            if (viewer != null) return FrameView(viewer)
            if (browser == null) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Label("No project open") }
            } else {
                browser.Tile(browser.app.currentFrame.collectAsState().value, Modifier.fillMaxSize())
            }
        }
    },
    ViewMode.GRID to object : CentralView {
        override val title = "Grid"
        @Composable override fun Content(viewer: Viewer?, browser: FrameBrowser?, controls: List<ControlSpec>) {
            if (browser != null) FrameGrid(browser, controls)
            else Box(Modifier.fillMaxSize().background(KeylapseColors.Graph), contentAlignment = Alignment.Center) {
                Label("No project open")
            }
        }
    },
    ViewMode.COMPARE to object : CentralView {
        override val title = "Compare"
        @Composable override fun Content(viewer: Viewer?, browser: FrameBrowser?, controls: List<ControlSpec>) {
            if (viewer != null) return CompareView(viewer)
            Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (caption in listOf("Reference", "Current")) {
                    Box(Modifier.weight(1f).fillMaxHeight().background(KeylapseColors.Background),
                        contentAlignment = Alignment.Center) { Label(caption) }
                }
            }
        }
    },
    ViewMode.KEYFRAMES to object : CentralView {
        override val title = "Keyframes"
        @Composable override fun Content(viewer: Viewer?, browser: FrameBrowser?, controls: List<ControlSpec>) {
            if (browser != null) KeyframesView(browser, controls)
            else Box(Modifier.fillMaxSize().background(KeylapseColors.Graph), contentAlignment = Alignment.Center) {
                Label("No project open")
            }
        }
    },
)

@Composable
internal fun Label(text: String, dim: Boolean = true) {
    Text(text, color = if (dim) KeylapseColors.TextDim else KeylapseColors.Text, fontSize = 13.sp, maxLines = 1)
}
