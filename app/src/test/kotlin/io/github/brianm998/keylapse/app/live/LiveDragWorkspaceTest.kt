package io.github.brianm998.keylapse.app.live

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.SideEffect
import androidx.compose.foundation.focusable
import androidx.compose.ui.focus.focusRequester
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import io.github.brianm998.keylapse.app.TestRig
import io.github.brianm998.keylapse.app.playback.Picture
import io.github.brianm998.keylapse.app.playback.PreviewJobs
import io.github.brianm998.keylapse.app.theme.KeylapseTheme
import io.github.brianm998.keylapse.app.ui.frame.FrameView
import io.github.brianm998.keylapse.app.ui.frame.Viewer
import io.github.brianm998.keylapse.app.thumbs.rememberPreviews
import io.github.brianm998.keylapse.app.ui.frame.rememberViewer
import io.github.brianm998.keylapse.app.ui.shell.*
import io.github.brianm998.keylapse.app.state.ViewMode
import io.github.brianm998.keylapse.core.SettingValue
import io.github.brianm998.keylapse.engine.FakeEngine
import io.github.brianm998.keylapse.project.PreviewSettings
import io.github.brianm998.keylapse.render.preview.PreviewStatus
import kotlinx.coroutines.*
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import kotlin.test.*

/** Drags a slider in an offscreen right panel and viewer, with the engine's real previews held at a gate. */
@OptIn(ExperimentalComposeUiApi::class)
class LiveDragWorkspaceTest {
    private val rig = TestRig(approximate = true)
    private val gates = ConcurrentHashMap<Map<String, SettingValue>, CompletableDeferred<Unit>>()
    @Volatile private var gating = false

    @AfterTest fun clean() = rig.close()

    private class Harness(val scene: ImageComposeScene, val viewer: () -> Viewer?, val shown: () -> Picture?)

    private fun jpegs() = Files.walk(rig.root.resolve("work")).use { s -> s.filter { it.toString().endsWith(".jpg") }.count() }

    private suspend fun pump(scene: ImageComposeScene, until: () -> Boolean) {
        withTimeout(20_000) {
            while (true) {
                repeat(2) { scene.render().close() }
                if (until()) break
                delay(10)
            }
        }
    }

    private fun decoded(viewer: Viewer, frame: Int): Argb {
        val bitmap = viewer.picture(frame).bitmap!!.asSkiaBitmap()
        return LiveImages.read(bitmap, bitmap.width, bitmap.height)
    }

    private fun file(viewer: Viewer, frame: Int) = (viewer.statuses[frame] as? PreviewStatus.Ready)?.file

    @Test
    fun dragShowsMarkedApproximationThenTheMatchingRealRender(@TempDir out: Path) = runBlocking {
        rig.onPreviews = { jobs ->
            val gated = if (gating) (jobs.firstOrNull { it.index == 1 } ?: jobs.firstOrNull()) else null
            if (gated != null) withContext(NonCancellable) { gates.computeIfAbsent(gated.settings) { CompletableDeferred() }.await() }
        }
        rig.photos(*(1..3).map { "f$it.ARW" }.toTypedArray())
        val before = rig.sourceSnapshot()
        rig.session.importFolder(rig.source).join()
        val opened = assertNotNull(rig.app.sequence.value)
        rig.app.open(opened.file, opened.project.copy(preview = PreviewSettings(320, 240)))
        val controls = rig.engines.controls()
        val exposureSpec = controls.single { it.key == FakeEngine.EXPOSURE_KEY }
        var viewer: Viewer? = null
        var shown: Picture? = null
        val scene = ImageComposeScene(900, 700, Density(1f)) {
            KeylapseTheme {
                val previews = rememberPreviews(rig.session, rig.app.sequence.collectAsState().value)
                val v = rememberViewer(rig.session, ViewMode.FRAME, previews)
                viewer = v
                if (v != null) {
                    val current = rig.app.currentFrame.collectAsState().value
                    shown = v.shown(current)
                    Row(Modifier.fillMaxSize()) {
                        Box(Modifier.width(600.dp)) { FrameView(v) }
                        RightPanel(280.dp, PanelLayout(collapsed = setOf(Group.Histogram, Group.Deflicker)), {},
                            RightPanelContext(rig.session, controls, null, v))
                    }
                }
            }
        }
        val samples = ArrayList<Double>()
        try {
            // All three frames: a render still running here would add to the cache later, or be held at a gate nobody opens.
            pump(scene) {
                viewer?.let { v -> (1..3).all { file(v, it) != null } && v.picture(1).bitmap != null && v.picture(1).mark == null } == true
            }
            val v = viewer!!
            val calm = decoded(v, 1)
            val calmFile = file(v, 1)
            val cacheBefore = jpegs()
            gating = true
            val slider = Offset(746f, EXPOSURE_Y)
            // Press on the thumb, then move: one gesture with several values.
            scene.sendPointerEvent(PointerEventType.Press, Offset(slider.x, slider.y))
            fun settings() = PreviewJobs(rig.app.sequence.value!!.project, controls).job(1).settings
            var value = settings()
            suspend fun move(x: Float) {
                val start = System.nanoTime()
                val old = settings()[FakeEngine.EXPOSURE_KEY]
                scene.sendPointerEvent(PointerEventType.Move, Offset(x, slider.y))
                pump(scene) { shown?.mark == "approximate" && settings()[FakeEngine.EXPOSURE_KEY] != old }
                samples += (System.nanoTime() - start) / 1e6
                value = settings()
            }
            move(772f)
            val first = value
            assertEquals("approximate", shown?.mark, "approximation before the engine returns")
            assertEquals(LiveMark.APPROXIMATE, v.live!!.frame.value.mark)
            assertNotEquals(calm.pixels.toList(), (shown!!.live?.cpu() ?: LiveImages.read(shown!!.bitmap!!.asSkiaBitmap(), calm.width, calm.height)).pixels.toList())
            // The drag pauses the queues: no real render is asked for during it, and nothing is cached for the approximation.
            repeat(10) { pump(scene) { true }; delay(10) }
            assertTrue(gates.isEmpty(), "no real render is asked for during the drag")
            assertEquals(cacheBefore, jpegs())
            assertNotNull(file(v, 1), "the picture the drag began with is still the queue's")
            move(796f)
            val second = value
            assertNotEquals(first[FakeEngine.EXPOSURE_KEY], second[FakeEngine.EXPOSURE_KEY])
            assertEquals("approximate", shown?.mark)
            repeat(10) { pump(scene) { true }; delay(10) }
            assertTrue(gates.isEmpty(), "still no real render during the drag")
            assertEquals(calmFile, file(v, 1), "nothing was published for the drag's settings")
            scene.sendPointerEvent(PointerEventType.Release, Offset(796f, slider.y))
            // Only the final settings reach the engine, once release has handed them over.
            pump(scene) { gates.containsKey(second) }
            assertFalse(gates.containsKey(first), "the intermediate value is never rendered")
            assertEquals("approximate", shown?.mark, "the approximation stays until the real render is ready")
            // The matching real render clears the mark and the real picture is shown.
            gates.getOrPut(second) { CompletableDeferred() }.complete(Unit)
            pump(scene) { shown?.mark == null && v.picture(1).bitmap != null && file(v, 1).let { it != null && it != calmFile } }
            val real = decoded(v, 1)
            assertEquals(LiveImages.decode(file(v, 1)!!).pixels.toList(), real.pixels.toList())
            assertNotEquals(calm.pixels.toList(), real.pixels.toList())
            assertEquals(0, v.dragFrame)
            // A control without an approximation (tint) is marked as waiting for the engine.
            val settled = settings()
            scene.sendPointerEvent(PointerEventType.Press, Offset(746f, TINT_Y))
            scene.sendPointerEvent(PointerEventType.Move, Offset(780f, TINT_Y))
            pump(scene) { shown?.mark == "waiting" }
            assertNotEquals(settled, settings())
            scene.sendPointerEvent(PointerEventType.Release, Offset(780f, TINT_Y))
            gates.getOrPut(settings()) { CompletableDeferred() }.complete(Unit)
            pump(scene) { shown?.mark == null && v.dragFrame == 0 }
            assertEquals(before, rig.sourceSnapshot())
            val report = "Offscreen drag, pointer move to marked approximate photo (${samples.size} moves): " +
                "median = ${samples.sorted()[samples.size / 2]} ms, max = ${samples.max()} ms"
            println(report)
            val dir = Path.of(System.getProperty("keylapse.test.outputDir") ?: out.toString())
            Files.createDirectories(dir)
            Files.writeString(dir.resolve("live-drag-latency.txt"), report)
        } finally {
            gates.values.forEach { it.complete(Unit) }
            scene.close()
        }
        Unit
    }

    @Test
    fun sliderStepsDoNotRecomposeTheFilmstripOrTheWorkspaceRoot() = runBlocking {
        rig.photos(*(1..3).map { "f$it.ARW" }.toTypedArray())
        rig.session.importFolder(rig.source).join()
        val opened = assertNotNull(rig.app.sequence.value)
        rig.app.open(opened.file, opened.project.copy(preview = PreviewSettings(320, 240)))
        val controls = rig.engines.controls()
        val exposure = controls.single { it.key == FakeEngine.EXPOSURE_KEY }
        var roots = 0
        var browser: io.github.brianm998.keylapse.app.thumbs.FrameBrowser? = null
        var shown: Int? = null
        val scene = ImageComposeScene(400, 300, Density(1f)) {
            KeylapseTheme {
                // What Workspace reads of the sequence: this scope must not be invalidated by a slider step.
                val b = io.github.brianm998.keylapse.app.thumbs.rememberBrowser(rig.app)
                val v = io.github.brianm998.keylapse.app.thumbs.rememberShape(rig.app).value
                SideEffect { roots++; browser = b }
                shown = v?.sequence?.frameCount
                Box(Modifier.fillMaxSize().then(if (b == null) Modifier else Modifier.focusRequester(b.focus).focusable()))
            }
        }
        try {
            repeat(3) { scene.render().close() }
            val before = roots
            assertEquals(3, shown)
            for (i in 1..20) {
                val model = io.github.brianm998.keylapse.app.ui.right.ControlsModel(rig.app.sequence.value!!.project, controls, 1)
                rig.app.execute(model.setValue(exposure, exposure.min + (exposure.max - exposure.min) * i / 40.0))
                repeat(2) { scene.render().close() }
            }
            assertEquals(before, roots, "a slider step does not recompose the filmstrip's owner")
            // After the drag the final value is in the project every view reads.
            val model = io.github.brianm998.keylapse.app.ui.right.ControlsModel(rig.app.sequence.value!!.project, controls, 1)
            assertEquals(model.snap(exposure, exposure.min + (exposure.max - exposure.min) / 2), model.state(exposure).value, 1e-6)
        } finally {
            scene.close()
        }
        Unit
    }

    private companion object {
        const val EXPOSURE_Y = 154f
        const val TINT_Y = 314f
    }
}
