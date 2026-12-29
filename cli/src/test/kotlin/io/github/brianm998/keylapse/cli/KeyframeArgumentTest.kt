package io.github.brianm998.keylapse.cli

import io.github.brianm998.keylapse.video.FrameRate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class KeyframeArgumentTest {
    private fun error(text: String) = assertFailsWith<InputError> { KeyframeParser.parse(text) }.message.orEmpty()

    @Test fun parsesFramesAndControls() {
        val k = KeyframeParser.parse("1:exposure=0,temperature=5200")
        assertEquals(1, k.frame)
        assertEquals(mapOf("exposure" to 0.0, "temperature" to 5200.0), k.values)
    }

    @Test fun decimalsUseADotWhateverTheLocale() {
        val saved = java.util.Locale.getDefault()
        try {
            java.util.Locale.setDefault(java.util.Locale.GERMANY)
            assertEquals(-0.5, KeyframeParser.parse("10:exposure=-0.5").values.getValue("exposure"))
            assertEquals(0.5, KeyframeParser.parse("10:exposure=.5").values.getValue("exposure"))
            assertTrue("use a dot" in error("10:exposure=0,5"))
        } finally {
            java.util.Locale.setDefault(saved)
        }
    }

    @Test fun refusesBadForms() {
        assertTrue("FRAME:control" in error("exposure=1"))
        assertTrue("not a frame number" in error("x:exposure=1"))
        assertTrue("start at 1" in error("0:exposure=1"))
        assertTrue("not a frame number" in error("-3:exposure=1"))
        assertTrue("no controls" in error("3:"))
        assertTrue("not control=value" in error("3:exposure"))
        assertTrue("not a number" in error("3:exposure=abc"))
        assertTrue("not a number" in error("3:exposure=NaN"))
        assertTrue("not a number" in error("3:exposure=1e3"))
        assertTrue("set twice" in error("3:exposure=1,exposure=2"))
    }

    @Test fun unknownControlNamesTheKnownOnes() {
        val message = error("3:sharpness=1")
        assertTrue("unknown control 'sharpness'" in message)
        assertTrue("exposure, temperature, tint, contrast" in message)
    }

    @Test fun acceptsEnginesOwnControlNames() {
        val k = KeyframeParser.parse("4:contrast=10,rt-contrast=5,shadows=-20")
        assertEquals(mapOf("contrast" to 10.0, "rt-contrast" to 5.0, "shadows" to -20.0), k.values)
    }

    @Test fun colourControlsAreAcceptedByTheEngineThatOffersThemOnly() {
        val k = KeyframeParser.parse("4:vibrance=20,saturation=-10,rt-vibrance=5,rt-saturation=6")
        assertEquals(setOf("vibrance", "saturation", "rt-vibrance", "rt-saturation"), k.values.keys)
        val dir = java.nio.file.Files.createTempDirectory("keylapse-names")
        val adobe = io.github.brianm998.keylapse.engine.adobe.AdobeEngine(null, dir).controls("19.1").map { it.cliName }
        val rt = io.github.brianm998.keylapse.engine.rawtherapee.RawTherapeeEngine(dir).controls("5.13").map { it.cliName }
        assertTrue(adobe.containsAll(listOf("vibrance", "saturation")) && adobe.none { it.startsWith("rt-") })
        assertTrue(rt.containsAll(listOf("rt-vibrance", "rt-saturation")) && rt.none { it == "vibrance" || it == "saturation" })
        dir.toFile().deleteRecursively()
    }

    @Test fun aFrameGivenTwiceIsRefused() {
        val e = assertFailsWith<InputError> {
            KeyframeParser.parseAll(listOf("1:exposure=0", "100:exposure=1", "1:temperature=5000"))
        }
        assertTrue("Frame 1" in e.message.orEmpty())
        assertEquals(2, KeyframeParser.parseAll(listOf("1:exposure=0", "100:exposure=1")).size)
    }

    @Test fun parsesRanges() {
        assertEquals(FrameRangeText(1, 100), FrameRangeText.parse("1-100"))
        assertEquals(FrameRangeText(5, 5), FrameRangeText.parse("5"))
        for (bad in listOf("0-5", "5-1", "a-b", "1-", "-4", "1-2-3", "")) {
            assertFailsWith<InputError>(bad) { FrameRangeText.parse(bad) }
        }
        assertFailsWith<InputError> { FrameRangeText.parse("1-100").toRange(50) }
    }

    @Test fun parsesFrameRates() {
        assertEquals(FrameRate(24), parseFrameRate("24"))
        assertEquals(FrameRate(24000, 1001), parseFrameRate("23.976"))
        assertEquals(FrameRate(30000, 1001), parseFrameRate("30000/1001"))
        assertEquals(FrameRate(25, 2), parseFrameRate("12.5"))
        for (bad in listOf("0", "-1", "abc", "24,5", "1000", "0.5", "24/0")) {
            assertFailsWith<InputError>(bad) { parseFrameRate(bad) }
        }
    }

    @Test fun progressShowsFramesAndEstimate() {
        assertEquals("Frames 25 of 100 (25%), about 1 min 15 s left", RenderRunner.progress(25, 100, 25_000_000_000L))
        assertEquals("Frames 100 of 100 (100%)", RenderRunner.progress(100, 100, 1L))
        assertEquals("1 h 1 min", RenderRunner.duration(3700))
    }
}
