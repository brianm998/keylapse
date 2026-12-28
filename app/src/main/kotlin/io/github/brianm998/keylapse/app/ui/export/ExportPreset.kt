package io.github.brianm998.keylapse.app.ui.export

import io.github.brianm998.keylapse.video.ExportSettings
import io.github.brianm998.keylapse.video.FrameRate
import io.github.brianm998.keylapse.video.VideoProfile
import io.github.brianm998.keylapse.video.VideoSize

/**
 * What the video is for. The user picks a purpose; the codec follows from it and is only shown under "Technical details".
 *
 * Size estimates are bytes per pixel per frame. The two ProRes figures come from Apple's published data rates for
 * 1080p [DOCUMENTED]; the HEVC figure is a typical value for the CRF 16 setting used here [UNTESTED].
 */
enum class ExportPreset(
    val title: String,
    val purpose: String,
    val profile: VideoProfile,
    /** The widest picture this purpose needs; null keeps the photo's own size. */
    val maxWidth: Int?,
    private val bytesPerPixel: Double,
    val technical: String,
) {
    SHARING(
        "Sharing", "A small video to post or send. Plays almost anywhere.",
        VideoProfile.HEVC, 1920, 0.05,
        "HEVC (H.265), 10-bit 4:2:0, Rec. 709, made from a ProRes 4444 master",
    ),
    EDITING(
        "Editing", "A master to cut and grade in a video editor. Large, but easy to edit.",
        VideoProfile.PRORES_422_HQ, null, 0.45,
        "ProRes 422 HQ, 10-bit 4:2:2, Rec. 709",
    ),
    HIGHEST(
        "Highest quality", "Keeps every bit the photos have. The largest files.",
        VideoProfile.PRORES_4444, null, 0.70,
        "ProRes 4444, 12-bit 4:4:4, Rec. 709",
    ),
    ;

    /** The settings for photos of [nativeWidth], with the width the user chose: [width] when given, else this purpose's. */
    fun settings(nativeWidth: Int, width: WidthChoice): ExportSettings {
        val wanted = when (width) {
            WidthChoice.PresetDefault -> maxWidth
            WidthChoice.Original -> null
            is WidthChoice.Fixed -> width.pixels
        }
        // Never enlarge: a video wider than the photos only adds blur and size.
        val even = wanted?.takeIf { it < nativeWidth }?.let { it - it % 2 }?.takeIf { it > 0 }
        return ExportSettings(profile, even)
    }

    fun estimatedBytes(size: VideoSize, frames: Int): Long = (size.pixels * frames * bytesPerPixel).toLong()
}

sealed interface WidthChoice {
    data object PresetDefault : WidthChoice
    data object Original : WidthChoice
    data class Fixed(val pixels: Int) : WidthChoice {
        init {
            require(pixels >= 2) { "A video is at least 2 pixels wide" }
        }
    }
}

/** The frame rates offered by name. 24 000/1001 and 30 000/1001 are the broadcast rates, kept exact. */
val exportRates: List<Pair<String, FrameRate>> = listOf(
    "24" to FrameRate(24),
    "25" to FrameRate(25),
    "30" to FrameRate(30),
    "50" to FrameRate(50),
    "60" to FrameRate(60),
    "23.976" to FrameRate(24000, 1001),
    "29.97" to FrameRate(30000, 1001),
)

fun rateText(rate: FrameRate): String = exportRates.firstOrNull { it.second == rate }?.first ?: rate.text

/** "12.5 GB", "340 MB". Decimal units, as disks are sold. */
fun sizeText(bytes: Long): String = when {
    bytes >= 1_000_000_000L -> "%.1f GB".format(java.util.Locale.ROOT, bytes / 1e9)
    bytes >= 1_000_000L -> "%.0f MB".format(java.util.Locale.ROOT, bytes / 1e6)
    else -> "%.0f KB".format(java.util.Locale.ROOT, maxOf(bytes, 1000L) / 1e3)
}

/** "5.0 seconds", "2 min 5 s", "1 h 3 min". */
fun lengthText(seconds: Double): String {
    if (seconds < 60) return "%.1f seconds".format(java.util.Locale.ROOT, seconds)
    val whole = seconds.toLong()
    return when {
        whole >= 3600 -> "${whole / 3600} h ${whole % 3600 / 60} min"
        else -> "${whole / 60} min ${whole % 60} s"
    }
}

fun durationText(seconds: Long): String = when {
    seconds >= 3600 -> "${seconds / 3600} h ${seconds % 3600 / 60} min"
    seconds >= 60 -> "${seconds / 60} min ${seconds % 60} s"
    else -> "$seconds s"
}
