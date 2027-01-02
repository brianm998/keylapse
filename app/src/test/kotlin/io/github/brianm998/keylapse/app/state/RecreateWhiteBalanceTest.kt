package io.github.brianm998.keylapse.app.state

import io.github.brianm998.keylapse.core.ControlKey
import io.github.brianm998.keylapse.core.InterpolationKind
import io.github.brianm998.keylapse.core.SettingValue
import io.github.brianm998.keylapse.core.valueAt
import io.github.brianm998.keylapse.core.whitebalance.CameraColour
import io.github.brianm998.keylapse.core.whitebalance.CameraNeutral
import io.github.brianm998.keylapse.core.whitebalance.WhiteBalanceSetting
import io.github.brianm998.keylapse.engine.ControlSpec
import io.github.brianm998.keylapse.engine.SharedControl
import io.github.brianm998.keylapse.engine.WhiteBalanceScale
import io.github.brianm998.keylapse.engine.adobe.AdobeWhiteBalance
import io.github.brianm998.keylapse.engine.rawtherapee.RawTherapeeWhiteBalance
import io.github.brianm998.keylapse.project.EngineRef
import io.github.brianm998.keylapse.project.FrameRecord
import io.github.brianm998.keylapse.project.Project
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RecreateWhiteBalanceTest {
    private val camera = CameraColour.of(
        listOf(0.6886, -0.2314, -0.0094, -0.5285, 1.2967, 0.258, -0.0681, 0.129, 0.7468),
        listOf(0.6389, -0.1703, -0.0378, -0.4562, 1.2265, 0.2587, -0.067, 0.1489, 0.655),
    )
    private val adobeSpecs = listOf(
        ControlSpec("Exposure2012", SharedControl.EXPOSURE, "Exposure", -5.0, 5.0, 0.0, 0.01, InterpolationKind.LINEAR),
        ControlSpec("Temperature", SharedControl.TEMPERATURE, "Temperature", 2000.0, 50000.0, 5500.0, 50.0, InterpolationKind.MIRED),
        ControlSpec("Tint", SharedControl.TINT, "Tint", -150.0, 150.0, 0.0, 1.0, InterpolationKind.LINEAR),
    )
    private val rtSpecs = listOf(
        ControlSpec("Exposure", SharedControl.EXPOSURE, "Exposure", -5.0, 5.0, 0.0, 0.01, InterpolationKind.LINEAR),
        ControlSpec("Temperature", SharedControl.TEMPERATURE, "Temperature", 1500.0, 60000.0, 5500.0, 10.0, InterpolationKind.MIRED),
        ControlSpec("Green", SharedControl.TINT, "Tint", 0.02, 10.0, 1.0, 0.01, InterpolationKind.LINEAR),
    )
    private val adobeToRt = WhiteBalanceConversion(AdobeWhiteBalance(), RawTherapeeWhiteBalance(), camera)
    private val rtToAdobe = WhiteBalanceConversion(RawTherapeeWhiteBalance(), AdobeWhiteBalance(), camera)

    private fun key(spec: ControlSpec) = ControlKey(spec.cliName, spec.interpolation, SettingValue.Numeric(spec.default))
    private fun num(v: Double) = SettingValue.Numeric(v)
    private fun project(engine: String, specs: List<ControlSpec>): Project =
        Project("src", (1..50).map { FrameRecord("f$it.raw", 1, 1) }, EngineRef(engine, "1")).let {
            // A first keyframe on exposure sets up the frames.
            EditCommand.AddKeyframe(key(specs[0]), 10, num(0.5)).apply(it)
        }

    private fun Project.put(spec: ControlSpec, frame: Int, v: Double) =
        EditCommand.AddKeyframe(key(spec), frame, num(v)).apply(this)

    private fun Project.base(spec: ControlSpec, v: Double) = EditCommand.ChangeBaseValue(key(spec), num(v)).apply(this)

    private fun Project.at(id: String, frame: Int) = (keyframes.byControl[id]!!.valueAt(frame) as SettingValue.Numeric).value

    @Test
    fun `adobe to rawtherapee uses the reference values`() {
        var p = project("adobe", adobeSpecs).put(adobeSpecs[1], 10, 5500.0).put(adobeSpecs[2], 10, 0.0)
        p = p.put(adobeSpecs[1], 20, 8500.0).put(adobeSpecs[2], 20, -95.0)
        p = p.put(adobeSpecs[1], 30, 2000.0).put(adobeSpecs[2], 30, -45.0)
        val out = EditCommand.RecreateKeyframes(EngineRef("rawtherapee", "1"), adobeSpecs, rtSpecs, adobeToRt).apply(p)
        assertEquals(1e6 / 5565.0, 1e6 / out.at("temperature", 10), 2.0)
        assertEquals(1.081, out.at("tint", 10), 0.02)
        assertEquals(1e6 / 7057.0, 1e6 / out.at("temperature", 20), 2.0)
        assertEquals(1.844, out.at("tint", 20), 0.02)
        assertEquals(1e6 / 2750.0, 1e6 / out.at("temperature", 30), 2.0)
        assertEquals(2.156, out.at("tint", 30), 0.03)
        assertEquals(0.5, out.at("exposure", 10))
        assertEquals("rawtherapee", out.engine.id)
    }

    @Test
    fun `rawtherapee to adobe comes back to whole kelvin and whole tint`() {
        var p = project("rawtherapee", rtSpecs)
        p = p.put(rtSpecs[1], 20, 5565.0).put(rtSpecs[2], 20, 1.081)
        val out = EditCommand.RecreateKeyframes(EngineRef("adobe", "1"), rtSpecs, adobeSpecs, rtToAdobe).apply(p)
        assertEquals(1e6 / 5500.0, 1e6 / out.at("temperature", 20), 2.0)
        assertEquals(0.0, out.at("tint", 20), 2.0)
        for (f in listOf(10, 20)) for (id in listOf("temperature", "tint")) {
            val v = out.at(id, f)
            assertEquals(Math.rint(v), v, "$id at $f is whole")
        }
    }

    @Test
    fun `a curve on temperature with tint only at its base value, and the reverse`() {
        val base = project("adobe", adobeSpecs).base(adobeSpecs[2], -60.0).base(adobeSpecs[1], 4000.0)
        val tempCurve = base.put(adobeSpecs[1], 10, 3000.0).put(adobeSpecs[1], 30, 7000.0)
        val a = EditCommand.RecreateKeyframes(EngineRef("rawtherapee", "1"), adobeSpecs, rtSpecs, adobeToRt).apply(tempCurve)
        for (frame in listOf(10, 30)) {
            val temperature = tempCurve.at("temperature", frame)
            val expected = adobeToRt.convert(temperature, -60.0)
            assertEquals(Math.rint(expected.temperature), a.at("temperature", frame))
            assertEquals(Math.round(expected.tint * 1000.0) / 1000.0, a.at("tint", frame))
        }
        val tintCurve = base.put(adobeSpecs[2], 10, -20.0).put(adobeSpecs[2], 30, 40.0)
        val b = EditCommand.RecreateKeyframes(EngineRef("rawtherapee", "1"), adobeSpecs, rtSpecs, adobeToRt).apply(tintCurve)
        for (frame in listOf(10, 30)) {
            val expected = adobeToRt.convert(4000.0, tintCurve.at("tint", frame))
            assertEquals(Math.rint(expected.temperature), b.at("temperature", frame))
            assertEquals(Math.round(expected.tint * 1000.0) / 1000.0, b.at("tint", frame))
        }
    }

    @Test
    fun `values stay inside the new range`() {
        val tight = rtSpecs.map { if (it.shared == SharedControl.TEMPERATURE) it.copy(min = 3000.0, max = 4000.0, default = 3500.0) else it }
        val p = project("adobe", adobeSpecs).put(adobeSpecs[1], 20, 9000.0).put(adobeSpecs[2], 20, 100.0)
        val out = EditCommand.RecreateKeyframes(EngineRef("rawtherapee", "1"), adobeSpecs, tight, adobeToRt).apply(p)
        for (f in listOf(10, 20)) assertTrue(out.at("temperature", f) in 3000.0..4000.0)
        val wild = object : WhiteBalanceScale {
            override fun toNeutral(temperature: Double, tint: Double, camera: CameraColour) = CameraNeutral(0.5, 0.7)
            override fun fromNeutral(neutral: CameraNeutral, camera: CameraColour) = WhiteBalanceSetting(1e9, -1e9)
        }
        val c = WhiteBalanceConversion(wild, wild, camera)
        val limited = EditCommand.RecreateKeyframes(EngineRef("adobe", "1"), rtSpecs, adobeSpecs, c).apply(project("rawtherapee", rtSpecs))
        assertEquals(50000.0, limited.at("temperature", 10))
        assertEquals(-150.0, limited.at("tint", 10))
    }

    @Test
    fun `without a conversion temperature is copied and tint takes the default`() {
        val p = project("adobe", adobeSpecs).put(adobeSpecs[1], 20, 6500.0).put(adobeSpecs[2], 20, 30.0)
        val out = EditCommand.RecreateKeyframes(EngineRef("rawtherapee", "1"), adobeSpecs, rtSpecs).apply(p)
        assertEquals(6500.0, out.at("temperature", 10))
        assertEquals(1.0, out.at("tint", 10))
        assertEquals(1.0, out.at("tint", 20))
    }

    @Test
    fun `every new keyframe is not reviewed and the old engine keeps its keyframes`() {
        val p = project("adobe", adobeSpecs).put(adobeSpecs[1], 20, 6500.0)
        val out = EditCommand.RecreateKeyframes(EngineRef("rawtherapee", "1"), adobeSpecs, rtSpecs, adobeToRt).apply(p)
        assertEquals(setOf(10, 20), out.unreviewed)
        assertEquals(p.keyframes, out.recordOf("adobe").keyframes)
    }
}
