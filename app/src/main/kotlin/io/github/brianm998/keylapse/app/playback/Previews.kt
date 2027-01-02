package io.github.brianm998.keylapse.app.playback

import io.github.brianm998.keylapse.core.*
import io.github.brianm998.keylapse.engine.*
import io.github.brianm998.keylapse.project.Project
import io.github.brianm998.keylapse.verify.EngineKind
import java.nio.file.Path

internal class PreviewJobs(private val project: Project, controls: List<ControlSpec>) {
    private val specs = controls.associateBy { it.cliName }
    private val keys = controls.map { ControlKey(it.cliName, it.interpolation, SettingValue.Numeric(it.default)) }
    private val ranges = specs.mapValues { (_, c) -> c.min..c.max }
    private val base = SettingsLayers(project.base)
    private val edits = SettingsLayers(project.base, project.keyframes, deflicker = project.deflicker)
    private val uncorrected = SettingsLayers(project.base, project.keyframes, deflicker = DeflickerLayer())

    /** [before]: the base layer alone. [deflicker] false: base and keyframes with an empty deflicker layer; every other setting is the same. */
    fun job(frame: Int, before: Boolean = false, deflicker: Boolean = true): FrameJob {
        val values = resolveFrame(if (before) base else if (deflicker) edits else uncorrected, frame, keys, ranges).values
        val source = Path.of(project.sourceFolder).resolve(project.frames[frame - 1].name)
        return FrameJob(source, frame, values.mapKeys { specs.getValue(it.key).key })
    }
}

internal val Project.edge get() = maxOf(preview.width, preview.height)

/** What the Frame view needs: the current frame, the compare reference (negative: the "Before" of that frame) and the read-ahead. */
internal data class Viewport(val current: Int, val reference: Int?, val ahead: List<Int>, val versus: String? = null)

/** The engine's name as the playback bar and the picture marks show it. */
internal fun engineLabel(id: String): String = when (EngineKind.parse(id)) {
    EngineKind.ADOBE -> "Adobe"
    EngineKind.RAWTHERAPEE -> "RawTherapee"
    null -> id
}

/** Pictures of different engines share one image ring, in slots this far apart. */
private const val ENGINE_SLOT = 4_000_000

/**
 * Pictures made without the deflicker correction sit in the image ring beside the corrected ones, in slots this far
 * away. Below the boost distance (a million) and above any frame number.
 */
private const val PLAIN_SLOT = 500_000

internal fun plainSlot(slot: Int) = if (slot > 0) slot + PLAIN_SLOT else slot - PLAIN_SLOT

/** The label on a picture shown without the deflicker correction. */
internal const val WITHOUT_DEFLICKER_LABEL = "Without deflicker"

/** The ring slot of [slot] (frame or boosted slot) for the engine with ring index [index]; index 0 leaves it unchanged. */
internal fun engineSlot(index: Int, slot: Int) = slot + index * ENGINE_SLOT

/** Whether ring slot [slot], of any engine, holds a boosted picture. Frames stay well below a million. */
internal fun isBoostSlot(slot: Int): Boolean = kotlin.math.abs(Math.floorMod(slot + ENGINE_SLOT / 2, ENGINE_SLOT) - ENGINE_SLOT / 2) >= BOOST_SLOT_DISTANCE
