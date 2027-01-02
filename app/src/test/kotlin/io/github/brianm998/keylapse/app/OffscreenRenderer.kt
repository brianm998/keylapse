package io.github.brianm998.keylapse.app

import androidx.compose.runtime.Composable
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.unit.Density
import androidx.compose.ui.ImageComposeScene
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

/** Renders composables to images without any window. Safe in headless mode. */
object OffscreenRenderer {
    class Result(val image: Image, val file: Path) {
        private val pixels by lazy { org.jetbrains.skia.Bitmap.makeFromImage(image) }

        /** ARGB colour of one pixel. */
        fun pixel(x: Int, y: Int): Int = pixels.getColor(x, y)
    }

    private val outputDir: Path = Paths.get(
        System.getProperty("keylapse.test.outputDir") ?: "build/test-renders",
    )

    @OptIn(ExperimentalComposeUiApi::class)
    fun render(name: String, width: Int = 400, height: Int = 300, scrolledToEnd: Boolean = false, content: @Composable () -> Unit): Result {
        val scene = ImageComposeScene(width, height, Density(1f), content = content)
        try {
            if (scrolledToEnd) {
                scene.render(0)
                val middle = Offset(width / 2f, height / 2f)
                scene.sendPointerEvent(PointerEventType.Move, middle)
                repeat(40) {
                    scene.sendPointerEvent(PointerEventType.Scroll, middle, scrollDelta = Offset(0f, 20f))
                    scene.render((it + 1) * 50_000_000L)
                }
            }
            val image = scene.render(if (scrolledToEnd) 4_000_000_000L else 0L)
            val bytes = image.encodeToData(EncodedImageFormat.PNG)?.bytes
                ?: error("PNG encoding failed for $name")
            Files.createDirectories(outputDir)
            val file = outputDir.resolve("$name.png")
            Files.write(file, bytes)
            return Result(image, file)
        } finally {
            scene.close()
        }
    }
}
