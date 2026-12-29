package io.github.brianm998.keylapse.engine

/** The file format of a final frame, as an engine writes it directly from the raw. */
enum class PhotoFormat(val bitsPerSample: Int, val imageFormat: ImageFormat, val extension: String) {
    TIFF16(16, ImageFormat.TIFF, "tif"),
    TIFF8(8, ImageFormat.TIFF, "tif"),
    JPEG(8, ImageFormat.JPEG, "jpg"),
}
