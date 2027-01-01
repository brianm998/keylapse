@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class, androidx.compose.ui.InternalComposeUiApi::class)

package io.github.brianm998.keylapse.app

import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.unit.Density
import io.github.brianm998.keylapse.app.state.*
import io.github.brianm998.keylapse.app.theme.KeylapseColors
import io.github.brianm998.keylapse.app.ui.export.ExportPreset
import io.github.brianm998.keylapse.app.ui.right.ControlsModel
import io.github.brianm998.keylapse.app.ui.shell.*
import io.github.brianm998.keylapse.app.ui.start.FolderChooser
import io.github.brianm998.keylapse.engine.*
import io.github.brianm998.keylapse.platform.*
import io.github.brianm998.keylapse.process.JobLog
import io.github.brianm998.keylapse.project.ProjectFile
import io.github.brianm998.keylapse.render.ProResEncoder
import io.github.brianm998.keylapse.verify.EngineKind
import io.github.brianm998.keylapse.video.FrameRate
import io.github.brianm998.keylapse.video.Prober
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.EncodedImageFormat
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import kotlin.test.*

class WorkflowTest {
    private val rig = TestRig(records = { file, i ->
        invented(file.fileName.toString(), i, width = FakeEngine.FINAL_WIDTH, height = FakeEngine.FINAL_HEIGHT)
    })

    @AfterTest fun clean() = rig.close()

    @Test fun generatedSequence() = runBlocking {
        rig.facts = rig.facts.copy(host = HostSystem.MACOS, dngConverterInstalled = true)
        rig.photos(*(1..30).map { "frame-${100 + it}.ARW" }.toTypedArray())
        workflow(rig.source, rig.wiring, generated = true)
    }

    @Test fun realSequence() = runBlocking {
        val folder = System.getenv("KEYLAPSE_TEST_SEQUENCE")
        assumeTrue(!folder.isNullOrBlank(), "needs KEYLAPSE_TEST_SEQUENCE")
        val real = realWiring()
        assumeTrue(real.toolProblems.isEmpty(), "needs RawTherapee, ExifTool and FFmpeg")
        workflow(Path.of(folder), real, generated = false)
    }

    private fun snapshot(root: Path) = Files.walk(root).use { paths ->
        paths.toList().associate { path ->
            val digest = MessageDigest.getInstance("SHA-256")
            if (Files.isRegularFile(path)) Files.newInputStream(path).use { input ->
                val buffer = ByteArray(128 * 1024)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    digest.update(buffer, 0, n)
                }
            }
            root.relativize(path) to Triple(Files.size(path), Files.getLastModifiedTime(path), digest.digest().toList())
        }
    }

    private suspend fun workflow(source: Path, base: Wiring, generated: Boolean) {
        val platform = Platform.current()
        val tools = ToolDiscovery(platform.os, platform.tools).findAll(pathVariable = System.getenv("PATH"))
            .filterIsInstance<ToolResult.Found>().associateBy { it.tool }
        fun tool(id: Tool): String {
            assumeTrue(id in tools, "needs ${id.id}")
            return tools.getValue(id).path.toString()
        }
        val probe = tool(Tool.FFPROBE)
        val encoder = ProResEncoder(tool(Tool.FFMPEG), probe)
        val before = snapshot(source)
        val second = CompletableDeferred<Unit>()
        val resumed = mutableListOf<Int>()
        var native: TiffInfo? = null
        fun launchApp(restarting: Boolean): Session {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            val wiring = Wiring(
                base.metadata, base.facts, { option, dir ->
                    val engine = base.engineFor(option, dir)
                    object : RawEngine by engine {
                        override suspend fun renderFinals(jobs: List<FrameJob>, format: PhotoFormat): Flow<FrameResult> {
                            if (restarting) resumed += jobs.map { it.index }
                            else if (jobs.first().index == 26) {
                                second.complete(Unit)
                                awaitCancellation()
                            }
                            return engine.renderFinals(jobs, format).onEach { result ->
                                // The sensor metadata can include pixels the raw engine crops away.
                                if (jobs.first().index == 1 && result is FrameResult.Ok && result.index == 1) {
                                    native = TiffReader.readInfo(result.file)
                                }
                            }
                        }
                    }
                }, rig.wiring.verificationFolder, rig.wiring.workBase, rig.wiring.recentFile, rig.wiring.projectBase,
                verifier = base.verifier, encoder = encoder,
            )
            val app = AppState(scope)
            return Session(scope, wiring, app, EngineController(scope, wiring, app)).also { active = scope }
        }
        try {
            val first = launchApp(false)
            first.importFolder(source).join()
            val opened = assertNotNull(first.app.sequence.value)
            if (!generated) assumeTrue(opened.frameCount >= 30, "needs 30 usable raws for two chunks")
            if (generated) {
                first.engines.choose(EngineKind.ADOBE)
                assertEquals(EngineKind.ADOBE.id, first.app.sequence.value!!.project.engine.id)
            }
            first.engines.choose(EngineKind.RAWTHERAPEE)
            assertEquals(EngineKind.RAWTHERAPEE.id, first.app.sequence.value!!.project.engine.id)
            // Each switch also starts a refresh of its own; when that one is newer, choose returns before the status is in.
            withTimeout(30_000) { first.engines.status.first { it.option?.engine == EngineKind.RAWTHERAPEE } }
            first.runEngineCheck()!!.join()
            assertEquals(BitDepth.Verified16, first.engines.refresh().bitDepth)
            editAndBrowse(first, generated)
            val edited = first.app.sequence.value!!.project
            val export = ExportController(active!!, first)
            export.open()
            export.update { it.copy(folder = rig.root.toString(), fileName = "clip.mov", last = 30, preset = ExportPreset.EDITING) }
            assertTrue(export.summary.value.canStart)
            val job = assertNotNull(export.start())
            job.invokeOnCompletion { second.completeExceptionally(IllegalStateException(export.run.value.toString())) }
            withTimeout(600_000) { second.await() }
            assertFalse(export.requestQuit())
            export.stopForQuit()
            job.join()
            assertFalse(Files.exists(rig.root.resolve("clip.mov")))
            shutdown(first)

            val next = launchApp(true)
            next.openProject(opened.file).join()
            assertEquals(ProjectFile.encode(edited), ProjectFile.encode(next.app.sequence.value!!.project))
            val again = ExportController(active!!, next)
            again.checkForResume()
            assertEquals(25, again.resumeOffer.value?.frames)
            assertNotNull(again.resume()).join()
            val done = assertIs<ExportRun.Finished>(again.run.value)
            assertEquals((26..30).toList(), resumed)
            val video = JobLog(rig.root.resolve("probe.log")).use { assertNotNull(Prober(probe).probe(assertNotNull(done.file), true, it)) }
            assertEquals(30, video.decodedFrames)
            assertEquals(FrameRate(24), video.frameRate)
            val tiff = assertNotNull(native)
            val size = ExportPreset.EDITING.settings(tiff.width, export.form.value.width).outputSize(tiff.width, tiff.height)
            assertEquals(size.width, video.width)
            assertEquals(size.height, video.height)
            assertEquals("yuv422p10le", video.pixelFormat)
            shutdown(next)
        } finally {
            active?.coroutineContext?.job?.cancelAndJoin()
            assertTrue(before == snapshot(source), "Source tree changed")
        }
    }

    private var active: CoroutineScope? = null

    private suspend fun shutdown(session: Session) {
        session.app.close()
        active!!.coroutineContext.job.cancelAndJoin()
    }

    private suspend fun editAndBrowse(session: Session, generated: Boolean) {
        val app = session.app
        val specs = session.engines.controls()
        val exposure = specs.single { it.cliName == "exposure" }
        fun project() = app.sequence.value!!.project
        for (frame in 1..4) {
            app.chooseFrame(frame)
            app.execute(ControlsModel(project(), specs, frame).setValue(exposure, frame * 0.25 - 0.5))
        }
        val edited = project()
        app.undo()
        assertEquals(3, project().keyframes.byControl.getValue("exposure").frames.size)
        app.redo()
        assertEquals(edited, project())
        val shell = ShellContext(session, FolderChooser { null }, emptyList())
        val layout = mutableStateOf(PanelLayout(collapsed = setOf(Group.Steps, Group.Sequence, Group.Engine)))
        app.chooseFrame(1)
        app.setViewMode(ViewMode.GRID)
        val scene = ImageComposeScene(1600, 1000, Density(1f)) {
            Workspace(app.viewMode.collectAsState().value, layout.value, app::setViewMode, shell = shell)
        }
        fun draw() = repeat(4) { scene.render().close() }
        fun click(x: Int, y: Int, end: Int = x) {
            scene.sendPointerEvent(PointerEventType.Press, Offset(x.toFloat(), y.toFloat()))
            if (x != end) scene.sendPointerEvent(PointerEventType.Move, Offset(end.toFloat(), y.toFloat()))
            scene.sendPointerEvent(PointerEventType.Release, Offset(end.toFloat(), y.toFloat()))
            draw()
        }
        try {
            draw()
            app.chooseFrame(4)
            draw()
            // Locate the highlighted fourth row independently of font metrics.
            fun highlight() = scene.render().use { image ->
                Bitmap.makeFromImage(image).use { b ->
                    // The first highlighted band is the keyframe list; the History group below has one of its own.
                    val lit = (120..600).filter { b.getColor(210, it) == KeylapseColors.Selected.toArgb() }
                    lit.takeWhile { it - lit.first() == lit.indexOf(it) }
                }
            }
            val fourth = highlight()
            val pitch = fourth.size
            assertTrue(pitch > 10)
            fun row(frame: Int) = fourth.first() + pitch / 2 - (4 - frame) * pitch
            fun checkFrame(frame: Int) {
                assertEquals(frame, app.currentFrame.value)
                assertTrue(row(frame) in highlight(), "keyframe row $frame")
                scene.render().use { image ->
                    Bitmap.makeFromImage(image).use { b ->
                        val white = KeylapseColors.Text.toArgb()
                        assertEquals(white, b.getColor(120 * frame - 60, 922), "strip $frame")
                        assertEquals(white, b.getColor(260 + (frame - 1) * 155 + 60, 52), "grid $frame")
                        val x = 120 * frame - 60
                        assertTrue((875..905).count { (b.getColor(x, it) and 255) > 90 } > 15, "curve cursor $frame")
                    }
                }
            }
            click(60, 950, 300)
            checkFrame(3)
            click(490, 90)
            checkFrame(2)
            click(420, 890)
            checkFrame(4)
            click(80, row(1))
            checkFrame(1)
            app.selectFrame(3, extend = true, toggle = false)
            val selection = app.selection.value
            assertEquals(setOf(1, 2, 3), selection.frames)
            layout.value = layout.value.resize(Area.LEFT, 300).resize(Area.RIGHT, 340)
            draw()
            // Find each top-bar tab by clicking along the bar, so the test does not depend on font widths.
            fun tabAt(x: Int, from: ViewMode): ViewMode {
                app.setViewMode(from)
                scene.sendPointerEvent(PointerEventType.Press, Offset(x.toFloat(), 20f))
                scene.sendPointerEvent(PointerEventType.Release, Offset(x.toFloat(), 20f))
                return app.viewMode.value
            }
            // A click that misses a tab leaves the starting view, so start from a view other than the one sought.
            val tabs = ViewMode.entries.associateWith { mode ->
                val start = ViewMode.entries.first { it != mode }
                (400..1300 step 5).filter { tabAt(it, start) == mode }.let { it[it.size / 2] }
            }
            assertEquals(ViewMode.entries.toSet(), tabs.keys)
            for ((mode, x) in listOf(ViewMode.FRAME, ViewMode.COMPARE, ViewMode.GRID).map { it to tabs.getValue(it) }) {
                click(x, 20)
                assertEquals(mode, app.viewMode.value)
                assertEquals(3, app.currentFrame.value)
                assertEquals(selection, app.selection.value)
                if (generated) {
                    // Wait for generated gradients in both panes and the last fully visible tile.
                    withTimeout(30_000) {
                        do {
                            delay(40)
                            val ready = scene.render().use { image ->
                                Bitmap.makeFromImage(image).use { b ->
                                    fun lit(x: Int, y: Int) = (b.getColor(x, y) and 255) > 65
                                    lit(1500, 960) && when (mode) {
                                        ViewMode.FRAME -> lit(780, 400)
                                        ViewMode.COMPARE -> lit(545, 400) && lit(1020, 400)
                                        ViewMode.GRID -> lit(1160, 510)
                                    }
                                }
                            }
                        } while (!ready)
                    }
                    draw()
                    val file = Path.of(System.getProperty("keylapse.test.outputDir")).resolve("desktop-${mode.name.lowercase()}.png")
                    Files.createDirectories(file.parent)
                    scene.render().use { Files.write(file, it.encodeToData(EncodedImageFormat.PNG)!!.bytes) }
                }
            }
        } finally {
            scene.close()
        }
    }
}
