package io.github.brianm998.keylapse.app.ui.shell

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.brianm998.keylapse.app.ui.right.ControlsModel
import io.github.brianm998.keylapse.app.ui.right.ControlsPanel
import io.github.brianm998.keylapse.app.ui.right.Histogram
import io.github.brianm998.keylapse.app.ui.right.SliderActions
import io.github.brianm998.keylapse.app.state.AppState
import io.github.brianm998.keylapse.engine.ControlSpec

/** What the right panel shows of the open sequence. Without it the panel is the empty shell. */
internal class RightPanelContext(
    val app: AppState,
    val controls: List<ControlSpec>,
    val preview: ImageBitmap?,
)

@Composable
internal fun RightPanel(width: Dp, layout: PanelLayout, update: (PanelLayout) -> Unit, context: RightPanelContext? = null) {
    Panel(width) {
        Section(Group.Histogram, layout, update) { Histogram(context?.preview) }
        if (context != null) {
            val sequence by context.app.sequence.collectAsState()
            val frame by context.app.currentFrame.collectAsState()
            val selection by context.app.selection.collectAsState()
            val seq = sequence
            if (seq != null) {
                val model = ControlsModel(seq.project, context.controls, frame, selection.frames.size)
                val app = context.app
                ControlsPanel(model) { spec ->
                    SliderActions(
                        set = { app.execute(model.setValue(spec, it)) },
                        begin = app::beginGesture,
                        end = app::endGesture,
                        reset = { app.execute(model.reset(spec)) },
                        toggleKeyframe = { app.execute(model.toggleKeyframe(spec)) },
                        goTo = app::setCurrentFrame,
                    )
                }
                Spacer(Modifier.height(6.dp))
            }
        }
        // Deflicker (Milestone 4) gets its section here; its values come from measurement, not from sliders.
        Section(Group.Deflicker, layout, update) { Label("Arrives in Milestone 4") }
    }
}
