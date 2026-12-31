package io.github.brianm998.keylapse.verify

import io.github.brianm998.keylapse.engine.TiffInfo
import io.github.brianm998.keylapse.engine.TiffReader
import java.nio.file.Path

/**
 * Streams the samples of an 8-bit or 16-bit TIFF on the 0..65535 scale, for the checks that compare renders with
 * each other. 8-bit values are multiplied by 257, so 0 and 255 become 0 and 65535. Never use it in a bit-depth check.
 */
internal fun streamSamplesScaled(path: Path, consumer: (IntArray, Int) -> Unit): TiffInfo =
    if (TiffReader.readInfo(path).bitsPerSample != 8) TiffReader.streamSamples16(path, consumer = consumer)
    else TiffReader.streamSamples8(path) { buf, n ->
        for (i in 0 until n) buf[i] *= 257
        consumer(buf, n)
    }
