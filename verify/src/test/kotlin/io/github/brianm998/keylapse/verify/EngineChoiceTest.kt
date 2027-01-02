package io.github.brianm998.keylapse.verify

import io.github.brianm998.keylapse.engine.HostSystem
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class EngineChoiceTest {
    private fun facts(
        host: HostSystem = HostSystem.MACOS,
        rt: Boolean = false, dng: Boolean = false, ps: Boolean = false, working: Boolean = false,
    ) = EngineFacts(host, rt, dng, ps, working)

    private fun default(f: EngineFacts) = EngineChoice.decide(f).default

    @Test fun dngConverterAndWorkingPhotoshopGiveAdobe() {
        val d = default(facts(rt = true, dng = true, ps = true, working = true))!!
        assertEquals(EngineKind.ADOBE, d.engine)
        assertEquals(16, d.finalBits)
        assertEquals("Photoshop, 16-bit", d.finals)
        assertNull(d.label)
    }

    @Test fun lightroomIsUsedOnlyWhenItIsAskedFor() {
        val f = facts(rt = true, dng = true, ps = true, working = true).copy(lightroomInstalled = true)
        assertEquals(EngineChoice.decide(f.copy(lightroomInstalled = false)), EngineChoice.decide(f))
        for (engine in listOf(null, EngineKind.ADOBE)) {
            val chosen = assertIs<EngineSelection.Chosen>(EngineChoice.select(f, engine, FinalsProgram.LIGHTROOM))
            assertEquals(FinalsProgram.LIGHTROOM, chosen.option.finalsProgram)
            assertEquals(EngineKind.ADOBE, chosen.option.engine)
            assertEquals(16, chosen.option.finalBits)
            assertTrue(chosen.overridden)
        }
        fun reason(f: EngineFacts, engine: EngineKind? = null) = assertIs<EngineSelection.Refused>(EngineChoice.select(f, engine, FinalsProgram.LIGHTROOM)).reason
        assertTrue("RawTherapee makes its own" in reason(f, EngineKind.RAWTHERAPEE))
        assertTrue("not installed" in reason(f.copy(lightroomInstalled = false)))
        assertTrue("DNG Converter" in reason(f.copy(dngConverterInstalled = false)))
        assertTrue("only on a Mac" in reason(f.copy(host = HostSystem.WINDOWS)))
    }

    @Test fun lightroomForAnEngineInUseKeepsWhereItsVersionComesFrom() {
        val f = EngineFacts(HostSystem.MACOS, true, true, true, true, lightroomInstalled = true)
        for (facts in listOf(f, f.copy(photoshopWorking = false), f.copy(photoshopInstalled = false, photoshopWorking = false))) {
            val own = EngineChoice.decide(facts).options.single { it.engine == EngineKind.ADOBE }
            val option = assertNotNull(EngineChoice.lightroomFinals(facts, own))
            assertEquals(FinalsProgram.LIGHTROOM, option.finalsProgram)
            assertEquals(own.finalsProgram, option.versionFrom)
            assertEquals(own.previews, option.previews)
            assertFalse(option.isEightBitFinal)
        }
        val own = EngineChoice.decide(f).options
        assertNull(EngineChoice.lightroomFinals(f, own.single { it.engine == EngineKind.RAWTHERAPEE }))
        assertNull(EngineChoice.lightroomFinals(f.copy(lightroomInstalled = false), own.single { it.engine == EngineKind.ADOBE }))
        assertNull(EngineChoice.lightroomFinals(f, null))
        assertEquals(own, EngineChoice.decide(f.copy(lightroomInstalled = false)).options, "having Lightroom changes no default")
    }

    @Test fun photoshopCanBeAskedForBeforeItsCheckHasPassed() {
        val f = facts(rt = true, dng = true, ps = true)
        val chosen = assertIs<EngineSelection.Chosen>(EngineChoice.select(f, null, FinalsProgram.PHOTOSHOP))
        assertEquals("Photoshop, 16-bit", chosen.option.finals)
        assertIs<EngineSelection.Refused>(EngineChoice.select(facts(rt = true, dng = true), null, FinalsProgram.PHOTOSHOP))
    }

    @Test fun noWorkingPhotoshopGivesRawTherapee() {
        assertEquals(EngineKind.RAWTHERAPEE, default(facts(rt = true, dng = true, ps = true, working = false))!!.engine)
        assertEquals(EngineKind.RAWTHERAPEE, default(facts(rt = true))!!.engine)
    }

    @Test fun dngConverterOnlyIsOfferedButNotTheDefaultWhenRawTherapeeIsThere() {
        val decision = EngineChoice.decide(facts(rt = true, dng = true))
        assertEquals(listOf(EngineKind.ADOBE, EngineKind.RAWTHERAPEE), decision.options.map { it.engine })
        assertEquals(EngineKind.RAWTHERAPEE, decision.default!!.engine)
        val adobe = decision.options.first { it.engine == EngineKind.ADOBE }
        assertEquals(8, adobe.finalBits)
        assertEquals("8-bit final", adobe.label)
        assertTrue("8-bit final" in adobe.finals)
    }

    @Test fun dngConverterOnlyIsTheDefaultWithoutRawTherapee() {
        val d = default(facts(dng = true))!!
        assertEquals(EngineKind.ADOBE, d.engine)
        assertEquals("8-bit final", d.label)
    }

    @Test fun anInstalledButUnprovenPhotoshopDoesNotCount() {
        val d = EngineChoice.decide(facts(rt = true, dng = true, ps = true, working = false))
        assertEquals("8-bit final", d.options.first { it.engine == EngineKind.ADOBE }.label)
        // A passing check without the program is not a working Photoshop either.
        assertNull(default(facts(ps = false, working = true)))
    }

    @Test fun nothingInstalledOffersNothing() {
        val d = EngineChoice.decide(facts())
        assertTrue(d.options.isEmpty())
        assertNull(d.default)
        assertIs<EngineSelection.Refused>(EngineChoice.select(facts(), null))
    }

    @Test fun linuxAlwaysDefaultsToRawTherapeeAndOffersNoAdobe() {
        val d = EngineChoice.decide(facts(HostSystem.LINUX, rt = true, dng = true, ps = true, working = true))
        assertEquals(EngineKind.RAWTHERAPEE, d.default!!.engine)
        assertEquals(listOf(EngineKind.RAWTHERAPEE), d.options.map { it.engine })
    }

    @Test fun windowsOffersAdobeOnlyWhereTheSpikeProvedIt() {
        // docs/spikes/adobe-windows.md marks both paths unproven, so only RawTherapee is offered.
        val d = EngineChoice.decide(facts(HostSystem.WINDOWS, rt = true, dng = true, ps = true, working = true))
        assertEquals(listOf(EngineKind.RAWTHERAPEE), d.options.map { it.engine })
        assertEquals(EngineKind.RAWTHERAPEE, d.default!!.engine)
        val refused = EngineChoice.select(facts(HostSystem.WINDOWS, rt = true, dng = true), EngineKind.ADOBE)
        assertIs<EngineSelection.Refused>(refused)
        assertTrue("not proven" in refused.reason)
    }

    @Test fun requestingAnEngineOverridesTheDefault() {
        val f = facts(rt = true, dng = true)
        val adobe = EngineChoice.select(f, EngineKind.ADOBE)
        assertIs<EngineSelection.Chosen>(adobe)
        assertEquals(EngineKind.ADOBE, adobe.option.engine)
        assertTrue(adobe.overridden)
        val rt = EngineChoice.select(f, EngineKind.RAWTHERAPEE)
        assertIs<EngineSelection.Chosen>(rt)
        assertTrue(!rt.overridden)
    }

    @Test fun requestingAnEngineThatIsMissingIsRefused() {
        assertIs<EngineSelection.Refused>(EngineChoice.select(facts(rt = true), EngineKind.ADOBE))
        assertIs<EngineSelection.Refused>(EngineChoice.select(facts(dng = true), EngineKind.RAWTHERAPEE))
    }

    @Test fun parsesEngineNames() {
        assertEquals(EngineKind.ADOBE, EngineKind.parse("Adobe"))
        assertEquals(EngineKind.RAWTHERAPEE, EngineKind.parse("rawtherapee"))
        assertNull(EngineKind.parse("darktable"))
    }
}
