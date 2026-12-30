package io.github.brianm998.keylapse.corpus.run

import io.github.brianm998.keylapse.core.deflicker.FlickerAccumulator
import io.github.brianm998.keylapse.core.deflicker.FlickerBaseline
import io.github.brianm998.keylapse.core.deflicker.judgeFlicker
import kotlin.test.Test
import kotlin.test.assertTrue

class FlickerReportTest {
    @Test fun reportNamesWorstFramesWithValues() {
        val acc = FlickerAccumulator()
        repeat(40) { i -> acc.addMeasured(DoubleArray(17) { -1.0 + (if (i == 20) 0.5 else 0.0) }) }
        val m = acc.measure()
        val text = FlickerReport.text(m, judgeFlicker(m, FlickerBaseline(0.02, 0.05)))
        assertTrue(text.contains("FAIL"))
        assertTrue(text.contains("frame 20: +"), text)
    }
}
