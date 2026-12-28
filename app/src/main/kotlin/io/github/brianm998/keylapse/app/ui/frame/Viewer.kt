package io.github.brianm998.keylapse.app.ui.frame

import androidx.compose.runtime.*
import io.github.brianm998.keylapse.app.playback.*
import io.github.brianm998.keylapse.app.state.*
import io.github.brianm998.keylapse.render.preview.PreviewStatus
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow

internal class Viewer(val app: AppState, val count: Int) {
    val player = Player(app, count)
    val zoom = Zoom()
    val ring = ImageRing()
    var reference by mutableIntStateOf(1)
    var before by mutableStateOf(false)
    var statuses by mutableStateOf<Map<Int, PreviewStatus>>(emptyMap())
    var failure by mutableStateOf<String?>(null)
    fun picture(slot: Int) = failure?.let { Picture(null, it) } ?: ring.picture(slot, statuses[slot])
}

@Composable
internal fun rememberViewer(session: Session, mode: ViewMode): Viewer? {
    val app = session.app
    val sequence by app.sequence.collectAsState()
    val seq = sequence ?: return null
    val p = seq.project
    if (p.frames.isEmpty()) return null
    return key(app, seq.file, p.sourceFolder, p.frames, p.engine, p.preview) {
        val viewer = remember { Viewer(app, seq.frameCount) }
        val current by app.currentFrame.collectAsState()
        val playback by app.playback.collectAsState()
        val player = viewer.player
        val ref = if (mode != ViewMode.COMPARE) null else if (viewer.before) -current else viewer.reference
        val ahead = (1..6).mapNotNull {
            val n = current + it
            if (n <= viewer.count) n else if (player.loop) (n - 1) % viewer.count + 1 else null
        }
        val projects = remember { MutableStateFlow(p) }
        val viewport = remember { MutableStateFlow(Viewport(current, ref, ahead)) }
        SideEffect {
            projects.value = p
            viewport.value = Viewport(current, ref, ahead)
        }
        LaunchedEffect(viewer) {
            try {
                withContext(Dispatchers.IO) {
                    watchPreviews(projects, viewport, session.wiring::desktopPreviews) { viewer.statuses = it }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                viewer.failure = e.message ?: "Cannot open previews"
            }
        }
        LaunchedEffect(viewer) { viewer.ring.run(p.edge) }
        LaunchedEffect(current, ref, ahead, viewer.statuses) {
            viewer.ring.request((listOfNotNull(current, ref) + ahead).associateWith { viewer.statuses[it] })
        }
        LaunchedEffect(playback, mode) {
            if (mode != ViewMode.FRAME) player.pause()
            while (app.playback.value == PlaybackState.PLAYING) {
                withFrameNanos { now -> player.tick(now) { viewer.picture(it).mark == null } }
            }
        }
        viewer
    }
}
