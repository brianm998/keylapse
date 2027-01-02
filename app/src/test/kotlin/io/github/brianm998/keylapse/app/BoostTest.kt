package io.github.brianm998.keylapse.app

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyShortcut
import io.github.brianm998.keylapse.app.playback.*
import io.github.brianm998.keylapse.app.state.*
import io.github.brianm998.keylapse.app.thumbs.SequencePreviews
import io.github.brianm998.keylapse.app.thumbs.previewJobs
import io.github.brianm998.keylapse.app.ui.shell.shortcuts
import io.github.brianm998.keylapse.core.*
import io.github.brianm998.keylapse.engine.*
import io.github.brianm998.keylapse.engine.adobe.AdobeEngine
import io.github.brianm998.keylapse.engine.rawtherapee.RawTherapeeEngine
import io.github.brianm998.keylapse.project.*
import io.github.brianm998.keylapse.render.preview.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.Collections
import kotlin.test.*

class BoostTest {
    private val version = "1.0"
    private val vibrance = FakeEngine.VIBRANCE_KEY
    private val saturation = FakeEngine.SATURATION_KEY
    private val temperature = ControlKey("temperature", InterpolationKind.MIRED, SettingValue.Numeric(5500.0))

    private fun project(dir: Path, count: Int) = Project(
        dir.toString(), (1..count).map { FrameRecord("$it.raw", 1, 1) }, EngineRef("fake", version),
        preview = PreviewSettings(64, 48),
    ).withBase(BaseLayer(mapOf("exposure" to SettingValue.Numeric(0.25), "vibrance" to SettingValue.Numeric(-20.0))))

    private fun sources(dir: Path, count: Int): Path {
        val src = Files.createDirectory(dir.resolve("src"))
        for (n in 1..count) Files.write(src.resolve("$n.raw"), byteArrayOf(n.toByte()))
        return src
    }

    /** Records the jobs. Each call writes into its own folder, as the real engines do, so concurrent renders of one frame cannot collide. */
    private class Recording(private val out: Path, private val boostable: Boolean) : RawEngine by FakeEngine(out, boostable = boostable) {
        val jobs: MutableList<FrameJob> = Collections.synchronizedList(ArrayList())
        private val calls = java.util.concurrent.atomic.AtomicInteger()
        override suspend fun renderPreviews(jobs: List<FrameJob>, longEdge: Int): Flow<FrameResult> {
            this.jobs += jobs
            return FakeEngine(out.resolve("run-${calls.incrementAndGet()}"), boostable = boostable).renderPreviews(jobs, longEdge)
        }
    }

    @Test
    fun enginesNameTheirBoostControlsAndTheValueIsTheExposedMaximum(@TempDir dir: Path) {
        val fake = FakeEngine(dir, boostable = true)
        assertEquals(mapOf(vibrance to SettingValue.Numeric(100.0), saturation to SettingValue.Numeric(100.0)), fake.boostValues(version))
        assertNull(FakeEngine(dir).boostValues(version))
        for (engine in listOf(AdobeEngine(null, dir), RawTherapeeEngine(dir))) {
            val v = if (engine.id == "adobe") "19.1" else "5.13"
            val keys = assertNotNull(engine.boostControls())
            val values = assertNotNull(engine.boostValues(v))
            val specs = engine.controls(v).associateBy { it.key }
            assertEquals(setOf(keys.vibrance, keys.saturation), values.keys)
            for ((key, value) in values) assertEquals(SettingValue.Numeric(specs.getValue(key).max), value)
            assertTrue(SharedControl.entries.none { it.name.equals("vibrance", true) })
        }
    }

    @Test
    fun boostedJobsReplaceOnlyTheTwoControlsAndLeaveTheInputsAlone(@TempDir dir: Path) {
        val p = project(sources(dir, 5), 5)
        val controls = FakeEngine(dir, boostable = true).controls(version)
        val normal = p.previewJobs(controls)
        val copy = normal.toList()
        val values = FakeEngine(dir, boostable = true).boostValues(version)!!
        val boosted = boostJobs(normal, setOf(2, 4, 9), values)
        assertEquals(listOf(2, 4), boosted.map { it.index })
        for (job in boosted) {
            val original = normal[job.index - 1]
            assertEquals(SettingValue.Numeric(100.0), job.settings[vibrance])
            assertEquals(SettingValue.Numeric(100.0), job.settings[saturation])
            assertEquals(original.settings - setOf(vibrance, saturation), job.settings - setOf(vibrance, saturation))
            assertEquals(SettingValue.Numeric(-20.0), original.settings[vibrance])
        }
        assertEquals(copy, normal)
        assertEquals(copy, p.previewJobs(controls))
    }

    @Test
    fun boostFramesAreTheCurrentVisibleAndKeyframesOnly(@TempDir dir: Path) {
        val app = AppState(CoroutineScope(Job()), saveFile = { _, _ -> })
        app.open(Path.of("p"), project(sources(dir, 20), 20))
        app.execute(EditCommand.AddKeyframe(temperature, 7, SettingValue.Numeric(6000.0)))
        app.execute(EditCommand.AddKeyframe(temperature, 15, SettingValue.Numeric(6500.0)))
        val p = app.sequence.value!!.project
        assertEquals(setOf(2, 3, 7, 15), boostFrames(p, 2, setOf(3, 99)))
    }

    @Test
    fun boostRendersOnlyWhatIsShownEditsRerenderAndTurningItBackOnIsFree(@TempDir dir: Path) = runBlocking {
        val src = sources(dir, 6)
        val fake = Recording(dir.resolve("out"), true)
        val app = AppState(this, saveFile = { _, _ -> })
        app.open(Path.of("p"), project(src, 6))
        app.execute(EditCommand.AddKeyframe(temperature, 5, SettingValue.Numeric(6000.0)))
        val projects = MutableStateFlow(app.sequence.value!!.project)
        val cache = PreviewCache(dir.resolve("cache"), 10_000_000)
        val viewport = MutableStateFlow(Viewport(2, null, listOf(3, 4)))
        val boost = MutableStateFlow(false)
        val boosted = MutableStateFlow<Map<Int, PreviewStatus>>(emptyMap())
        val normal = MutableStateFlow<Map<Int, PreviewStatus>>(emptyMap())
        val previews = SequencePreviews(this, cache, 64, { fake }, projects, boost, MutableStateFlow(false))
        previews.setViewer(viewport.value)
        val worker = launch(Dispatchers.IO) {
            val queues = previews.active.filterNotNull().first()
            launch { queues.boostStatuses.collect { boosted.value = it } }
            queues.statuses.collect { normal.value = it }
        }
        fun boostedJobs() = synchronized(fake.jobs) { fake.jobs.toList() }.filter { vibrance in it.settings && it.settings[vibrance] == SettingValue.Numeric(100.0) }
        try {
            withTimeout(20_000) {
                normal.first { s -> s.size == 6 && s.values.all { it is PreviewStatus.Ready } }
                assertTrue(boostedJobs().isEmpty())
                val history = app.history.value
                val project = app.sequence.value!!.project
                boost.value = true
                boosted.first { s -> s[2] is PreviewStatus.Ready && s[5] is PreviewStatus.Ready }
                assertEquals(setOf(2, 5), boostedJobs().map { it.index }.toSet())
                assertEquals(2, boosted.value.size)
                for (job in boostedJobs()) {
                    assertEquals(SettingValue.Numeric(100.0), job.settings[saturation])
                    assertEquals(SettingValue.Numeric(0.25), job.settings["exposure"])
                }
                assertSame(history, app.history.value)
                assertEquals(project, app.sequence.value!!.project)
                // Editing temperature with boost on re-renders the boosted picture; only the normal edit is recorded.
                val before = boosted.value
                assertEquals(EditResult.Applied, app.execute(EditCommand.ChangeKeyframe(temperature.id, 5, SettingValue.Numeric(4800.0))))
                projects.value = app.sequence.value!!.project
                // Both frames: they render in separate batches, and turning Boost off cancels one that is still running.
                boosted.first { s -> listOf(2, 5).all { s[it] is PreviewStatus.Ready && s[it] != before[it] } }
                val edited = boostedJobs().last { it.index == 2 }
                assertEquals(SettingValue.Numeric(4800.0), edited.settings["temperature"])
                val p = app.sequence.value!!.project
                assertNull(p.base.values[vibrance]?.takeIf { it == SettingValue.Numeric(100.0) })
                assertTrue(p.keyframes.byControl.keys.none { it == vibrance || it == saturation })
                // Off, then on again: nothing new is rendered.
                boost.value = false
                boosted.first { it.isEmpty() }
                val rendered = boostedJobs().size
                boost.value = true
                boosted.first { s -> s[2] is PreviewStatus.Ready && s[5] is PreviewStatus.Ready }
                delay(300)
                assertEquals(rendered, boostedJobs().size)
            }
        } finally { previews.close(); worker.cancelAndJoin() }
    }

    @Test
    fun noBoostedFrameIsRenderedWhileBoostIsOff(@TempDir dir: Path) = runBlocking {
        val fake = Recording(dir.resolve("out"), false)
        val p = project(sources(dir, 3), 3)
        val statuses = MutableStateFlow<Map<Int, PreviewStatus>>(emptyMap())
        val boost = MutableStateFlow(true)
        val boosted = MutableStateFlow<Map<Int, PreviewStatus>>(emptyMap())
        val previews = SequencePreviews(this, PreviewCache(dir.resolve("cache"), 10_000_000), 64, { fake }, MutableStateFlow(p), boost, MutableStateFlow(false))
        previews.setViewer(Viewport(1, null, emptyList()))
        val worker = launch(Dispatchers.IO) {
            val queues = previews.active.filterNotNull().first()
            launch { queues.boostStatuses.collect { boosted.value = it } }
            queues.statuses.collect { statuses.value = it }
        }
        try {
            withTimeout(20_000) { statuses.first { s -> s.size == 3 && s.values.all { it is PreviewStatus.Ready } } }
            assertTrue(boosted.value.isEmpty())
            assertTrue(synchronized(fake.jobs) { fake.jobs.toList() }.none { vibrance in it.settings && it.settings[vibrance] == SettingValue.Numeric(100.0) })
        } finally { previews.close(); worker.cancelAndJoin() }
    }

    @Test
    fun queueHoldRendersOnlyTheCurrentFrameUntilReleased(@TempDir dir: Path) = runBlocking {
        val src = sources(dir, 4)
        val fake = Recording(dir.resolve("out"), false)
        val p = project(src, 4)
        val jobs = p.previewJobs(fake.controls(version))
        val queue = PreviewQueue(this, fake, version, PreviewCache(dir.resolve("cache"), 10_000_000), 64)
        queue.setHold(true)
        queue.setViewport(2, setOf(3))
        queue.setFrames(jobs)
        try {
            withTimeout(10_000) { queue.statuses.first { it[2] is PreviewStatus.Ready } }
            delay(200)
            assertEquals(setOf(2), synchronized(fake.jobs) { fake.jobs.toList() }.map { it.index }.toSet())
            queue.setHold(false)
            withTimeout(10_000) { queue.statuses.first { s -> s.size == 4 && s.values.all { it is PreviewStatus.Ready } } }
        } finally { coroutineContext.cancelChildren() }
    }

    @Test
    fun theKeyIsFreeAndTheSameForTheMenuAndTheShortcut() = runBlocking {
        val app = AppState(this)
        for (meta in listOf(true, false)) {
            val commands = shortcuts(meta, app) {}
            assertEquals(commands.count { it.keys != null }, commands.mapNotNull { it.keys }.distinct().size)
            val boost = commands.single { it.label == "Boost" }
            assertEquals("View", boost.menu)
            assertEquals(KeyShortcut(Key.B, meta = meta, ctrl = !meta), boost.keys)
            app.setBoost(false)
            boost.invoke()
            assertTrue(app.boost.value)
            boost.invoke()
            assertFalse(app.boost.value)
        }
    }
}
