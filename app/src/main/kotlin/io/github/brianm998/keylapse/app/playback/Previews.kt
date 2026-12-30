package io.github.brianm998.keylapse.app.playback

import io.github.brianm998.keylapse.core.*
import io.github.brianm998.keylapse.engine.*
import io.github.brianm998.keylapse.project.Project
import java.nio.file.Path

internal class PreviewJobs(private val project: Project, controls: List<ControlSpec>) {
    private val specs = controls.associateBy { it.cliName }
    private val keys = controls.map { ControlKey(it.cliName, it.interpolation, SettingValue.Numeric(it.default)) }
    private val ranges = specs.mapValues { (_, c) -> c.min..c.max }
    private val base = SettingsLayers(project.base)
    private val edits = SettingsLayers(project.base, project.keyframes, deflicker = project.deflicker)

    fun job(frame: Int, before: Boolean = false): FrameJob {
        val values = resolveFrame(if (before) base else edits, frame, keys, ranges).values
        val source = Path.of(project.sourceFolder).resolve(project.frames[frame - 1].name)
        return FrameJob(source, frame, values.mapKeys { specs.getValue(it.key).key })
    }
}

internal val Project.edge get() = maxOf(preview.width, preview.height)

/** What the Frame view needs: the current frame, the compare reference (negative: the "Before" of that frame) and the read-ahead. */
internal data class Viewport(val current: Int, val reference: Int?, val ahead: List<Int>)
