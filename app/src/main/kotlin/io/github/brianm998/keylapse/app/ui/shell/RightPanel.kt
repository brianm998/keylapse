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
import io.github.brianm998.keylapse.app.ui.right.HoveredValue
import io.github.brianm998.keylapse.app.ui.right.SliderActions
import io.github.brianm998.keylapse.app.state.Session
import io.github.brianm998.keylapse.app.state.deflickerEngine
import io.github.brianm998.keylapse.app.ui.right.DeflickerPanel
import io.github.brianm998.keylapse.engine.ControlSpec
import io.github.brianm998.keylapse.core.SettingValue
import io.github.brianm998.keylapse.app.state.boostShown
import io.github.brianm998.keylapse.app.ui.frame.Viewer

/** What the right panel shows of the open sequence. Without it the panel is the empty shell. */
internal class RightPanelContext(
    val session: Session,
    val controls: List<ControlSpec>,
    /** The picture of the current frame; read where it is drawn, so its changes reach only that part. */
    val preview: (() -> ImageBitmap?)?,
    /** Shows the live picture while a slider is dragged. */
    val viewer: Viewer? = null,
    /** Which value the pointer is over, for the Up and Down keys. */
    val hover: HoveredValue? = null,
    /** What Boost forces, by engine key; null when the engine has no Boost. */
    val boostValues: Map<String, SettingValue>? = null,
)

/** The value Boost holds [spec] at while Boost is shown, or null when the control is free. */
internal fun boostLock(values: Map<String, SettingValue>?, shown: Boolean, spec: ControlSpec): Double? =
    if (!shown) null else (values?.get(spec.key) as? SettingValue.Numeric)?.value

@Composable
internal fun RightPanel(width: Dp, layout: PanelLayout, update: (PanelLayout) -> Unit, context: RightPanelContext? = null) {
    Panel(width) {
        Section(Group.Histogram, layout, update) { Histogram(context?.preview?.invoke()) }
        if (context != null) {
            val sequence by context.session.app.sequence.collectAsState()
            val frame by context.session.app.currentFrame.collectAsState()
            val boost by context.session.app.boost.collectAsState()
            val playback by context.session.app.playback.collectAsState()
            val selection by context.session.app.selection.collectAsState()
            val seq = sequence
            if (seq != null) {
                val model = ControlsModel(seq.project, context.controls, frame, selection.frames.size)
                val app = context.session.app
                context.hover?.let { hover ->
                    DisposableEffect(hover, app, context.controls, context.boostValues) {
                        // Read the latest project on every press, so fast repeats start from the value just written.
                        hover.adjust = adjust@{ spec, steps ->
                            if (boostLock(context.boostValues, boostShown(app.boost.value, app.playback.value), spec) != null) return@adjust
                            app.sequence.value?.let { latest ->
                                val now = ControlsModel(latest.project, context.controls, app.currentFrame.value)
                                ControlsModel.stepped(spec, now.state(spec).value, steps)?.let { app.execute(now.setValue(spec, it)) }
                            }
                        }
                        onDispose { hover.adjust = null }
                    }
                }
                val shown = boostShown(boost, playback)
                ControlsPanel(model, context.hover, { boostLock(context.boostValues, shown, it) }) { spec ->
                    SliderActions(
                        set = {
                            app.execute(model.setValue(spec, it))
                            app.sequence.value?.let { s -> context.viewer?.dragTo(s.project) }
                        },
                        begin = { app.beginGesture(); context.viewer?.beginDrag(spec) },
                        end = { app.endGesture(); context.viewer?.endDrag() },
                        reset = { app.execute(model.reset(spec)) },
                        toggleKeyframe = { app.execute(model.toggleKeyframe(spec)) },
                        goTo = app::setCurrentFrame,
                        point = { context.viewer?.point(spec) },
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
