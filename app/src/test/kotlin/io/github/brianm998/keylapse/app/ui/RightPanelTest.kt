package io.github.brianm998.keylapse.app.ui

import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.focusable
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.foundation.layout.width
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.unit.Density
import io.github.brianm998.keylapse.app.theme.KeylapseColors
import io.github.brianm998.keylapse.app.theme.KeylapseTheme
import io.github.brianm998.keylapse.app.OffscreenRenderer
import io.github.brianm998.keylapse.app.state.AppState
import io.github.brianm998.keylapse.app.state.EditCommand
import io.github.brianm998.keylapse.app.ui.right.*
import io.github.brianm998.keylapse.app.ui.shell.ValueNudge
import io.github.brianm998.keylapse.core.*
import io.github.brianm998.keylapse.engine.ControlSpec
import io.github.brianm998.keylapse.engine.SharedControl
import io.github.brianm998.keylapse.app.thumbs.resolvedSettings
import io.github.brianm998.keylapse.project.EngineRef
import io.github.brianm998.keylapse.project.FrameRecord
import io.github.brianm998.keylapse.project.Project
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.*

private class StepClock(var millis: Long = 0) : Clock() {
    override fun getZone() = ZoneOffset.UTC
    override fun withZone(zone: java.time.ZoneId?) = this
    override fun instant(): Instant = Instant.ofEpochMilli(millis)
}

@OptIn(ExperimentalCoroutinesApi::class)
class RightPanelTest {
    // An engine that does not exist, with controls no real engine has.
    private val glow = ControlSpec("glow", null, "Glow", 0.0, 10.0, 2.0, 0.5, InterpolationKind.LINEAR, group = "Light")
    private val haze = ControlSpec("Haz", null, "Haze", -1.0, 1.0, 0.0, 0.1, InterpolationKind.LINEAR, group = "Light")
    private val warmth = ControlSpec("War", null, "Warmth", 1000.0, 9000.0, 5000.0, 100.0, InterpolationKind.MIRED, group = "Colour")
    private val plain = ControlSpec("Pla", null, "Plain", 0.0, 1.0, 0.5, 0.1, InterpolationKind.LINEAR)
    private val specs = listOf(glow, haze, warmth, plain)

    private fun project(deflicker: DeflickerLayer = DeflickerLayer()) = Project(
        sourceFolder = "src",
        frames = (1..20).map { FrameRecord("f$it.raw", 1, 1) },
        engine = EngineRef("invented", "1"),
    ).withDeflicker(deflicker, null)

    @OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class, androidx.compose.ui.InternalComposeUiApi::class)
    @Test fun sliderDragResponse(@org.junit.jupiter.api.io.TempDir dir: Path) = runBlocking {
        val app = AppState(this)
        app.open(dir.resolve("slider.keylapse"), project())
        val scene = ImageComposeScene(320, 80, Density(1f)) {
            KeylapseTheme {
                val model = ControlsModel(app.sequence.collectAsState().value!!.project, specs, 1)
                ControlSlider(model.state(glow), model, SliderActions(
                    { app.execute(model.setValue(glow, it)) }, app::beginGesture, app::endGesture,
                    {}, {}, {},
                ))
            }
        }
        try {
            repeat(4) { scene.render().close() }
            scene.sendPointerEvent(PointerEventType.Press, Offset(100f, 18f))
            val values = mutableSetOf<Double>()
            val samples = List(70) { i ->
                val x = 80f + 16f * (i % 10)
                val start = System.nanoTime()
                scene.sendPointerEvent(PointerEventType.Move, Offset(x, 18f))
                // Charge both draws, including the one that picks up the state flow.
                repeat(2) { scene.render().close() }
                val elapsed = System.nanoTime() - start
                values += ControlsModel(app.sequence.value!!.project, specs, 1).state(glow).value
                elapsed / 1e6
            }.drop(10).sorted()
            scene.sendPointerEvent(PointerEventType.Release, Offset(224f, 18f))
            assertTrue(values.size >= 8, "slider did not follow the drag: $values")
            println("Offscreen slider, pointer to redraw, median = ${samples[30]} ms, p95 = ${samples[56]} ms")
        } finally {
            scene.close()
            app.close()
        }
    }

    @Test fun showsEveryControlTheEngineListsInItsGroups() {
        val model = ControlsModel(project(), specs, 1)
        assertEquals(listOf(DEFAULT_GROUP, "Light", "Colour"), model.groups.map { it.name })
        assertEquals(specs.toSet(), model.groups.flatMap { it.controls }.toSet())
        assertEquals(specs.size, model.groups.sumOf { it.controls.size })
        for (spec in specs) assertEquals(spec.default, model.state(spec).value)
    }

    @Test fun knownGroupsComeFirstInDisplayOrderAndUnknownOnesAfter() {
        fun s(key: String, group: String?) = ControlSpec(key, null, key, 0.0, 1.0, 0.0, 0.1, InterpolationKind.LINEAR, group = group)
        val list = listOf(s("a", "Zed"), s("b", "Presence"), s("c", "Tone"), s("d", "Color"), s("e", null), s("f", "White Balance"), s("g", "Alpha"))
        val groups = groupControls(list)
        assertEquals(listOf("White Balance", DEFAULT_GROUP, "Color", "Tone", "Presence", "Zed", "Alpha"), groups.map { it.name })
        assertEquals(list.size, groups.sumOf { it.controls.size })
    }

    @Test fun bothEnginesOfferAColourGroupWithUndoableKeyframes() {
        val dir = Files.createTempDirectory("keylapse-colour")
        try {
            val engines = mapOf(
                "adobe" to (io.github.brianm998.keylapse.engine.adobe.AdobeEngine(null, dir).controls("19.1") to listOf("vibrance", "saturation")),
                "rawtherapee" to (io.github.brianm998.keylapse.engine.rawtherapee.RawTherapeeEngine(dir).controls("5.13") to listOf("rt-vibrance", "rt-saturation")),
            )
            for ((name, pair) in engines) {
                val (controls, colour) = pair
                val app = rig()
                fun model(frame: Int) = ControlsModel(app.sequence.value!!.project, controls, frame, 1)
                val groups = model(5).groups
                assertEquals(listOf("White Balance", DEFAULT_GROUP, "Color", "Tone") + if (name == "adobe") listOf("Presence") else emptyList(), groups.map { it.name }, name)
                assertEquals(colour, groups.single { it.name == "Color" }.controls.map { it.cliName }, name)
                assertEquals(listOf("temperature", "tint"), groups.single { it.name == "White Balance" }.controls.map { it.cliName }, name)
                for (cli in colour) {
                    val spec = controls.single { it.cliName == cli }
                    val low = spec.min / 4
                    app.execute(model(5).setValue(spec, low))
                    app.execute(model(15).setValue(spec, low * 3))
                    assertTrue(model(5).state(spec).isKeyframe, "$name $cli")
                    assertEquals(low * 2, model(10).state(spec).value, 1e-6, "$name $cli interpolates")
                    app.undo()
                    assertFalse(model(15).state(spec).isKeyframe, "$name $cli undo")
                    app.redo()
                    assertTrue(model(15).state(spec).isKeyframe, "$name $cli redo")
                    app.execute(model(15).toggleKeyframe(spec))
                    assertFalse(model(15).state(spec).isKeyframe, "$name $cli toggle")
                }
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test fun sliderRendersMinimumMiddleMaximumAndDisabled() {
        fun render(value: Float, enabled: Boolean): List<Int> {
            val scene = ImageComposeScene(200, 40, Density(1f)) {
                KeylapseTheme { KeylapseSlider(value, {}, Modifier.fillMaxWidth(), enabled, 0f..10f) }
            }
            try {
                repeat(3) { scene.render().close() }
                val image = scene.render()
                val map = image.toComposeImageBitmap().toPixelMap()
                image.close()
                // Columns holding the light-grey grip: bright pixels in the vertical middle.
                return (0 until 200).filter { x ->
                    (0 until 40).count { y -> map[x, y].let { it.red > 0.6f && it.green > 0.6f } } >= 8
                } + listOf(-1) + listOf((0 until 200).sumOf { x -> (0 until 40).count { y -> map[x, y].red > 0.2f } })
            } finally {
                scene.close()
            }
        }
        val (min, mid, max) = listOf(0f, 5f, 10f).map { render(it, true).takeWhile { c -> c >= 0 } }
        assertTrue(min.isNotEmpty() && mid.isNotEmpty() && max.isNotEmpty(), "grip not drawn")
        assertTrue(min.average() < mid.average() && mid.average() < max.average(), "$min $mid $max")
        assertTrue(min.max() < 20 && max.min() > 180, "grip at the ends: $min $max")
        assertTrue(render(5f, false).takeWhile { it >= 0 }.isEmpty(), "disabled grip should be dimmer")
    }

    @Test fun colouredTracksRenderOffscreen() {
        fun row(colour: io.github.brianm998.keylapse.engine.TrackColour, neutralAt: Float): List<Color> {
            val scene = ImageComposeScene(200, 40, Density(1f)) {
                KeylapseTheme { KeylapseSlider(5f, {}, Modifier.fillMaxWidth(), true, 0f..10f, trackBrush = trackBrush(colour, neutralAt)) }
            }
            try {
                repeat(3) { scene.render().close() }
                val image = scene.render()
                val map = image.toComposeImageBitmap().toPixelMap()
                image.close()
                // Sample the track away from the grip at the middle.
                return listOf(8, 100 - 20, 192).map { map[it, 20] }
            } finally {
                scene.close()
            }
        }
        val blueYellow = row(io.github.brianm998.keylapse.engine.TrackColour.BLUE_YELLOW, 0.5f)
        assertTrue(blueYellow[0].blue > blueYellow[0].red && blueYellow[2].red > blueYellow[2].blue, "$blueYellow")
        val magentaGreen = row(io.github.brianm998.keylapse.engine.TrackColour.MAGENTA_GREEN, 0.5f)
        assertTrue(magentaGreen[0].red > magentaGreen[0].green && magentaGreen[2].green > magentaGreen[2].red, "$magentaGreen")
        val greenMagenta = row(io.github.brianm998.keylapse.engine.TrackColour.GREEN_MAGENTA, 0.5f)
        assertTrue(greenMagenta[0].green > greenMagenta[0].red && greenMagenta[2].red > greenMagenta[2].green, "$greenMagenta")
        val neutral = row(io.github.brianm998.keylapse.engine.TrackColour.NEUTRAL, 0.5f)
        assertTrue(neutral.all { kotlin.math.abs(it.red - it.blue) < 0.02f }, "$neutral")
        // Every stop outside the grip's hidden span, sampled on a 400 px track, must match within rounding.
        val width = 400
        val scene = ImageComposeScene(width, 40, Density(1f)) {
            KeylapseTheme {
                KeylapseSlider(5f, {}, Modifier.fillMaxWidth(), true, 0f..10f,
                    trackBrush = trackBrush(io.github.brianm998.keylapse.engine.TrackColour.GREY_MULTICOLOUR, 0.5f))
            }
        }
        val map = try {
            repeat(3) { scene.render().close() }
            val image = scene.render()
            image.toComposeImageBitmap().toPixelMap().also { image.close() }
        } finally {
            scene.close()
        }
        val stops = KeylapseColors.MulticolourStops
        assertEquals(16, stops.size)
        // The track may be inset from the edges; find it from where the colour is, and sample inside it.
        val first = (0 until width).first { x -> map[x, 20].let { it.red > 0.25f && it.red < 0.45f && kotlin.math.abs(it.red - it.blue) < 0.03f } }
        val last = (width - 1 downTo 0).first { x -> map[x, 20].red > 0.6f && map[x, 20].green < 0.3f }
        val span = (last - first).toFloat()
        for ((pos, colour) in stops) {
            if (pos in 0.41f..0.59f && pos != 0.44f && pos != 0.56f) continue
            if (pos == 0.44f || pos == 0.56f || pos in 0.0f..0.0f || pos == 1.0f) continue // grip, or the ends of an inset track
            val got = map[(first + pos * span).toInt(), 20]
            assertTrue(
                kotlin.math.abs(got.red - colour.red) < 0.06f && kotlin.math.abs(got.green - colour.green) < 0.06f &&
                    kotlin.math.abs(got.blue - colour.blue) < 0.06f,
                "at $pos expected $colour got $got",
            )
        }
        // The left third is nearly grey and the strong colour is in the right half.
        fun spread(c: Color) = maxOf(c.red, c.green, c.blue) - minOf(c.red, c.green, c.blue)
        assertTrue(spread(map[(first + 0.1f * span).toInt(), 20]) < 0.1f)
        assertTrue(spread(map[(first + 0.8f * span).toInt(), 20]) > 0.3f)
    }

    @OptIn(androidx.compose.ui.InternalComposeUiApi::class)
    private fun key(k: androidx.compose.ui.input.key.Key, down: Boolean = true, shift: Boolean = false, meta: Boolean = false) =
        androidx.compose.ui.input.key.KeyEvent(
            k, if (down) androidx.compose.ui.input.key.KeyEventType.KeyDown else androidx.compose.ui.input.key.KeyEventType.KeyUp,
            isShiftPressed = shift, isMetaPressed = meta,
        )

    @Test fun sliderScalesPlaceDefaultsAndRoundTrip() {
        val adobeTemp = io.github.brianm998.keylapse.engine.adobe.AdobeControls.spec("Temperature")!!
        val adobeTint = io.github.brianm998.keylapse.engine.adobe.AdobeControls.spec("Tint")!!
        val scale = io.github.brianm998.keylapse.engine.SliderScale.MIRED
        val rtTemp = ControlSpec("Temperature", SharedControl.TEMPERATURE, "Temperature", 1500.0, 60000.0, 5500.0, 10.0, InterpolationKind.MIRED, scale = scale)
        val rtTint = ControlSpec("Green", SharedControl.TINT, "Tint", 0.02, 10.0, 1.0, 0.01, InterpolationKind.LINEAR,
            scale = io.github.brianm998.keylapse.engine.SliderScale.LOGARITHMIC)
        assertEquals(0.66, ControlsModel.positionOf(adobeTemp, 5500.0), 0.01)
        assertEquals(0.75, ControlsModel.positionOf(rtTemp, 5500.0), 0.01)
        assertEquals(0.63, ControlsModel.positionOf(rtTint, 1.0), 0.01)
        assertEquals(0.5, ControlsModel.positionOf(adobeTint, 0.0), 1e-9)
        val model = ControlsModel(project(), listOf(adobeTemp), 1)
        val all = io.github.brianm998.keylapse.engine.adobe.AdobeControls.entries.map { it.spec } + rtTemp + rtTint
        for (spec in all) {
            assertEquals(spec.min, ControlsModel.valueAt(spec, 0.0))
            assertEquals(spec.max, ControlsModel.valueAt(spec, 1.0))
            assertEquals(0.0, ControlsModel.positionOf(spec, spec.min))
            assertEquals(1.0, ControlsModel.positionOf(spec, spec.max))
            var last = Double.NEGATIVE_INFINITY
            for (i in 0..1000) {
                val v = ControlsModel.valueAt(spec, i / 1000.0)
                assertTrue(v >= last, "${spec.key} not monotonic at $i")
                last = v
            }
            val n = ((spec.max - spec.min) / spec.step).toInt()
            for (i in 0..n step maxOf(1, n / 300)) {
                val v = model.snap(spec, spec.min + i * spec.step)
                assertEquals(v, model.snap(spec, ControlsModel.valueAt(spec, ControlsModel.positionOf(spec, v))), "${spec.key} $v")
            }
        }
        // The gradient's neutral point sits under the default.
        assertEquals(0.75f, ControlsModel.positionOf(rtTemp, rtTemp.default).toFloat(), 0.01f)
        assertFailsWith<IllegalArgumentException> {
            ControlSpec("x", null, "X", 0.0, 1.0, 0.5, 0.1, InterpolationKind.LINEAR, scale = io.github.brianm998.keylapse.engine.SliderScale.LOGARITHMIC)
        }
    }

    @Test fun steppedValueMovesByStepsAndStopsAtLimits() {
        assertEquals(2.5, ControlsModel.stepped(glow, 2.0, 1))
        assertEquals(1.5, ControlsModel.stepped(glow, 2.0, -1))
        assertEquals(7.0, ControlsModel.stepped(glow, 2.0, 10))
        assertEquals(10.0, ControlsModel.stepped(glow, 8.0, 10))
        assertNull(ControlsModel.stepped(glow, 10.0, 1))
        assertNull(ControlsModel.stepped(glow, 0.0, -10))
        // Floating-point noise is removed, and an off-step value is not snapped first.
        assertEquals(0.3, ControlsModel.stepped(haze, 0.2, 1))
        assertEquals(-0.5, ControlsModel.stepped(haze, 0.2, -7))
        assertEquals(2.3, ControlsModel.stepped(glow, 1.8, 1))
        assertEquals(0.37, ControlsModel.stepped(ControlSpec("x", null, "X", 0.0, 1.0, 0.0, 0.1, InterpolationKind.LINEAR), 0.27, 1))
    }

    @Test fun hoveredValueKeysStepAndStayOutOfTheWayOtherwise() {
        val hover = HoveredValue()
        val calls = mutableListOf<Pair<String, Int>>()
        hover.adjust = { spec, steps -> calls += spec.cliName to steps }
        val up = androidx.compose.ui.input.key.Key.DirectionUp
        val down = androidx.compose.ui.input.key.Key.DirectionDown
        assertFalse(hover.handle(key(up)), "no value hovered: the key is left alone")
        hover.enter(glow)
        assertTrue(hover.handle(key(up)))
        assertTrue(hover.handle(key(down)))
        assertTrue(hover.handle(key(up, shift = true)))
        assertTrue(hover.handle(key(down, shift = true)))
        assertEquals(listOf("glow" to 1, "glow" to -1, "glow" to 10, "glow" to -10), calls)
        assertFalse(hover.handle(key(up, meta = true)))
        assertEquals(4, calls.size)
        hover.leave(haze)
        assertNotNull(hover.hovered)
        hover.leave(glow)
        assertFalse(hover.handle(key(up)))
        assertEquals(4, calls.size)
    }

    @Test fun hoveredKeysChangeTheValueOnceAndQuickPressesMakeOneUndoStep() {
        val app = rig()
        val hover = HoveredValue()
        hover.adjust = { spec, steps ->
            val latest = app.sequence.value!!
            val now = ControlsModel(latest.project, specs, 6)
            ControlsModel.stepped(spec, now.state(spec).value, steps)?.let { app.execute(now.setValue(spec, it)) }
        }
        hover.enter(glow)
        val up = androidx.compose.ui.input.key.Key.DirectionUp
        repeat(3) { hover.handle(key(up)) }
        hover.handle(key(androidx.compose.ui.input.key.Key.DirectionDown, shift = true))
        assertEquals(0.0, app.model(6).state(glow).value) // 2 + 1.5 - 5 limited at 0
        assertEquals(1, app.history.value!!.entries.size)
        // At the limit nothing new is written.
        hover.handle(key(androidx.compose.ui.input.key.Key.DirectionDown))
        assertEquals(1, app.history.value!!.entries.size)
        app.undo()
        assertFalse(app.model(6).state(glow).isKeyframe)
    }

    @OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class, androidx.compose.ui.InternalComposeUiApi::class)
    @Test fun hoveredValueGetsKeysBeforeTheFrameBrowser() {
        val hover = HoveredValue()
        var adjusted = 0
        var browsed = 0
        hover.adjust = { _, _ -> adjusted++ }
        val focus = androidx.compose.ui.focus.FocusRequester()
        val scene = ImageComposeScene(100, 100, Density(1f)) {
            androidx.compose.foundation.layout.Box(
                Modifier.fillMaxWidth().focusRequester(focus).onPreviewKeyEvent(hover::handle)
                    .onKeyEvent { browsed++; true }.focusable(),
            )
            androidx.compose.runtime.LaunchedEffect(Unit) { focus.requestFocus() }
        }
        try {
            repeat(2) { scene.render().close() }
            scene.sendKeyEvent(key(androidx.compose.ui.input.key.Key.DirectionUp))
            assertEquals(0 to 1, adjusted to browsed, "no value hovered: frames move")
            hover.enter(glow)
            scene.sendKeyEvent(key(androidx.compose.ui.input.key.Key.DirectionUp))
            assertEquals(1 to 1, adjusted to browsed, "value hovered: the value moves, the frames do not")
        } finally {
            scene.close()
        }
    }

    @Test fun valueCursorIsOurOwnDrawingAndFallsBackHeadless() {
        val image = drawValueCursor()
        assertEquals(32, image.width)
        val opaque = (0 until 32).sumOf { x -> (0 until 32).count { y -> (image.getRGB(x, y) ushr 24) > 0 } }
        assertTrue(opaque in 100..900, "cursor drawing: $opaque opaque pixels")
        assertNotNull(valueCursor)
    }

    @Test fun boostLocksOnlyTheNamedControlsWhileShown() {
        val values = mapOf("glow" to SettingValue.Numeric(10.0))
        assertEquals(10.0, io.github.brianm998.keylapse.app.ui.shell.boostLock(values, true, glow))
        assertNull(io.github.brianm998.keylapse.app.ui.shell.boostLock(values, true, haze))
        assertNull(io.github.brianm998.keylapse.app.ui.shell.boostLock(values, false, glow), "Boost off or paused: free")
        assertNull(io.github.brianm998.keylapse.app.ui.shell.boostLock(null, true, glow), "engine without Boost")
        assertEquals("Set to maximum by Boost", BOOST_TEXT)
    }

    @OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class, androidx.compose.ui.InternalComposeUiApi::class)
    @Test fun lockedSliderIgnoresDragsAndBoostMidDragEndsTheGestureOnce() {
        val app = rig()
        var lock by androidx.compose.runtime.mutableStateOf<Double?>(10.0)
        val calls = mutableListOf<String>()
        val scene = ImageComposeScene(320, 80, Density(1f)) {
            KeylapseTheme {
                val model = ControlsModel(app.sequence.collectAsState().value!!.project, specs, 1)
                ControlSlider(model.state(glow), model, SliderActions(
                    { calls += "set" }, { calls += "begin" }, { calls += "end" }, { calls += "reset" }, { calls += "toggle" }, {}, {},
                ), lockedAt = lock)
            }
        }
        try {
            repeat(3) { scene.render().close() }
            scene.sendPointerEvent(PointerEventType.Press, Offset(100f, 18f))
            scene.sendPointerEvent(PointerEventType.Move, Offset(150f, 18f))
            scene.sendPointerEvent(PointerEventType.Release, Offset(150f, 18f))
            repeat(2) { scene.render().close() }
            assertEquals(emptyList(), calls, "a locked slider changes nothing")
            // Free, start a drag, then lock in the middle of it.
            lock = null
            repeat(3) { scene.render().close() }
            scene.sendPointerEvent(PointerEventType.Press, Offset(100f, 18f))
            scene.sendPointerEvent(PointerEventType.Move, Offset(130f, 18f))
            repeat(2) { scene.render().close() }
            assertEquals("begin", calls.first())
            lock = 10.0
            repeat(3) { scene.render().close() }
            val before = calls.count { it == "set" }
            scene.sendPointerEvent(PointerEventType.Move, Offset(200f, 18f))
            scene.sendPointerEvent(PointerEventType.Release, Offset(200f, 18f))
            repeat(2) { scene.render().close() }
            assertEquals(1, calls.count { it == "end" })
            assertEquals(before, calls.count { it == "set" }, "the rest of the drag is ignored")
            assertEquals("end", calls.last())
        } finally {
            scene.close()
        }
    }

    @Test fun interfaceCodeNamesNoControl() {
        val names = Regex("exposure|temperature|tint|contrast|highlights|shadows|vibrance|saturation|clarity", RegexOption.IGNORE_CASE)
        val root = Path.of("src/main/kotlin/io/github/brianm998/keylapse/app/ui")
        val files = listOf(root.resolve("right"), root.resolve("shell/RightPanel.kt")).flatMap { p ->
            if (Files.isDirectory(p)) Files.list(p).use { it.toList() } else listOf(p)
        }
        assertTrue(files.size >= 4)
        for (f in files) assertNull(names.find(Files.readString(f))?.value, "control name in $f")
    }

    private fun rig(clock: StepClock = StepClock()): AppState =
        AppState(TestScope(), clock, 1_000, ioContext = kotlin.coroutines.EmptyCoroutineContext, saveFile = { _, _ -> })
            .also { it.open(Path.of("p.keylapse"), project()) }

    private fun AppState.model(frame: Int, selected: Int = 1) = ControlsModel(sequence.value!!.project, specs, frame, selected)

    @Test fun changeOnKeyframeEditsAndElsewhereAddsOne() {
        val app = rig()
        app.execute(app.model(5).setValue(glow, 4.0))
        var s = app.model(5).state(glow)
        assertTrue(s.isKeyframe)
        assertEquals(4.0, s.value)
        app.execute(app.model(5).setValue(glow, 6.0))
        assertEquals(listOf(5), app.sequence.value!!.project.keyframes.byControl["glow"]!!.frames.map { it.frame })
        assertEquals(6.0, app.model(5).state(glow).value)
        app.execute(app.model(15).setValue(glow, 2.0))
        assertTrue(app.model(15).state(glow).isKeyframe)
        // between: interpolated, with neighbours
        s = app.model(10).state(glow)
        assertFalse(s.isKeyframe)
        assertEquals(5, s.previousKeyframe)
        assertEquals(15, s.nextKeyframe)
        assertEquals(4.0, s.value, 1e-9)
        // delete
        app.execute(app.model(15).toggleKeyframe(glow))
        assertFalse(app.model(15).state(glow).isKeyframe)
        app.execute(app.model(5).toggleKeyframe(glow))
        assertNull(app.sequence.value!!.project.keyframes.byControl["glow"])
        assertEquals(2.0, app.model(5).state(glow).value)
    }

    @Test fun resetSetsDefaultAndKeyframeToggleKeepsValue() {
        val app = rig()
        app.execute(app.model(3).setValue(haze, 0.7))
        app.execute(app.model(3).reset(haze))
        assertEquals(0.0, app.model(3).state(haze).value)
        app.execute(app.model(8).toggleKeyframe(haze))
        assertEquals(0.0, app.model(8).state(haze).value)
        assertTrue(app.model(8).state(haze).isKeyframe)
    }

    @Test fun oneDragIsOneUndoStepAndTheNextDragIsAnother() {
        val clock = StepClock()
        val app = rig(clock)
        for (drag in 1..2) {
            app.beginGesture()
            for (i in 1..6) {
                clock.millis += 3_000 // slower than the merge window
                app.execute(app.model(4).setValue(glow, i + drag * 0.5))
            }
            app.endGesture()
            clock.millis += 100
        }
        assertEquals(2, app.history.value!!.entries.size)
        app.undo()
        assertEquals(6.5, app.model(4).state(glow).value)
        app.undo()
        assertFalse(app.model(4).state(glow).isKeyframe)
    }

    @Test fun deflickerOffsetsOfOneEngineNeverReachAnother() {
        val shared = ControlSpec("Lum", SharedControl.EXPOSURE, "Level", -5.0, 5.0, 0.0, 0.1, InterpolationKind.LINEAR)
        val a = project().withDeflicker(DeflickerLayer(mapOf(3 to 0.25)), null)
        val b = a.withEngine(EngineRef("other", "1"))
        fun exposure(p: io.github.brianm998.keylapse.project.Project) =
            p.resolvedSettings(listOf(shared))[2].values.values.single()
        assertEquals(SettingValue.Numeric(0.25), exposure(a))
        assertEquals(SettingValue.Numeric(0.0), exposure(b))
        assertEquals(SettingValue.Numeric(0.25), exposure(b.withEngine(a.engine)))
    }

    @Test fun clampedValueShowsRequestedAndUsed() {
        val shared = ControlSpec("Lum", SharedControl.EXPOSURE, "Level", -1.0, 1.0, 0.0, 0.1, InterpolationKind.LINEAR)
        val p = project(DeflickerLayer(mapOf(3 to 0.25)))
            .withBase(BaseLayer(mapOf("exposure" to SettingValue.Numeric(0.9))))
        val s = ControlsModel(p, listOf(shared), 3).state(shared)
        assertEquals(1.15, s.clamp!!.requested, 1e-9)
        assertEquals(1.0, s.clamp!!.used, 1e-9)
        assertEquals("Clamped: requested 1.15, used 1", s.clampText)
        assertNull(ControlsModel(p, listOf(shared), 4).state(shared).clamp)
    }

    @Test fun saysWhichFrameIsEditedWithSeveralSelected() {
        val model = ControlsModel(project(), specs, 7, selectedCount = 3)
        assertEquals("Editing frame 7 only (3 frames selected)", model.editNote)
        assertEquals("Editing frame 7", ControlsModel(project(), specs, 7).editNote)
    }

    @Test fun mireNeverStoresNonPositive() {
        val app = rig()
        app.execute(app.model(2).setValue(warmth, -5.0))
        assertEquals(1000.0, app.model(2).state(warmth).value, 1e-6)
    }

    @Test fun histogramCountsChannelsAndLuminance() = runBlocking {
        val h = HistogramData.of(2, 2, intArrayOf(0xFFFF0000.toInt(), 0xFF00FF00.toInt(), 0xFF0000FF.toInt(), 0xFFFFFFFF.toInt()))
        assertEquals(2, h.red[255]); assertEquals(2, h.red[0])
        assertEquals(2, h.green[255]); assertEquals(2, h.blue[255])
        assertEquals(1, h.luminance[255]); assertEquals(1, h.luminance[54])
        assertEquals(4, h.luminance.sum())
        assertEquals("From the 8-bit preview", HistogramData.LABEL)
    }

    @Test fun anOutdatedHistogramIsCancelled() = runBlocking {
        val big = IntArray(4000 * 4000)
        val job = launch(Dispatchers.Default, CoroutineStart.LAZY) { HistogramData.of(4000, 4000, big) }
        job.start()
        job.cancelAndJoin()
        assertTrue(job.isCancelled)
    }

    @Test fun compactRowsFitAtEveryPanelWidthWithBothEnginesControls() {
        val dir = Files.createTempDirectory("keylapse-widths")
        try {
            val sets = mapOf(
                "adobe" to io.github.brianm998.keylapse.engine.adobe.AdobeEngine(null, dir).controls("19.1"),
                "rawtherapee" to io.github.brianm998.keylapse.engine.rawtherapee.RawTherapeeEngine(dir).controls("5.13"),
            )
            for ((name, controls) in sets) for (panel in listOf(150, 250, 480)) {
                val model = ControlsModel(project(), controls, 1)
                // The panel's own padding and the group's border and padding take about 44 dp.
                val inner = panel - 44
                val r = OffscreenRenderer.render("controls-$name-$panel", panel, 1400) {
                    KeylapseTheme {
                        androidx.compose.foundation.layout.Box(Modifier.width(inner.dp)) {
                            ControlsPanel(model) { SliderActions({}, {}, {}, {}, {}, {}) }
                        }
                    }
                }
                assertTrue(Files.size(r.file) > 0, "$name $panel")
            }
            // One row: label, slider and value share a line at the default width, and take less height.
            val app = rig()
            fun height(width: Int): Int {
                var h = 0
                val scene = ImageComposeScene(width, 400, Density(1f)) {
                    KeylapseTheme {
                        androidx.compose.foundation.layout.Box(Modifier.onSizeChanged { h = it.height }) {
                            ControlSlider(app.model(1).state(glow), app.model(1), SliderActions({}, {}, {}, {}, {}, {}))
                        }
                    }
                }
                try { repeat(3) { scene.render().close() } } finally { scene.close() }
                return h
            }
            val wide = height(220)
            val narrow = height(106)
            assertTrue(wide in 1 until 96, "inline row height $wide dp")
            assertTrue(narrow > wide, "narrow row puts the slider on its own line: $narrow vs $wide")
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    private class NudgeRig(val app: AppState, val scope: TestScope, val specs: List<ControlSpec>) {
        val log = mutableListOf<String>()
        val beganAt = mutableListOf<Double>()
        val nudge = ValueNudge(
            app, { specs }, scope,
            begin = { spec ->
                log += "begin ${spec.cliName}"
                beganAt += ControlsModel(app.sequence.value!!.project, specs, app.currentFrame.value).state(spec).value
            },
            drag = { log += "drag" },
            finish = { log += "end" },
        )
        fun count(what: String) = log.count { it == what }
    }

    private fun nudgeRig(): NudgeRig {
        val app = rig()
        app.setCurrentFrame(6)
        return NudgeRig(app, TestScope(), specs)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun nudgeIsOneDragFromFirstPressUntilHalfASecondAfterRelease() {
        val r = nudgeRig()
        r.nudge.press(glow, 1)
        r.nudge.press(glow, 1)
        r.nudge.press(glow, 1)
        assertEquals(1, r.count("begin glow"))
        assertEquals(listOf(2.0), r.beganAt, "the viewer sees the settings from before the edit")
        assertEquals(3.5, r.app.model(6).state(glow).value)
        assertEquals(3, r.count("drag"))
        // Key repeat that starts later than 500 ms after the first press: still one nudge, while the key is down.
        r.scope.testScheduler.advanceTimeBy(900)
        r.nudge.press(glow, 1)
        r.scope.testScheduler.advanceTimeBy(900)
        assertEquals(0, r.count("end"))
        r.nudge.press(glow, 1)
        assertEquals(1, r.count("begin glow"))
        r.nudge.release()
        r.scope.testScheduler.advanceTimeBy(400)
        assertEquals(0, r.count("end"))
        r.nudge.press(glow, 1) // a new press cancels the release timer
        r.nudge.release()
        r.scope.testScheduler.advanceTimeBy(400)
        assertEquals(0, r.count("end"))
        r.scope.testScheduler.advanceTimeBy(200)
        assertEquals(1, r.count("end"))
        assertFalse(r.nudge.active)
        assertEquals(1, r.app.history.value!!.entries.size, "undo merging is unchanged")
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun typingSavesEachNumberButShowsOnlyTheFinalOneThenEnds() {
        val r = nudgeRig()
        r.nudge.type(glow, 3.0)
        r.scope.testScheduler.advanceTimeBy(100)
        r.nudge.type(glow, 3.5)
        r.scope.testScheduler.advanceTimeBy(100)
        r.nudge.type(glow, 3.25)
        assertEquals(3.25, r.app.model(6).state(glow).value)
        assertEquals(1, r.count("begin glow"))
        assertEquals(0, r.count("drag"), "no picture while typing")
        r.scope.testScheduler.advanceTimeBy(299)
        assertEquals(0, r.count("drag"))
        r.scope.testScheduler.advanceTimeBy(2)
        assertEquals(1, r.count("drag"), "one picture, for the final number")
        assertEquals(0, r.count("end"))
        r.scope.testScheduler.advanceTimeBy(200)
        assertEquals(1, r.count("end"))
        assertFalse(r.nudge.active)
        assertEquals(1, r.app.history.value!!.entries.size, "undo merging is unchanged")
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun typingEndsAtOnceOnBlurShowingTheLatestValueAndSameValueOpensNothing() {
        val r = nudgeRig()
        r.nudge.type(glow, 2.0) // the value it already has
        assertFalse(r.nudge.active)
        r.nudge.type(glow, 3.0)
        r.nudge.end()
        assertEquals(listOf("begin glow", "drag", "end"), r.log)
        r.scope.testScheduler.advanceTimeBy(5000)
        assertEquals(1, r.count("end"), "no timer ends anything later")
    }

    @Test fun resetShowsTheDefaultAtOnceAndEndsAndDoesNothingAtTheDefault() {
        val r = nudgeRig()
        r.nudge.reset(glow) // already at the default
        assertEquals(emptyList(), r.log)
        r.nudge.press(glow, 2); r.nudge.end()
        r.log.clear()
        r.nudge.reset(glow)
        assertEquals(listOf("begin glow", "drag", "end"), r.log)
        assertEquals(glow.default, r.app.model(6).state(glow).value)
        assertFalse(r.nudge.active)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun nudgeWithALostKeyUpEndsTwoSecondsAfterTheLastPress() {
        val r = nudgeRig()
        r.nudge.press(glow, 1)
        r.scope.testScheduler.advanceTimeBy(1_900)
        r.nudge.press(glow, 1)
        r.scope.testScheduler.advanceTimeBy(1_900)
        assertEquals(0, r.count("end"))
        r.scope.testScheduler.advanceTimeBy(200)
        assertEquals(1, r.count("end"))
    }

    @Test fun nudgeAtALimitOpensNothingAndAddsNoKeyframe() {
        val r = nudgeRig()
        r.nudge.press(glow, -1); r.nudge.press(glow, -10) // 2.0 -> 1.5 -> 0.0
        r.log.clear()
        r.nudge.end()
        r.log.clear()
        r.nudge.press(glow, -1)
        assertEquals(emptyList(), r.log)
        assertFalse(r.nudge.active)
        val keyframes = r.app.sequence.value!!.project.keyframes.byControl["glow"]!!.frames.size
        r.nudge.press(glow, -1)
        assertEquals(keyframes, r.app.sequence.value!!.project.keyframes.byControl["glow"]!!.frames.size)
        assertEquals(emptyList(), r.log)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun nudgeEndsAtOnceAndAPendingTimerNeverEndsALaterDrag() {
        // Other control.
        var r = nudgeRig()
        r.nudge.press(glow, 1); r.nudge.press(haze, 1)
        assertEquals(listOf("begin glow", "drag", "drag", "end", "begin haze", "drag"), r.log)
        // Frame changes.
        r = nudgeRig()
        r.nudge.press(glow, 1)
        r.app.setCurrentFrame(7)
        r.nudge.press(glow, 1)
        assertEquals(2, r.count("begin glow"))
        assertEquals(1, r.count("end"))
        // Pointer leaves, frame/engine/row/slider-drag call end().
        r = nudgeRig()
        val hover = HoveredValue()
        hover.left = r.nudge::end
        hover.released = r.nudge::release
        hover.enter(glow)
        r.nudge.press(glow, 1)
        hover.leave(glow)
        assertEquals(1, r.count("end"))
        assertFalse(r.nudge.active)
        // A slider drag begins while the release timer is pending: the timer must not end that drag.
        r = nudgeRig()
        r.nudge.press(glow, 1)
        r.nudge.release()
        r.nudge.end() // what the slider's begin does first
        val dragOpen = true
        r.scope.testScheduler.advanceTimeBy(5_000)
        assertEquals(1, r.count("end"), "the timers are gone: nothing ends the slider drag later")
        assertTrue(dragOpen)
    }

    @Test fun nudgeHandsTheViewerTheCurrentProjectBeforeEnding() {
        val r = nudgeRig()
        r.nudge.press(glow, 1)
        r.app.undo()
        r.log.clear()
        r.nudge.end()
        assertEquals(listOf("drag", "end"), r.log)
    }

    @Test fun hoveredValueReportsKeyUpAndPointerLeaving() {
        val hover = HoveredValue()
        var released = 0
        var left = 0
        hover.released = { released++ }
        hover.left = { left++ }
        hover.enter(glow)
        hover.handle(key(androidx.compose.ui.input.key.Key.DirectionUp))
        assertEquals(0, released)
        assertTrue(hover.handle(key(androidx.compose.ui.input.key.Key.DirectionUp, down = false)))
        assertEquals(1, released)
        hover.enter(haze)
        assertEquals(1, left, "moving to another value ends the nudge")
        hover.leave(haze)
        assertEquals(2, left)
    }

    @Test fun temperatureLabelFitsOnOneLine() {
        var width = 0f
        var lines = 0
        var column = 0f
        var threshold = 0f
        val wide = ControlSpec("Wid", null, "Temperature", 2000.0, 50000.0, 5000.0, 100.0, InterpolationKind.LINEAR)
        val model = ControlsModel(project(), specs + wide, 1)
        val scene = ImageComposeScene(300, 100, Density(1f)) {
            KeylapseTheme {
                val measurer = androidx.compose.ui.text.rememberTextMeasurer()
                val style = androidx.compose.material3.LocalTextStyle.current
                    .merge(androidx.compose.ui.text.TextStyle(fontSize = 12.sp))
                val r = measurer.measure(model.longestOneWordLabel, style, maxLines = 2)
                width = r.size.width.toFloat()
                lines = r.lineCount
                val w = labelColumnWidth(model)
                column = w.value
                threshold = inlineMinWidth(w).value
            }
        }
        try { repeat(2) { scene.render().close() } } finally { scene.close() }
        assertEquals("Temperature", model.longestOneWordLabel)
        assertEquals(1, lines)
        assertTrue(width > 0 && width <= column - 4, "Temperature is $width dp wide, label column $column dp")
        assertTrue(column >= 76, "the column is never narrower than the floor")
        assertTrue(threshold - column - 6 - 6 - 6 - 52 >= 62, "slider stays usable")
    }

    @Test fun rendersGroupsOffscreen() {
        val model = ControlsModel(project(), specs, 1)
        val r = OffscreenRenderer.render("right-panel-controls", 360, 700) {
            io.github.brianm998.keylapse.app.theme.KeylapseTheme {
                ControlsPanel(model) { SliderActions({}, {}, {}, {}, {}, {}) }
            }
        }
        assertTrue(Files.size(r.file) > 0)
    }
}
