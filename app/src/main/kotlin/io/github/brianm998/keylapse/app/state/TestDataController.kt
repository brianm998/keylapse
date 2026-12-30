package io.github.brianm998.keylapse.app.state

import io.github.brianm998.keylapse.core.BaseLayer
import io.github.brianm998.keylapse.core.Curve
import io.github.brianm998.keylapse.core.Keyframe
import io.github.brianm998.keylapse.core.KeyframeLayer
import io.github.brianm998.keylapse.core.Keyframes
import io.github.brianm998.keylapse.core.valueAt
import io.github.brianm998.keylapse.project.FrameRecord
import io.github.brianm998.keylapse.project.Project
import io.github.brianm998.keylapse.project.RenderFingerprint
import io.github.brianm998.keylapse.project.RenderRecordStore

/** What File > Export Test Data… does now. */
sealed interface TestDataMenu {
    /** Debug behaviours is off: the item is not shown. */
    data object Hidden : TestDataMenu

    /** Shown but disabled; [reason] says why in plain words. */
    data class Disabled(val reason: String) : TestDataMenu

    data object Ready : TestDataMenu
}

/** One engine's part of the test data. [rendered] is true when its last render succeeded with every frame and nothing changed since. */
data class EngineTestData(
    val engineId: String,
    val version: String,
    val rendered: Boolean,
    val base: BaseLayer,
    val keyframes: KeyframeLayer,
)

/**
 * The open sequence and its settings as test data. [openEnds] lists the keyframe tracks (engine id and control id)
 * that could not get a keyframe at the first or last frame without changing a resolved value; they are left as they are.
 */
data class TestData(
    val sourceFolder: String,
    val frames: List<FrameRecord>,
    val engines: List<EngineTestData>,
    val openEnds: List<String>,
)

/**
 * The logic behind File > Export Test Data…. It only reads the open project and the render record; it changes
 * neither the project nor the undo history, and the copy it makes is not stored in the project.
 */
class TestDataController(
    private val session: Session,
    private val debugOn: () -> Boolean,
) {
    private val app = session.app

    private fun store(project: Project) = RenderRecordStore(session.renderRecordFile(project))

    /** Whether the menu item is shown and enabled now. */
    fun menu(): TestDataMenu {
        if (!debugOn()) return TestDataMenu.Hidden
        val project = app.sequence.value?.project ?: return TestDataMenu.Disabled("Open a sequence first.")
        val id = project.engine.id
        val entry = store(project).load()[id]
            ?: return TestDataMenu.Disabled("The sequence has not been rendered with $id yet. Export it first.")
        if (!entry.complete) return TestDataMenu.Disabled("The last render with $id did not make every frame. Export it again.")
        if (!entry.coversWholeSequence) {
            return TestDataMenu.Disabled(
                "The last render with $id covered only frames ${entry.first} to ${entry.last} of ${entry.frames}. Render the whole sequence.",
            )
        }
        if (entry.fingerprint != RenderFingerprint.of(project, id)) {
            return TestDataMenu.Disabled("The settings or the frames changed since the last render with $id. Export it again.")
        }
        return TestDataMenu.Ready
    }

    /** The test data for the open sequence, or null when [menu] is not [TestDataMenu.Ready]. */
    fun prepare(): TestData? {
        if (menu() != TestDataMenu.Ready) return null
        val project = app.sequence.value?.project ?: return null
        val renders = store(project).load()
        val open = ArrayList<String>()
        val engines = project.engines.filter { it.value.isSetUp }.keys.sorted().map { id ->
            val record = project.recordOf(id)
            val entry = renders[id]
            val rendered = entry != null && entry.complete && entry.coversWholeSequence &&
                entry.fingerprint == RenderFingerprint.of(project, id)
            val (layer, skipped) = withEnds(record.keyframes, project.frames.size)
            skipped.forEach { open += "$id/$it" }
            EngineTestData(id, project.engineRef(id).version, rendered, record.base, layer)
        }
        return TestData(project.sourceFolder, project.frames, engines, open)
    }

    internal companion object {
        /**
         * Adds a keyframe at frame 1 and at [frameCount] to every control that has keyframes but none there, with the
         * value in effect at that frame. A track where that would change any frame's value under any curve is left as it
         * is and named in the second part of the result (monotone cubic tangents can move when a point is added).
         */
        fun withEnds(layer: KeyframeLayer, frameCount: Int): Pair<KeyframeLayer, List<String>> {
            val skipped = ArrayList<String>()
            val tracks = layer.byControl.values.map { kf ->
                if (kf.frames.isEmpty() || frameCount < 1) return@map kf
                var current = kf
                for (end in listOf(1, frameCount).distinct()) {
                    if (current.frames.any { it.frame == end }) continue
                    val extended = Keyframes(current.control, current.frames + Keyframe(end, current.valueAt(end)))
                    if (sameEverywhere(current, extended, frameCount)) current = extended else skipped += kf.control.id
                }
                current
            }
            return KeyframeLayer(tracks) to skipped.distinct()
        }

        private fun sameEverywhere(a: Keyframes, b: Keyframes, frameCount: Int): Boolean =
            Curve.entries.all { curve -> (1..frameCount).all { a.valueAt(it, curve) == b.valueAt(it, curve) } }
    }
}
