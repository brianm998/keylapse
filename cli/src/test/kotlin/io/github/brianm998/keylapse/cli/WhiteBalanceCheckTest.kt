package io.github.brianm998.keylapse.cli

import io.github.brianm998.keylapse.core.ControlKey
import io.github.brianm998.keylapse.core.InterpolationKind
import io.github.brianm998.keylapse.core.Keyframe
import io.github.brianm998.keylapse.core.KeyframeLayer
import io.github.brianm998.keylapse.core.Keyframes
import io.github.brianm998.keylapse.core.SettingValue
import io.github.brianm998.keylapse.core.whitebalance.CameraColour
import io.github.brianm998.keylapse.core.whitebalance.CameraNeutral
import io.github.brianm998.keylapse.core.whitebalance.WhiteBalanceSetting
import io.github.brianm998.keylapse.corpus.CorpusStore
import io.github.brianm998.keylapse.corpus.EngineSettings
import io.github.brianm998.keylapse.engine.FakeEngine
import io.github.brianm998.keylapse.engine.FrameJob
import io.github.brianm998.keylapse.engine.FrameResult
import io.github.brianm998.keylapse.engine.RawEngine
import io.github.brianm998.keylapse.engine.WhiteBalanceScale
import io.github.brianm998.keylapse.platform.CloneMethod
import io.github.brianm998.keylapse.platform.DiskSpace
import io.github.brianm998.keylapse.platform.FileCloner
import io.github.brianm998.keylapse.project.EngineRef
import kotlinx.coroutines.flow.Flow
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlin.io.path.writeBytes
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.sqrt
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail

/** A white balance model with a known answer: neutral from kelvin x [k] and tint, exactly invertible. */
private class FakeScale(private val k: Double) : WhiteBalanceScale {
    override fun toNeutral(temperature: Double, tint: Double, camera: CameraColour): CameraNeutral {
        val u = temperature * k
        return CameraNeutral(Math.sqrt(5500.0 / u), Math.sqrt(u / 5500.0) * exp(tint / 100))
    }

    override fun fromNeutral(neutral: CameraNeutral, camera: CameraColour): WhiteBalanceSetting {
        val u = 5500.0 / (neutral.r * neutral.r)
        return WhiteBalanceSetting((u / k).coerceIn(2000.0, 12000.0), (100 * ln(neutral.r * neutral.b)).coerceIn(-50.0, 50.0))
    }
}

/** A fake engine with a white balance model that records every preview job. */
private class ModelEngine(private val inner: FakeEngine, private val scale: WhiteBalanceScale, val jobs: MutableList<FrameJob>) : RawEngine by inner {
    override fun whiteBalanceScale() = scale

    override suspend fun renderPreviews(jobs: List<FrameJob>, longEdge: Int): Flow<FrameResult> {
        synchronized(this.jobs) { this.jobs += jobs }
        return inner.renderPreviews(jobs, longEdge)
    }
}

class WhiteBalanceCheckTest {
    private val base = Files.createTempDirectory("kl-wb-check").toRealPath()
    private val root = base.resolve("corpus")
    private val store = CorpusStore(
        root,
        object : DiskSpace { override fun freeBytes(path: Path): Long? = null },
        object : FileCloner {
            override fun clone(source: Path, target: Path): CloneMethod {
                Files.copy(source, target, StandardCopyOption.COPY_ATTRIBUTES)
                return CloneMethod.COPIED
            }
        },
        margin = 0,
    )
    private val adobeJobs = ArrayList<FrameJob>()
    private val rtJobs = ArrayList<FrameJob>()
    private val adobe = ModelEngine(FakeEngine(base.resolve("out-adobe"), "adobe"), FakeScale(1.0), adobeJobs)
    private val rt = ModelEngine(FakeEngine(base.resolve("out-rt"), "rawtherapee"), FakeScale(1.2), rtJobs)

    @AfterTest fun cleanup() { base.toFile().deleteRecursively() }

    private fun side(e: RawEngine, installed: Boolean = true) = WhiteBalanceSide(e.id, e, "1.0", installed)
    private val sides get() = listOf(side(adobe), side(rt))

    private fun keys(temperature: Boolean) =
        ControlKey(if (temperature) "temperature" else "tint", if (temperature) InterpolationKind.MIRED else InterpolationKind.LINEAR, SettingValue.Numeric(if (temperature) 5500.0 else 0.0))

    private fun layer(temperatures: Map<Int, Double>, tints: Map<Int, Double>) = KeyframeLayer(
        listOf(
            Keyframes(keys(true), temperatures.map { Keyframe(it.key, SettingValue.Numeric(it.value)) }),
            Keyframes(keys(false), tints.map { Keyframe(it.key, SettingValue.Numeric(it.value)) }),
        ),
    )

    /** 12 frames. The Adobe owner's temperature at frames 1, 4, 8 and 12; the RawTherapee one is the same light (kelvin / 1.2). RawTherapee has no tint at 8. */
    private fun addSequence(label: String, seed: Int, engines: List<String> = listOf("adobe", "rawtherapee")): Unit {
        val src = Files.createDirectories(base.resolve("src-$label"))
        val files = (1..12).map { i -> src.resolve("IMG_%04d.ARW".format(i)).also { it.writeBytes(ByteArray(300) { b -> (seed + i * 5 + b).toByte() }) } }
        val adobeT = mapOf(1 to 3000.0, 4 to 4500.0, 8 to 6000.0, 12 to 9000.0)
        val settings = engines.map { id ->
            if (id == "adobe") EngineSettings(EngineRef("adobe", "1.0"), keyframes = layer(adobeT, adobeT.mapValues { 10.0 }))
            else EngineSettings(EngineRef(id, "1.0"), keyframes = layer(adobeT.mapValues { it.value / 1.2 }, adobeT.filterKeys { it != 8 }.mapValues { 10.0 }))
        }
        store.add(files, label, 32, 24, settings)
    }

    private fun check(
        sides: List<WhiteBalanceSide> = this.sides,
        review: Map<String, Map<String, Set<Int>>> = emptyMap(),
    ) = WhiteBalanceCheck(
        store, sides, base.resolve("work"), cameraColour = { _, _ -> CameraColour.TYPICAL },
        reviewFrames = review, renderFrames = 8, previewEdge = 96,
    )

    private fun done(outcome: WhiteBalanceOutcome) = (outcome as? WhiteBalanceOutcome.Done ?: fail("expected a result, got $outcome")).sequences

    private fun snapshot(): Map<String, String> = Files.walk(root).use { s ->
        s.toList().associate { root.relativize(it).joinToString("/") to "${Files.size(it)}/${Files.getLastModifiedTime(it).toMillis()}" }
    }

    @Test fun `frames are those where both engines have temperature and tint`() {
        addSequence("seq-12mp-01", 1)
        val seq = store.list(deep = false).usable.single()
        val points = WhiteBalanceCheck.pointsOf(seq, sides)
        assertEquals(listOf(1, 4, 12), points.map { it.frame })
        assertEquals(WhiteBalanceSetting(4500.0, 10.0), points[1].owner.getValue("adobe"))
        assertEquals(WhiteBalanceSetting(3750.0, 10.0), points[1].owner.getValue("rawtherapee"))
    }

    @Test fun `the render frames are spread over the range of temperatures`() {
        val s = side(adobe)
        val points = (1..30).map { WhiteBalancePoint(it, mapOf("adobe" to WhiteBalanceSetting(2000.0 + it * 200.0, 0.0))) }
        val picked = WhiteBalanceCheck.spread(points.shuffled(java.util.Random(3)), 8, s)
        assertEquals(8, picked.size)
        assertEquals(8, picked.map { it.frame }.distinct().size)
        // Coolest (highest kelvin is lowest mired) first, warmest last, both ends included.
        assertEquals(30, picked.first().frame)
        assertEquals(1, picked.last().frame)
        val mired = picked.map { 1e6 / it.owner.getValue("adobe").temperature }
        assertEquals(mired.sorted(), mired)
        assertEquals(points.take(3), WhiteBalanceCheck.spread(points.take(3), 8, s).sortedBy { it.frame })
    }

    @Test fun `the settings error of the converted settings and of today's rule`() {
        addSequence("seq-12mp-01", 1)
        val d = done(check().run()).single().directions.first { it.from == "adobe" }
        assertEquals("rawtherapee", d.to)
        assertEquals(3, d.counted.size)
        for (row in d.counted) {
            assertEquals(0.0, row.convertedError.worst, 1e-9, "converted, frame ${row.frame}")
            // Copying the number puts the light 1.2 times too warm in RawTherapee, and the tint falls back to 0 instead of 10.
            assertEquals(-0.5 * ln(1.2) / ln(2.0), row.copiedError.r, 1e-9)
            assertEquals(0.5 * ln(1.2) / ln(2.0) - 0.1 / ln(2.0), row.copiedError.b, 1e-9)
            assertEquals(WhiteBalanceSetting(row.owner.temperature, 10.0).temperature, row.converted.temperature, 1e-6)
            assertEquals(0.0, row.copied.tint)
        }
        val stats = StopStats(d.counted.map { it.copiedError })
        assertEquals(0.5 * ln(1.2) / ln(2.0), stats.medianR, 1e-9)
        assertEquals(0.0, StopStats(d.counted.map { it.convertedError }).maxWorst, 1e-9)
        // And the other way: the rule copies RawTherapee's number into Adobe.
        val back = done(check().run()).single().directions.first { it.from == "rawtherapee" }
        for (row in back.counted) {
            assertEquals(0.0, row.convertedError.worst, 1e-9)
            assertEquals(0.5 * ln(1.2) / ln(2.0), row.copiedError.r, 1e-9)
        }
    }

    @Test fun `frames to review are listed apart and kept out of the medians and the render`() {
        addSequence("seq-12mp-01", 1)
        val result = done(check(review = mapOf("seq-12mp-01" to mapOf("rawtherapee" to setOf(4)))).run()).single()
        for (d in result.directions) {
            assertEquals(listOf(4), d.review.map { it.frame })
            assertEquals(listOf(1, 12), d.counted.map { it.frame })
            assertEquals(3, d.settings.size)
            assertEquals(setOf(1, 12), d.render!!.rows.map { it.frame }.toSet())
        }
        // The default list is the one from the first measurement.
        assertEquals(setOf(1541, 1555, 1569), WhiteBalanceCheck.TO_REVIEW.getValue("seq-12mp-01").getValue("rawtherapee"))
    }

    @Test fun `the render part compares each engine with the source engine's preview, from copies of the frames`() {
        addSequence("seq-12mp-01", 1)
        val before = snapshot()
        val d = done(check().run()).single().directions.first { it.from == "adobe" }
        val render = d.render!!
        assertEquals(3, render.rows.size)
        for (row in render.rows) {
            // The number copied is the source's own kelvin, which the fake renders as the same picture as the reference.
            assertEquals(0.0, row.copied!!.ab, 1e-9)
            assertEquals(0.0, row.copied!!.worst, 1e-9)
            // Converted and hand-set are the same kelvin here, so the same picture, and not the reference's.
            assertEquals(row.handSet!!.ab, row.converted!!.ab, 1e-9)
            assertTrue(row.converted!!.ab > 0.0, "frame ${row.frame}")
        }
        assertEquals(before, snapshot(), "the corpus is unchanged")
        for (j in adobeJobs + rtJobs) assertFalse(j.source.startsWith(root), "an engine was given a corpus file: ${j.source}")
    }

    @Test fun `the green sweep renders every factor on the converted tint`() {
        addSequence("seq-12mp-01", 1)
        val d = done(check().run()).single().directions.first { it.to == "rawtherapee" }
        val sweep = d.render!!.sweep
        assertEquals(WhiteBalanceCheck.GREEN_FACTORS, sweep.map { it.factor })
        for (row in sweep) {
            assertEquals(0, row.failed)
            assertEquals(3, row.looks.size)
        }
        // The fake ignores tint, so every factor gives the converted picture; the settings carry the factor.
        val tints = rtJobs.mapNotNull { (it.settings["tint"] as? SettingValue.Numeric)?.value }
        for (f in WhiteBalanceCheck.GREEN_FACTORS) assertTrue(tints.any { abs(it - 10.0 * f) < 1e-9 }, "no job with tint x $f")
        val medians = sweep.map { LookStats(it.looks).medianAb }
        assertTrue(medians.all { abs(it - medians[0]) < 1e-9 })
        // The other direction has no sweep: Green is RawTherapee's.
        assertTrue(done(check().run()).single().directions.first { it.to == "adobe" }.render!!.sweep.isEmpty())
    }

    @Test fun `no corpus and no usable sequence is skipped, not passed`() {
        val none = check().run()
        assertTrue(none is WhiteBalanceOutcome.Skipped, "$none")
        addSequence("seq-12mp-01", 1, engines = listOf("adobe"))
        val one = check().run()
        assertTrue(one is WhiteBalanceOutcome.Skipped && "both engines" in one.reason, "$one")
        assertTrue(WhiteBalanceReport.render(one, listOf("env")).contains("SKIPPED"))
    }

    @Test fun `sequences without a common frame are skipped`() {
        val src = Files.createDirectories(base.resolve("src-x"))
        val files = (1..12).map { i -> src.resolve("IMG_%04d.ARW".format(i)).also { it.writeBytes(ByteArray(300) { b -> (90 + i * 5 + b).toByte() }) } }
        store.add(files, "seq-12mp-02", 32, 24, listOf(
            EngineSettings(EngineRef("adobe", "1.0"), keyframes = layer(mapOf(1 to 4000.0, 12 to 5000.0), mapOf(1 to 0.0, 12 to 0.0))),
            EngineSettings(EngineRef("rawtherapee", "1.0"), keyframes = layer(mapOf(1 to 4000.0, 12 to 5000.0), mapOf(2 to 0.0, 11 to 0.0))),
        ))
        val outcome = check().run()
        assertTrue(outcome is WhiteBalanceOutcome.Skipped && "temperature and a tint" in outcome.reason, "$outcome")
    }

    @Test fun `an engine that is not installed skips only its render part`() {
        addSequence("seq-12mp-01", 1)
        val result = done(check(sides = listOf(side(adobe), side(rt, installed = false))).run()).single()
        for (d in result.directions) {
            assertEquals(3, d.settings.size)
            assertNotNull(d.renderSkipped)
            assertEquals(null, d.render)
        }
        assertTrue(rtJobs.isEmpty() && adobeJobs.isEmpty())
    }

    @Test fun `the report names sequences and frames only`() {
        addSequence("seq-12mp-01", 1)
        val text = WhiteBalanceReport.render(check(review = mapOf("seq-12mp-01" to mapOf("rawtherapee" to setOf(4)))).run(), listOf("[TESTED] env"))
        assertTrue("## seq-12mp-01" in text && "Green sweep" in text && "To review, kept out of the medians" in text && "| 4 |" in text, text)
        assertFalse(base.toString() in text)
        assertFalse("IMG_" in text)
        assertTrue("1.087" in text && "1.130" in text)
    }

    @Test fun `the comparison of two pictures`() {
        val grey = Grid(FloatArray(Grid.CELLS * 3) { 0.3f })
        val warm = Grid(FloatArray(Grid.CELLS * 3) { if (it % 3 == 0) 0.3f * 1.19f else 0.3f })
        val same = WhiteBalanceCheck.compare(grey, grey)!!
        assertEquals(0.0, same.ab, 1e-9)
        assertEquals(0.0, same.worst, 1e-9)
        val look = WhiteBalanceCheck.compare(grey, warm)!!
        assertEquals(ln(1.19) / ln(2.0), look.rg, 1e-6)
        assertEquals(0.0, look.bg, 1e-9)
        assertTrue(look.ab > 1.0 && sqrt(look.ab) > 0.0)
        // Pictures with nothing usable (all clipped) cannot be compared.
        assertEquals(null, WhiteBalanceCheck.compare(grey, Grid(FloatArray(Grid.CELLS * 3) { 1.0f })))
        assertEquals(2.5, median(listOf(1.0, 2.0, 3.0, 4.0)))
    }
}
