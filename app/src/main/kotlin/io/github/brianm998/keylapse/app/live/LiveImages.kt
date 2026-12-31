package io.github.brianm998.keylapse.app.live

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asComposeImageBitmap
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path

/** Moves pictures between files, [Argb] and the bitmaps Compose draws. For display only, never for finals. */
internal object LiveImages {
    /** Bytes B, G, R, A in memory are one little-endian int 0xAARRGGBB, whatever the platform's native colour type. */
    private fun info(width: Int, height: Int) = ImageInfo(width, height, ColorType.BGRA_8888, ColorAlphaType.PREMUL)

    /** Decodes a preview file. Call off the UI thread. */
    fun decode(file: Path): Argb = Image.makeFromEncoded(Files.readAllBytes(file)).use { image ->
        Bitmap.makeFromImage(image).use { bitmap -> read(bitmap, image.width, image.height) }
    }

    fun read(bitmap: Bitmap, width: Int, height: Int): Argb {
        val bytes = checkNotNull(bitmap.readPixels(info(width, height), width * 4)) { "Cannot read pixels" }
        val pixels = IntArray(width * height)
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asIntBuffer().get(pixels)
        return Argb(width, height, pixels)
    }

    private fun skiaBitmap(picture: Argb): Bitmap {
        val bytes = ByteArray(picture.pixels.size * 4)
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asIntBuffer().put(picture.pixels)
        val bitmap = Bitmap()
        check(bitmap.installPixels(info(picture.width, picture.height), bytes, picture.width * 4)) { "Cannot install pixels" }
        bitmap.setImmutable()
        return bitmap
    }

    fun bitmap(picture: Argb): ImageBitmap = skiaBitmap(picture).asComposeImageBitmap()

    /** The picture as a Skia image, for shaders. Made once per [Argb] (see [Argb.skia]); Skia keeps its texture while it lives. */
    fun skiaImage(picture: Argb): Image = skiaBitmap(picture).use { Image.makeFromBitmap(it) }
}
