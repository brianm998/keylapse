package io.github.brianm998.keylapse.render

/** What an export keeps: the video (as before), the developed photos, or both. */
enum class SaveMode(val cliName: String) {
    VIDEO("video"),
    PHOTOS("photos"),
    BOTH("both"),
    ;

    val video: Boolean get() = this != PHOTOS
    val photos: Boolean get() = this != VIDEO

    companion object {
        fun parse(text: String): SaveMode? = entries.find { it.cliName == text.trim().lowercase() }
    }
}
