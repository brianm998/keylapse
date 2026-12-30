package io.github.brianm998.keylapse.app.ui.engine

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.unit.dp
import io.github.brianm998.keylapse.app.state.EngineController
import io.github.brianm998.keylapse.app.state.PendingSwitch
import io.github.brianm998.keylapse.app.theme.KeylapseColors
import io.github.brianm998.keylapse.app.ui.left.ActionButton
import io.github.brianm998.keylapse.app.ui.shell.Label
import io.github.brianm998.keylapse.app.ui.start.Note

internal const val RECREATE = "Re-create"
internal const val CANCEL = "Cancel"

/** The question, e.g. "Re-create 12 keyframes for Adobe?". */
internal fun switchEngineTitle(pending: PendingSwitch): String =
    "Re-create ${pending.keyframeFrames} ${if (pending.keyframeFrames == 1) "keyframe" else "keyframes"} for ${pending.name}?"

/** Why the keyframes have to be looked at again. */
internal fun switchEngineExplanation(pending: PendingSwitch): String =
    "${pending.name} has no keyframes for this sequence yet. Re-create makes them on the same " +
        "${if (pending.keyframeFrames == 1) "frame" else "frames"}, with exposure and temperature taken from the current engine and tint " +
        "at the default. The same settings can look different in another engine, so go through the keyframes again and adjust them. " +
        "The current engine keeps its keyframes. Cancel keeps the current engine."

/** The switch question, drawn inside the window (never as a window of its own, so it renders offscreen). */
@Composable
internal fun SwitchEngineOverlay(engines: EngineController) {
    val pending by engines.pending.collectAsState()
    pending?.let { SwitchEngineDialog(it, engines::confirmSwitchInBackground, engines::cancelSwitch) }
}

@Composable
internal fun SwitchEngineDialog(
    pending: PendingSwitch,
    onRecreate: () -> Unit,
    onCancel: () -> Unit,
    /** Tells where each button (by its text) is drawn; for tests that click without a window. */
    onPlaced: (text: String, bounds: Rect) -> Unit = { _, _ -> },
) {
    Box(Modifier.fillMaxSize().background(Color(0xAA000000)).clickable(enabled = false) {}, contentAlignment = Alignment.Center) {
        Column(
            Modifier.width(460.dp).background(KeylapseColors.Panel).border(1.dp, KeylapseColors.Border).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Label(switchEngineTitle(pending), dim = false)
            Note(switchEngineExplanation(pending))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for ((text, action) in listOf(RECREATE to onRecreate, CANCEL to onCancel)) {
                    Box(Modifier.onGloballyPositioned { onPlaced(text, it.boundsInRoot()) }) { ActionButton(text, action) }
                }
            }
        }
    }
}
