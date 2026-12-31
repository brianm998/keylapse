package io.github.brianm998.keylapse.app.playback

import io.github.brianm998.keylapse.app.state.keyframeFrames
import io.github.brianm998.keylapse.engine.FrameJob
import io.github.brianm998.keylapse.engine.boosted
import io.github.brianm998.keylapse.core.SettingValue
import io.github.brianm998.keylapse.project.Project

/** The label on a boosted picture. */
internal const val BOOST_LABEL = "Boost"

/** The label while Boost is on but playback shows the normal pictures. */
internal const val BOOST_PAUSED_LABEL = "Boost paused"

/**
 * The only frames Boost renders: the current frame, the visible ones (the compare reference, the filmstrip
 * and the grid) and every keyframe. The rest of the sequence is never rendered boosted.
 */
internal fun boostFrames(project: Project, current: Int?, visible: Set<Int>): Set<Int> =
    (keyframeFrames(project.keyframes) + listOfNotNull(current) + visible).filter { it in 1..project.frames.size }.toSet()

/** Boosted copies of the jobs for [frames]. The input jobs are not changed: export and deflicker keep theirs. */
internal fun boostJobs(jobs: List<FrameJob>, frames: Set<Int>, values: Map<String, SettingValue>): List<FrameJob> =
    jobs.filter { it.index in frames }.map { it.boosted(values) }

/** Boosted pictures sit in the image ring beside the normal ones, in slots this far away. */
private const val BOOST_SLOT = 1_000_000
internal const val BOOST_SLOT_DISTANCE = BOOST_SLOT

internal fun boostSlot(slot: Int) = if (slot > 0) slot + BOOST_SLOT else slot - BOOST_SLOT
