package io.github.brianm998.keylapse.video

import kotlin.math.roundToInt

data class VideoSize(val width: Int, val height: Int) {
    val pixels get() = width.toLong() * height
}

/** HEVC scales only once, from the native-size 4444 master. */
data class ExportSettings(val profile: VideoProfile = VideoProfile.PRORES_422_HQ, val width: Int? = null) {
    init {
        require(profile in VideoProfile.exports)
        require(width == null || (width > 0 && width % 2 == 0)) { "Output width must be positive and even" }
    }

    val hevc get() = profile == VideoProfile.HEVC

    val masterProfile get() = if (hevc) VideoProfile.PRORES_4444 else profile

    fun masterSize(w: Int, h: Int) = if (hevc) VideoSize(w, h) else outputSize(w, h)

    fun master(w: Int, h: Int, rate: FrameRate, frames: Int): ExpectedVideo =
        masterSize(w, h).let { ExpectedVideo(masterProfile, it.width, it.height, rate, frames) }

    fun output(w: Int, h: Int, rate: FrameRate, frames: Int): ExpectedVideo =
        outputSize(w, h).let { ExpectedVideo(profile, it.width, it.height, rate, frames) }

    fun outputSize(w: Int, h: Int): VideoSize {
        val target = width ?: if (profile == VideoProfile.PRORES_4444) w else w - w % 2
        val step = if (hevc) 2 else 1
        val height = Math.multiplyExact((h.toDouble() * target / w / step).roundToInt(), step)
        require(target > 0 && height > 0) { "Output dimensions are too small" }
        return VideoSize(target, height)
    }
}
