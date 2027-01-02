package io.github.brianm998.keylapse.engine

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AdobeSupportTest {
    @Test
    fun `adobe programs are not offered on windows or linux until proven`() {
        for (p in AdobeProgram.entries) {
            assertFalse(AdobeSupport.offered(p, HostSystem.WINDOWS), "$p on Windows")
            assertFalse(AdobeSupport.offered(p, HostSystem.LINUX), "$p on Linux")
        }
    }

    @Test
    fun `the proven programs are offered on the mac`() {
        for (p in AdobeProgram.entries - AdobeProgram.LIGHTROOM) assertTrue(AdobeSupport.offered(p, HostSystem.MACOS))
        assertFalse(AdobeSupport.offered(AdobeProgram.LIGHTROOM, HostSystem.MACOS), "until Gate A has passed")
    }
}
