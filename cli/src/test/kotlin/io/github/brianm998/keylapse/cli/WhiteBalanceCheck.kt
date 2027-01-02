package io.github.brianm998.keylapse.cli

import io.github.brianm998.keylapse.core.SettingValue
import io.github.brianm998.keylapse.core.whitebalance.CameraColour
import io.github.brianm998.keylapse.core.whitebalance.CameraNeutral
import io.github.brianm998.keylapse.core.whitebalance.WhiteBalanceSetting
import io.github.brianm998.keylapse.corpus.CorpusSequence
import io.github.brianm998.keylapse.corpus.CorpusStore
import io.github.brianm998.keylapse.engine.ControlSpec
import io.github.brianm998.keylapse.engine.FrameJob
import io.github.brianm998.keylapse.engine.FrameResult
import io.github.brianm998.keylapse.engine.GainFitter
import io.github.brianm998.keylapse.engine.RawEngine
import io.github.brianm998.keylapse.engine.SharedControl
import io.github.brianm998.keylapse.engine.WhiteBalanceScale
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.math.abs
import kotlin.math.cbrt
import kotlin.math.ln
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** One engine of the check: its id, the engine that renders, the version whose controls are used, and whether it can render here. */
class WhiteBalanceSide(val id: String, val engine: RawEngine, val version: String, val installed: Boolean = true) {
    val scale: WhiteBalanceScale = requireNotNull(engine.whiteBalanceScale()) { "$id has no white balance model" }
    val temperature: ControlSpec = engine.controls(version).firstOrNull { it.shared == SharedControl.TEMPERATURE }
        ?: throw IllegalArgumentException("$id ($version) has no temperature control")
    val tint: ControlSpec = engine.controls(version).firstOrNull { it.shared == SharedControl.TINT }
        ?: throw IllegalArgumentException("$id ($version) has no tint control")

    fun clampTemperature(t: Double) = t.coerceIn(temperature.min, temperature.max)
    fun clampTint(t: Double) = t.coerceIn(tint.min, tint.max)

    fun settings(s: WhiteBalanceSetting): Map<String, SettingValue> =
        mapOf(temperature.key to SettingValue.Numeric(s.temperature), tint.key to SettingValue.Numeric(s.tint))
}

/** A frame where both engines have a temperature and a tint keyframe, and what the owner set in each engine there. */
data class WhiteBalancePoint(val frame: Int, val owner: Map<String, WhiteBalanceSetting>)

/** Error of one neutral against another in stops, for raw R/G and B/G. */
data class StopError(val r: Double, val b: Double) {
    val worst: Double get() = maxOf(abs(r), abs(b))

    companion object {
        fun between(actual: CameraNeutral, wanted: CameraNeutral) = StopError(log2(actual.r / wanted.r), log2(actual.b / wanted.b))
        fun log2(x: Double) = ln(x) / ln(2.0)
    }
}

/** The settings part for one frame and one direction. */
class SettingsRow(
    val frame: Int,
    val owner: WhiteBalanceSetting,
    val converted: WhiteBalanceSetting,
    val copied: WhiteBalanceSetting,
    val convertedError: StopError,
    val copiedError: StopError,
    /** True when the owner's setting in the target engine was still marked "to review"; such rows stay out of the medians. */
    val review: Boolean,
)

/** What one picture looks like against the reference: mean Lab a/b distance, and R/G and B/G error in stops (signed, picture minus reference). */
data class Look(val ab: Double, val rg: Double, val bg: Double) {
    val worst: Double get() = maxOf(abs(rg), abs(bg))
}

/** Sums of [Look]s over frames. Empty when no picture could be compared. */
class LookStats(val looks: List<Look>) {
    val count: Int get() = looks.size
    val meanAb: Double get() = looks.map { it.ab }.average()
    val medianAb: Double get() = median(looks.map { it.ab })
    val maxAb: Double get() = looks.maxOf { it.ab }
    val medianRg: Double get() = median(looks.map { it.rg })
    val medianBg: Double get() = median(looks.map { it.bg })
    val medianWorst: Double get() = median(looks.map { it.worst })
    val maxWorst: Double get() = looks.maxOf { it.worst }
}

/** Sums of [StopError]s over frames. */
class StopStats(val errors: List<StopError>) {
    val count: Int get() = errors.size
    val medianR: Double get() = median(errors.map { abs(it.r) })
    val medianB: Double get() = median(errors.map { abs(it.b) })
    val medianWorst: Double get() = median(errors.map { it.worst })
    val maxWorst: Double get() = errors.maxOf { it.worst }
}

fun median(xs: List<Double>): Double {
    require(xs.isNotEmpty()) { "no values" }
    val s = xs.sorted()
    return if (s.size % 2 == 1) s[s.size / 2] else (s[s.size / 2 - 1] + s[s.size / 2]) / 2
}

/** One frame of the render part: the three looks. */
class RenderRow(val frame: Int, val copied: Look?, val handSet: Look?, val converted: Look?)

/** One Green factor of the sweep: a look for each frame (null where a picture could not be made). */
class SweepRow(val factor: Double, val looks: List<Look>, val failed: Int)

class RenderPart(val rows: List<RenderRow>, val sweep: List<SweepRow>)

class DirectionResult(
    val from: String,
    val to: String,
    val settings: List<SettingsRow>,
    /** Why there is no render part, or null. */
    val renderSkipped: String?,
    val render: RenderPart?,
) {
    val counted: List<SettingsRow> get() = settings.filter { !it.review }
    val review: List<SettingsRow> get() = settings.filter { it.review }
}

class SequenceResult(val label: String, val frames: Int, val typicalCamera: Boolean, val directions: List<DirectionResult>)

sealed interface WhiteBalanceOutcome {
    /** Nothing was measured; it is not a pass. */
    data class Skipped(val reason: String) : WhiteBalanceOutcome
    data class Done(val sequences: List<SequenceResult>) : WhiteBalanceOutcome
}

/**
 * The repeatable check of the white balance conversion against the local corpus. For every sequence that has keyframes for both engines,
 * at the frames where both have a temperature and a tint (frames the owner had not yet reviewed stay out of the medians): the error in
 * stops of the converted settings and of today's rule against the owner's; previews through the engines for a spread of frames; and
 * the Green sweep. The corpus is only read: raws are copied to [scratch] before an engine sees them.
 */
@OptIn(ExperimentalPathApi::class)
class WhiteBalanceCheck(
    private val store: CorpusStore,
    private val sides: List<WhiteBalanceSide>,
    private val scratch: Path,
    /** The camera's colour for a sequence, or null when it cannot be read (the typical camera is then used and marked). */
    private val cameraColour: (CorpusSequence, List<Path>) -> CameraColour?,
    private val reviewFrames: Map<String, Map<String, Set<Int>>> = TO_REVIEW,
    private val renderFrames: Int = RENDER_FRAMES,
    private val factors: List<Double> = GREEN_FACTORS,
    private val sweepEngine: String = "rawtherapee",
    private val previewEdge: Int = PREVIEW_EDGE,
    private val log: (String) -> Unit = {},
) {
    init { require(sides.size == 2) { "the check compares two engines" } }

    fun run(): WhiteBalanceOutcome {
        val listing = store.list(deep = false)
        if (listing.usable.isEmpty()) return WhiteBalanceOutcome.Skipped("there is no corpus, or it holds no usable sequence")
        val ids = sides.map { it.id }
        val candidates = listing.usable.filter { seq -> ids.all { id -> seq.engines.any { it.engine.id == id } } }
        if (candidates.isEmpty()) return WhiteBalanceOutcome.Skipped("no sequence has keyframes for both engines")
        val chosen = candidates.map { it to points(it) }.filter { it.second.isNotEmpty() }
        if (chosen.isEmpty()) return WhiteBalanceOutcome.Skipped("no frame has a temperature and a tint keyframe in both engines")
        Files.createDirectories(scratch)
        val results = try {
            chosen.sortedBy { it.first.label }.map { (seq, pts) -> sequence(seq, pts) }
        } finally {
            runCatching { scratch.resolve("copies").deleteRecursively() }
        }
        return WhiteBalanceOutcome.Done(results)
    }

    /** The frames where both engines have temperature and tint keyframes, in frame order. */
    fun points(seq: CorpusSequence): List<WhiteBalancePoint> = pointsOf(seq, sides)

    private fun sequence(seq: CorpusSequence, pts: List<WhiteBalancePoint>): SequenceResult {
        val files = store.frameFiles(seq)
        val read = cameraColour(seq, pts.map { files[it.frame - 1] })
        val camera = read ?: CameraColour.TYPICAL
        log("${seq.label}: ${pts.size} frames with both engines' temperature and tint${if (read == null) ", typical camera" else ""}")
        val directions = listOf(sides[0] to sides[1], sides[1] to sides[0]).map { (from, to) -> direction(seq, files, pts, from, to, camera) }
        return SequenceResult(seq.label, seq.frames.size, read == null, directions)
    }

    private fun isReview(label: String, engine: String, frame: Int) = frame in reviewFrames[label]?.get(engine).orEmpty()

    private fun direction(seq: CorpusSequence, files: List<Path>, pts: List<WhiteBalancePoint>, from: WhiteBalanceSide, to: WhiteBalanceSide, camera: CameraColour): DirectionResult {
        val rows = pts.map { p ->
            val owner = p.owner.getValue(to.id)
            val converted = convert(from, to, p.owner.getValue(from.id), camera)
            val copied = copy(from, to, p.owner.getValue(from.id))
            val wanted = to.scale.toNeutral(owner.temperature, owner.tint, camera)
            SettingsRow(
                p.frame, owner, converted, copied,
                StopError.between(to.scale.toNeutral(converted.temperature, converted.tint, camera), wanted),
                StopError.between(to.scale.toNeutral(copied.temperature, copied.tint, camera), wanted),
                review = isReview(seq.label, from.id, p.frame) || isReview(seq.label, to.id, p.frame),
            )
        }
        val usable = pts.filter { p -> !isReview(seq.label, from.id, p.frame) && !isReview(seq.label, to.id, p.frame) }
        val skipped = when {
            !from.installed -> "${from.id} is not installed here"
            !to.installed -> "${to.id} is not installed here"
            usable.isEmpty() -> "every frame is still to review"
            else -> null
        }
        val render = if (skipped != null) null else renderPart(seq, files, spread(usable, renderFrames, from), from, to, camera)
        return DirectionResult(from.id, to.id, rows, skipped, render)
    }

    /** Today's rule: the temperature number copied (inside the target's range) and the tint at its default. */
    fun copy(from: WhiteBalanceSide, to: WhiteBalanceSide, s: WhiteBalanceSetting) = WhiteBalanceSetting(to.clampTemperature(s.temperature), to.tint.default)

    fun convert(from: WhiteBalanceSide, to: WhiteBalanceSide, s: WhiteBalanceSetting, camera: CameraColour): WhiteBalanceSetting =
        to.scale.fromNeutral(from.scale.toNeutral(s.temperature, s.tint, camera), camera)

    private fun renderPart(seq: CorpusSequence, files: List<Path>, frames: List<WhiteBalancePoint>, from: WhiteBalanceSide, to: WhiteBalanceSide, camera: CameraColour): RenderPart {
        val sweep = to.id == sweepEngine
        val factors = if (sweep) factors else emptyList()
        val copies = frames.map { copyOf(seq, files[it.frame - 1]) }
        // Index: position * STRIDE + variant. Variants 0 copied, 1 hand-set, 2 converted, 3.. one per factor.
        val referenceJobs = frames.mapIndexed { i, p -> FrameJob(copies[i], i, from.settings(p.owner.getValue(from.id))) }
        val targetJobs = ArrayList<FrameJob>()
        for ((i, p) in frames.withIndex()) {
            val src = p.owner.getValue(from.id)
            val converted = convert(from, to, src, camera)
            fun job(variant: Int, s: WhiteBalanceSetting) = FrameJob(copies[i], i * STRIDE + variant, to.settings(s))
            targetJobs += job(0, copy(from, to, src))
            targetJobs += job(1, p.owner.getValue(to.id))
            targetJobs += job(2, converted)
            for ((k, f) in factors.withIndex()) targetJobs += job(3 + k, converted.copy(tint = to.clampTint(converted.tint * f)))
        }
        val reference = grids(from.engine, referenceJobs)
        val target = grids(to.engine, targetJobs)
        fun look(i: Int, variant: Int): Look? {
            val r = reference[i] ?: return null
            val t = target[i * STRIDE + variant] ?: return null
            return compare(r, t)
        }
        val rows = frames.indices.map { i -> RenderRow(frames[i].frame, look(i, 0), look(i, 1), look(i, 2)) }
        val sweepRows = factors.mapIndexed { k, f ->
            val looks = frames.indices.map { look(it, 3 + k) }
            SweepRow(f, looks.filterNotNull(), looks.count { it == null })
        }
        return RenderPart(rows, sweepRows)
    }

    private val copied = HashMap<Path, Path>()

    /** A copy of a corpus frame in the scratch folder; the engines never see the corpus file. */
    private fun copyOf(seq: CorpusSequence, file: Path): Path = copied.getOrPut(file) {
        val dir = Files.createDirectories(scratch.resolve("copies"))
        val target = dir.resolve("frame-${copied.size}.${file.fileName.toString().substringAfterLast('.', "raw")}")
        Files.copy(file, target)
        target
    }

    /** Renders previews one job at a time in one batch and reads each picture at once (an engine may reuse file names between calls). */
    private fun grids(engine: RawEngine, jobs: List<FrameJob>): Map<Int, Grid?> {
        val out = HashMap<Int, Grid?>()
        val results = runBlocking { engine.renderPreviews(jobs, previewEdge).toList() }
        for (r in results) {
            out[r.index] = when (r) {
                is FrameResult.Ok -> Grid.read(r.file).also { runCatching { Files.deleteIfExists(r.file) } }
                is FrameResult.Failed -> { log("a preview failed: ${r.reason.take(120)}"); null }
            }
        }
        return out
    }

    companion object {
        const val RENDER_FRAMES = 8
        const val PREVIEW_EDGE = 1024
        private const val STRIDE = 100
        val GREEN_FACTORS = listOf(1.00, 1.02, 1.04, 1.06, 1.087, 1.13)

        /** Keyframes the owner had not yet reviewed when the corpus was made, by sequence label, engine and frame. */
        val TO_REVIEW: Map<String, Map<String, Set<Int>>> = mapOf("seq-12mp-01" to mapOf("rawtherapee" to setOf(1541, 1555, 1569)))

        fun pointsOf(seq: CorpusSequence, sides: List<WhiteBalanceSide>): List<WhiteBalancePoint> {
            fun series(side: WhiteBalanceSide, control: ControlSpec): Map<Int, Double>? {
                val settings = seq.engines.firstOrNull { it.engine.id == side.id } ?: return null
                // The corpus names a control by its command-line name (`temperature`, `tint`), not by the engine's own key.
                val k = settings.keyframes.byControl[control.cliName] ?: settings.keyframes.byControl[control.key] ?: return null
                return k.frames.mapNotNull { f -> (f.value as? SettingValue.Numeric)?.let { f.frame to it.value } }.toMap()
            }
            val all = sides.map { s -> s.id to (series(s, s.temperature) to series(s, s.tint)) }
            if (all.any { it.second.first == null || it.second.second == null }) return emptyList()
            var common: Set<Int>? = null
            for ((_, pair) in all) for (m in listOf(pair.first!!, pair.second!!)) common = common?.intersect(m.keys) ?: m.keys
            return common.orEmpty().sorted().map { f ->
                WhiteBalancePoint(f, all.associate { (id, pair) -> id to WhiteBalanceSetting(pair.first!!.getValue(f), pair.second!!.getValue(f)) })
            }
        }

        /** Up to [count] points spread evenly over the source engine's range of temperatures (by mired), coolest to warmest. */
        fun spread(points: List<WhiteBalancePoint>, count: Int, from: WhiteBalanceSide): List<WhiteBalancePoint> {
            if (points.size <= count) return points.sortedBy { 1e6 / it.owner.getValue(from.id).temperature }
            val sorted = points.sortedBy { 1e6 / it.owner.getValue(from.id).temperature }
            if (count == 1) return listOf(sorted[sorted.size / 2])
            return (0 until count).map { sorted[(it * (sorted.size - 1).toDouble() / (count - 1)).roundToInt()] }.distinct()
        }

        /** Compares two pictures: null when too few cells are neither clipped nor near black in both. */
        fun compare(reference: Grid, picture: Grid): Look? {
            val ref = DoubleArray(3)
            val pic = DoubleArray(3)
            var labSum = 0.0
            var cells = 0
            for (i in 0 until Grid.CELLS) {
                var ok = true
                for (c in 0..2) {
                    val a = reference.rgb[i * 3 + c]
                    val b = picture.rgb[i * 3 + c]
                    if (a <= GainFitter.NEAR_BLACK || b <= GainFitter.NEAR_BLACK || a >= GainFitter.CLIPPED || b >= GainFitter.CLIPPED) ok = false
                }
                if (!ok) continue
                for (c in 0..2) { ref[c] += reference.rgb[i * 3 + c].toDouble(); pic[c] += picture.rgb[i * 3 + c].toDouble() }
                val (_, a1, b1) = lab(reference.rgb, i)
                val (_, a2, b2) = lab(picture.rgb, i)
                labSum += sqrt((a1 - a2) * (a1 - a2) + (b1 - b2) * (b1 - b2))
                cells++
            }
            if (cells < MIN_CELLS) return null
            return Look(
                labSum / cells,
                StopError.log2((pic[0] / pic[1]) / (ref[0] / ref[1])),
                StopError.log2((pic[2] / pic[1]) / (ref[2] / ref[1])),
            )
        }

        const val MIN_CELLS = 16

        private fun lab(rgb: FloatArray, i: Int): Triple<Double, Double, Double> {
            val r = rgb[i * 3].toDouble(); val g = rgb[i * 3 + 1].toDouble(); val b = rgb[i * 3 + 2].toDouble()
            val x = (0.4124564 * r + 0.3575761 * g + 0.1804375 * b) / 0.95047
            val y = 0.2126729 * r + 0.7151522 * g + 0.0721750 * b
            val z = (0.0193339 * r + 0.1191920 * g + 0.9503041 * b) / 1.08883
            fun f(t: Double) = if (t > 216.0 / 24389) cbrt(t) else (24389.0 / 27 * t + 16) / 116
            val fx = f(x); val fy = f(y); val fz = f(z)
            return Triple(116 * fy - 16, 500 * (fx - fy), 200 * (fy - fz))
        }
    }
}

/** A picture reduced to [SIDE] x [SIDE] cells of mean linear RGB (0..1), so pictures of different sizes can be compared cell by cell. */
class Grid(val rgb: FloatArray) {
    companion object {
        const val SIDE = 48
        const val CELLS = SIDE * SIDE

        /** Null when the file does not open as a picture. */
        fun read(file: Path): Grid? {
            val image = try { ImageIO.read(file.toFile()) } catch (e: java.io.IOException) { null } ?: return null
            val w = image.width
            val h = image.height
            if (w < SIDE || h < SIDE) return null
            val sum = DoubleArray(CELLS * 3)
            val count = IntArray(CELLS)
            val lut = DoubleArray(256) { GainFitter.srgbToLinear(it / 255.0) }
            val row = IntArray(w)
            for (y in 0 until h) {
                image.getRGB(0, y, w, 1, row, 0, w)
                val cy = y * SIDE / h
                for (x in 0 until w) {
                    val cell = cy * SIDE + x * SIDE / w
                    val p = row[x]
                    sum[cell * 3] += lut[(p shr 16) and 255]
                    sum[cell * 3 + 1] += lut[(p shr 8) and 255]
                    sum[cell * 3 + 2] += lut[p and 255]
                    count[cell]++
                }
            }
            return Grid(FloatArray(CELLS * 3) { (sum[it] / count[it / 3]).toFloat() })
        }
    }
}
