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
import io.github.brianm998.keylapse.app.state.Session
import io.github.brianm998.keylapse.app.state.deflickerEngine
import io.github.brianm998.keylapse.app.ui.right.DeflickerPanel
import io.github.brianm998.keylapse.engine.ControlSpec
import io.github.brianm998.keylapse.app.ui.frame.Viewer

/** What the right panel shows of the open sequence. Without it the panel is the empty shell. */
internal class RightPanelContext(
    val session: Session,
    val controls: List<ControlSpec>,
    val preview: ImageBitmap?,
    /** Shows the live picture while a slider is dragged. */
    val viewer: Viewer? = null,
)

@Composable
internal fun RightPanel(width: Dp, layout: PanelLayout, update: (PanelLayout) -> Unit, context: RightPanelContext? = null) {
    Panel(width) {
        Section(Group.Histogram, layout, update) { Histogram(context?.preview) }
        if (context != null) {
            val sequence by context.session.app.sequence.collectAsState()
            val frame by context.session.app.currentFrame.collectAsState()
            val selection by context.session.app.selection.collectAsState()
            val seq = sequence
            if (seq != null) {
                val model = ControlsModel(seq.project, context.controls, frame, selection.frames.size)
                val app = context.session.app
                ControlsPanel(model) { spec ->
                    SliderActions(
                        set = {
                            app.execute(model.setValue(spec, it))
                            app.sequence.value?.let { s -> context.viewer?.dragTo(s.project) }
                        },
                        begin = { app.beginGesture(); context.viewer?.beginDrag() },
                        end = { app.endGesture(); context.viewer?.endDrag() },
                        reset = { app.execute(model.reset(spec)) },
                        toggleKeyframe = { app.execute(model.toggleKeyframe(spec)) },
                        goTo = app::setCurrentFrame,
                    )
                }
                Spacer(Modifier.height(6.dp))
            }
        }
        Section(Group.Deflicker, layout, update) {
            if (context == null) Label("Open a sequence")
            else DeflickerPanel(context.session.app) {
                context.session.app.deflicker.start(context.session::deflickerEngine)
            }
        }
    }
}
