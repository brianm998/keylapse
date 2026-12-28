package io.github.brianm998.keylapse.app.live

import org.junit.jupiter.api.io.TempDir
import java.awt.image.BufferedImage
import java.nio.file.Path
import javax.imageio.ImageIO
import androidx.compose.ui.graphics.asSkiaBitmap
import kotlin.test.*

class LiveImagesTest {
    private fun jpeg(dir: Path): Path {
        val file = dir.resolve("p.jpg")
        val image = BufferedImage(16, 8, BufferedImage.TYPE_INT_RGB)
        for (y in 0 until 8) for (x in 0 until 16) image.setRGB(x, y, (200 shl 16) or ((x * 10) shl 8) or (60 + y * 5))
        check(ImageIO.write(image, "jpg", file.toFile()))
        return file
    }

    @Test
    fun zeroGainsKeepTheDecodedPicture(@TempDir dir: Path) {
        val source = LiveImages.decode(jpeg(dir))
        val same = CpuApproximation.apply(source, floatArrayOf(1f, 1f, 1f))
        // Compare channels, allowing the sRGB table's rounding of one level.
        for (i in source.pixels.indices) for (shift in intArrayOf(16, 8, 0)) {
            assertTrue(Math.abs(((source.pixels[i] shr shift) and 255) - ((same.pixels[i] shr shift) and 255)) <= 1)
        }
        // The image is red-dominated: red must be read from bits 16..23.
        assertTrue((source.pixels[0] shr 16 and 255) > 150 && (source.pixels[0] and 255) < 120)
    }

    @Test
    fun warmGainMovesRedUpAndBitmapKeepsChannelOrder(@TempDir dir: Path) {
        val source = LiveImages.decode(jpeg(dir))
        val warm = CpuApproximation.apply(source, floatArrayOf(0.5f, 1f, 1f))
        assertTrue((warm.pixels[0] shr 16 and 255) < (source.pixels[0] shr 16 and 255))
        val bright = CpuApproximation.apply(source, floatArrayOf(1.2f, 1f, 1f))
        assertTrue((bright.pixels[0] shr 16 and 255) >= (source.pixels[0] shr 16 and 255))
        
        val shown = LiveImages.bitmap(source)
        val back = LiveImages.read(shown.asSkiaBitmap(), 16, 8)
        assertContentEquals(source.pixels, back.pixels)
        
    }
}
