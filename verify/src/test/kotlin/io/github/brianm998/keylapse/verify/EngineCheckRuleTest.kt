package io.github.brianm998.keylapse.verify

import io.github.brianm998.keylapse.engine.PhotoFormat
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals

class EngineCheckRuleTest {
    private fun record(bits: BitDepthVerdict, settings: SettingsVerdict) =
        VerificationRecord("e", "1", "m", Instant.EPOCH, bits, settings, "", "")

    @Test fun anEightBitChoiceNeedsOnlyTheSettingsCheck() {
        for (format in listOf(PhotoFormat.TIFF8, PhotoFormat.JPEG)) {
            for (bits in BitDepthVerdict.entries) {
                assertEquals(true, record(bits, SettingsVerdict.PASS).allows(format), "$format $bits")
                for (settings in SettingsVerdict.entries - SettingsVerdict.PASS) {
                    assertEquals(false, record(bits, settings).allows(format), "$format $bits $settings")
                }
            }
        }
    }

    @Test fun aSixteenBitChoiceNeedsBothChecks() {
        for (bits in BitDepthVerdict.entries) for (settings in SettingsVerdict.entries) {
            val both = bits == BitDepthVerdict.PASS && settings == SettingsVerdict.PASS
            assertEquals(both, record(bits, settings).allows(PhotoFormat.TIFF16), "$bits $settings")
        }
    }
}
