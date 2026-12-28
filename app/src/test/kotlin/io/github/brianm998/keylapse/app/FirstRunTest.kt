package io.github.brianm998.keylapse.app

import io.github.brianm998.keylapse.app.ui.firstrun.*
import io.github.brianm998.keylapse.engine.HostSystem
import io.github.brianm998.keylapse.verify.EngineFacts
import io.github.brianm998.keylapse.verify.VerificationStore
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import kotlin.test.*

class FirstRunTest {
    @Test
    fun guideOffscreenForEveryHost() {
        for (host in HostSystem.entries) {
            val entries = guideEntries(EngineFacts(host, true, true, true, false))
            val mac = host == HostSystem.MACOS
            assertEquals(if (mac) listOf("raw", "dng", "ps") else listOf("raw"), entries.map { it.key })
            assertEquals(mac, entries.any { it.permission?.contains("Automation") == true })
            assertTrue(entries.first().instructions.contains(when (host) {
                HostSystem.LINUX -> "distribution"
                HostSystem.WINDOWS -> "Windows"
                HostSystem.MACOS -> "Apple silicon"
            }))
            for (found in listOf(true, false)) {
                val rows = entries.map { it.copy(installed = found) }
                val rendered = OffscreenRenderer.render("guide-$host-$found", 570, 1100) {
                    FirstRunGuide(rows, null, emptyMap(), {}, {})
                }
                rendered.image.use {
                    assertTrue((0 until it.height).any { y -> rendered.pixel(45, y) != rendered.pixel(0, y) })
                }
            }
        }
    }

    @Test
    fun dismissalSurvivesRestartAndPhotoshopCanQualifyBeforeSelection() = runBlocking {
        val rig = TestRig(EngineFacts(HostSystem.MACOS, true, true, true, false))
        try {
            val data = rig.root.resolve("data")
            assertTrue(GuidePreference(data).firstStart())
            GuidePreference(data).dismiss()
            assertFalse(GuidePreference(data).firstStart())
            rig.photos("sample.ARW", "bad.txt")
            val before = rig.sourceSnapshot()
            val entries = guideEntries(rig.facts)
            val raw = rig.source.resolve("sample.ARW")
            val store = VerificationStore(rig.wiring.verificationFolder)
            assertEquals(guideText("invalid"), checkSample(rig.wiring, entries.first(), rig.source.resolve("bad.txt")))
            assertEquals(guideText("opened"), checkSample(rig.wiring, entries[1], raw))
            assertNull(store.lookup("adobe", rig.version))
            for ((entry, id) in listOf(entries.first() to "rawtherapee", entries.last() to "adobe")) {
                val message = checkSample(rig.wiring, entry, raw)
                assertTrue(message.startsWith(guideText("passed")), message)
                assertTrue(store.isVerified16Bit(id, rig.version))
            }
            assertEquals(before, rig.sourceSnapshot())
            Files.list(rig.wiring.workBase).use { assertEquals(0L, it.count()) }
        } finally {
            rig.close()
        }
    }
}
