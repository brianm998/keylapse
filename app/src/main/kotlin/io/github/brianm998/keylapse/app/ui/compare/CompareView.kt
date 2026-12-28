package io.github.brianm998.keylapse.app.ui.compare

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.brianm998.keylapse.app.ui.frame.*

@Composable
internal fun CompareView(viewer: Viewer) {
    val current by viewer.app.currentFrame.collectAsState()
    val before = viewer.before
    Column {
        Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            val pane = Modifier.weight(1f).fillMaxHeight()
            Preview(viewer.picture(if (before) -current else viewer.reference), viewer.zoom, pane,
                if (before) "Before" else "Reference · ${viewer.reference}")
            Preview(viewer.picture(current), viewer.zoom, pane, if (before) "After" else "Current · $current")
        }
        Row(Modifier.align(Alignment.CenterHorizontally).horizontalScroll(rememberScrollState()),
            verticalAlignment = Alignment.CenterVertically) {
            Action("Frames", !before) { viewer.before = false }
            Action("Before / After", before) { viewer.before = true }
            if (!before) Action("Pin $current") { viewer.reference = current }
            Spacer(Modifier.width(12.dp))
            ZoomControls(viewer.zoom)
        }
    }
}
