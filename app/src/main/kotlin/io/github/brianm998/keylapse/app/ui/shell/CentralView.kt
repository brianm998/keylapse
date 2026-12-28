package io.github.brianm998.keylapse.app.ui.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.brianm998.keylapse.app.state.ViewMode
import io.github.brianm998.keylapse.app.theme.KeylapseColors

interface CentralView {
    val title: String
    @Composable fun Content()
}

internal val views = mapOf(
    ViewMode.FRAME to object : CentralView {
        override val title = "Frame"
        @Composable override fun Content() {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Label("No project open") }
        }
    },
    ViewMode.GRID to object : CentralView {
        override val title = "Grid"
        @Composable override fun Content() {
            Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                repeat(3) {
                    Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        repeat(4) { Spacer(Modifier.weight(1f).fillMaxHeight().background(KeylapseColors.Graph)) }
                    }
                }
            }
        }
    },
    ViewMode.COMPARE to object : CentralView {
        override val title = "Compare"
        @Composable override fun Content() {
            Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (caption in listOf("Reference", "Current")) {
                    Box(Modifier.weight(1f).fillMaxHeight().background(KeylapseColors.Background),
                        contentAlignment = Alignment.Center) { Label(caption) }
                }
            }
        }
    },
)

@Composable
internal fun Label(text: String, dim: Boolean = true) {
    Text(text, color = if (dim) KeylapseColors.TextDim else KeylapseColors.Text, fontSize = 13.sp, maxLines = 1)
}
