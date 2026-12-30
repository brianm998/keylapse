package io.github.brianm998.keylapse.app.ui.compare

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.brianm998.keylapse.app.playback.engineLabel
import io.github.brianm998.keylapse.app.ui.frame.*

@Composable
internal fun CompareView(viewer: Viewer) {
    val current by viewer.app.currentFrame.collectAsState()
    val versus = viewer.versus
    val before = viewer.before && versus == null
    val others = viewer.setUp.filter { it != viewer.wanted }
    // Engines needs the active engine and at least one more to be set up.
    val enginesAvailable = viewer.wanted in viewer.setUp && others.isNotEmpty()
    Column {
        Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            val pane = Modifier.weight(1f).fillMaxHeight()
            if (versus != null) {
                Preview(viewer.activePane(current), viewer.zoom, pane, engineLabel(viewer.wanted))
                Preview(viewer.otherPicture(current), viewer.zoom, pane, engineLabel(versus))
            } else {
                Preview(viewer.picture(if (before) -current else viewer.reference), viewer.zoom, pane,
                    if (before) "Before" else "Reference · ${viewer.reference}")
                Preview(viewer.picture(current), viewer.zoom, pane, if (before) "After" else "Current · $current")
            }
        }
        Row(Modifier.align(Alignment.CenterHorizontally).horizontalScroll(rememberScrollState()),
            verticalAlignment = Alignment.CenterVertically) {
            Action("Frames", !before && versus == null) { viewer.before = false; viewer.versus = null }
            Action("Before / After", before) { viewer.before = true; viewer.versus = null }
            if (enginesAvailable) Action("Engines", versus != null) { viewer.versus = versus ?: others.first() }
            // With more than two engines set up, the user picks the one beside the active engine.
            if (versus != null && others.size > 1) for (id in others) Action(engineLabel(id), id == versus) { viewer.versus = id }
            if (!before && versus == null) Action("Pin $current") { viewer.reference = current }
            Spacer(Modifier.width(12.dp))
            ZoomControls(viewer.zoom)
        }
    }
}
