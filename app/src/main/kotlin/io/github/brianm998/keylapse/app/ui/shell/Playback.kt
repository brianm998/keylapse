package io.github.brianm998.keylapse.app.ui.shell

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.unit.dp
import io.github.brianm998.keylapse.app.state.AppState
import io.github.brianm998.keylapse.app.state.FrameFilter
import io.github.brianm998.keylapse.app.state.PlaybackState
import androidx.compose.ui.semantics.Role
import io.github.brianm998.keylapse.app.thumbs.FrameBrowser
import io.github.brianm998.keylapse.app.theme.KeylapseColors
import io.github.brianm998.keylapse.app.ui.frame.Action
import io.github.brianm998.keylapse.app.ui.frame.Viewer

@Composable
internal fun Playback(viewer: Viewer?, browser: FrameBrowser? = null) {
    Row(Modifier.fillMaxWidth().height(34.dp).background(KeylapseColors.Panel).padding(horizontal = 14.dp)
        .horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
        if (viewer == null) {
            val position = browser?.let { "${it.current} / ${it.count}" } ?: "– / –"
            Label("Play      |‹      ›|        Frame  $position")
            if (browser != null) { FilterSwitch(browser); BoostButton(browser.app) }
            return@Row
        }
        val player = viewer.player
        val current by viewer.app.currentFrame.collectAsState()
        val state by viewer.app.playback.collectAsState()
        val playing = state == PlaybackState.PLAYING
        Action(if (playing) "Pause" else "Play") { if (playing) player.pause() else player.play() }
        Action("Previous") { player.step(-1) }
        Action("Next") { player.step(1) }
        val project by viewer.app.sequence.collectAsState()
        // Reading the sequence makes these recompose when keyframes change.
        val hasPrevious = project != null && viewer.app.previousKeyframe() != null
        val hasNext = project != null && viewer.app.nextKeyframe() != null
        Box(Modifier.alpha(if (hasPrevious) 1f else 0.4f)) { Action("◆‹ Keyframe") { if (hasPrevious) viewer.app.jumpToPreviousKeyframe() } }
        Box(Modifier.alpha(if (hasNext) 1f else 0.4f)) { Action("Keyframe ›◆") { if (hasNext) viewer.app.jumpToNextKeyframe() } }
        Label("   Frame $current / ${viewer.count}   ", false)
        Box {
            var expanded by remember { mutableStateOf(false) }
            Action("${player.fps} fps ▾") { expanded = true }
            DropdownMenu(expanded, onDismissRequest = { expanded = false }) {
                for (rate in listOf(12, 24, 25, 30, 48, 60)) {
                    DropdownMenuItem(text = { Label("$rate fps", rate != player.fps) }, onClick = {
                        player.rate(rate)
                        expanded = false
                    })
                }
            }
        }
        Action("Loop", player.loop) { player.loop = !player.loop }
        if (browser != null) FilterSwitch(browser)
        BoostButton(viewer.app)
        if (player.dropped > 0) Label("   ${player.dropped} dropped")
    }
}

/** The Boost switch; the View menu item and its shortcut change the same state. Disabled with the reason when the engine lacks a control. */
@Composable
internal fun BoostButton(app: AppState) {
    val on by app.boost.collectAsState()
    val blocked by app.boostBlocked.collectAsState()
    Label("   ")
    Box(Modifier.alpha(if (blocked == null) 1f else 0.4f)) {
        Action("Boost", on, Role.Switch) { app.toggleBoost() }
    }
    if (blocked != null) Label("  $blocked")
}

/** `Show: All | Keyframes`, and with the filter on how many frames are shown. It is a view setting only. */
@Composable
private fun FilterSwitch(browser: FrameBrowser) {
    val filter by browser.app.frameFilter.collectAsState()
    fun choose(value: FrameFilter) {
        browser.app.setFrameFilter(value)
        browser.focus.requestFocus()
    }
    Label("   Show: ")
    Action("All", filter == FrameFilter.ALL, Role.RadioButton) { choose(FrameFilter.ALL) }
    Action("Keyframes", filter == FrameFilter.KEYFRAMES, Role.RadioButton) { choose(FrameFilter.KEYFRAMES) }
    if (filter == FrameFilter.KEYFRAMES) Label("   ${browser.shown.size} of ${browser.count}")
}
