package io.github.brianm998.keylapse.engine.adobe

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class XmpWriterTest {
    private val crs = XmpDocument.CRS
    private val dir = Files.createTempDirectory("xmp-test")

    private val invented = """<?xpacket begin="" id="W5M0MpCehiHzreSzNTczkc9d"?>
<x:xmpmeta xmlns:x="adobe:ns:meta/">
 <rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">
  <rdf:Description rdf:about="" xmlns:crs="$crs" xmlns:zz="urn:invented:zz"
    crs:Exposure2012="+1.00" crs:Contrast2012="12" zz:Thing="kept">
   <crs:Temperature>5000</crs:Temperature>
   <crs:Temperature>6000</crs:Temperature>
   <zz:Nested><rdf:Seq><rdf:li zz:a="1">one</rdf:li><rdf:li>two</rdf:li></rdf:Seq></zz:Nested>
  </rdf:Description>
 </rdf:RDF>
</x:xmpmeta>
<?xpacket end="w"?>"""

    private fun read(path: java.nio.file.Path) = XmpDocument.parse(Files.readAllBytes(path))

    @Test
    fun templateWhenNoSidecar() {
        val out = XmpWriter().write("a.ARW", dir, XmpFrameSettings(0.5, 4000.4, 3.0))
        assertEquals("a.xmp", out.fileName.toString())
        val d = read(out)
        assertEquals("+0.50", d.get(crs, "Exposure2012"))
        assertEquals("4000", d.get(crs, "Temperature"))
        assertEquals("3", d.get(crs, "Tint"))
        assertEquals("Custom", d.get(crs, "WhiteBalance"))
        assertEquals("11.0", d.get(crs, "ProcessVersion"))
        val text = Files.readString(out)
        assertTrue(text.startsWith("<?xpacket begin=\"﻿\""))
        assertTrue(text.trimEnd().endsWith("<?xpacket end=\"w\"?>"))
    }

    @Test
    fun asShotHasNoTemperatureOrTint() {
        val out = XmpWriter().write("a.ARW", dir, XmpFrameSettings(-0.001))
        val d = read(out)
        assertEquals("As Shot", d.get(crs, "WhiteBalance"))
        assertNull(d.get(crs, "Temperature"))
        assertNull(d.get(crs, "Tint"))
        assertEquals("+0.00", d.get(crs, "Exposure2012"))
    }

    @Test
    fun existingSidecarKeepsUnknownAndHasNoDuplicates() {
        val user = dir.resolve("user.xmp").also { Files.writeString(it, invented) }
        val work = dir.resolve("work")
        val out = XmpWriter().write("user.ARW", work, XmpFrameSettings(2.0, 4500.0), userSidecar = user)
        assertEquals(invented, Files.readString(user))
        val d = read(out)
        assertEquals("+2.00", d.get(crs, "Exposure2012"))
        assertEquals("4500", d.get(crs, "Temperature"))
        val text = Files.readString(out)
        assertEquals(1, Regex("<crs:Temperature>").findAll(text).count())
        assertEquals(1, Regex("Exposure2012").findAll(text).count())
        assertEquals("12", d.get(crs, "Contrast2012"))
        assertTrue(text.contains("urn:invented:zz"))
        assertTrue(text.contains("<zz:Nested><rdf:Seq><rdf:li zz:a=\"1\">one</rdf:li><rdf:li>two</rdf:li></rdf:Seq></zz:Nested>"))
        assertTrue(text.contains("zz:Thing=\"kept\""))
        assertTrue(text.startsWith("<?xpacket begin=\"\""))
    }

    @Test
    fun roundTripWithoutChangeKeepsTree() {
        val a = XmpDocument.parse(invented).serialize()
        assertEquals(a, XmpDocument.parse(a).serialize())
    }

    @Test
    fun formats() {
        assertEquals("+5.00", XmpWriter.formatExposure(9.0))
        assertEquals("-5.00", XmpWriter.formatExposure(-9.0))
        assertEquals("-0.25", XmpWriter.formatExposure(-0.25))
        assertEquals("+0.00", XmpWriter.formatExposure(-0.0))
    }

    @Test
    fun refusesDtdAndEntities() {
        val xxe = """<?xml version="1.0"?><!DOCTYPE x [<!ENTITY e SYSTEM "file:///etc/hosts">]><x:xmpmeta xmlns:x="adobe:ns:meta/">&e;</x:xmpmeta>"""
        assertFailsWith<XmpParseException> { XmpDocument.parse(xxe) }
    }

    @Test
    fun refusesDngAndOverwritingUserSidecar() {
        assertFailsWith<IllegalArgumentException> { XmpWriter().write("a.dng", dir, XmpFrameSettings(0.0)) }
        assertTrue(Files.exists(XmpWriter().write("a.dng", dir, XmpFrameSettings(0.0), isProxy = true)), "a proxy DNG is accepted")
        val user = dir.resolve("a.xmp").also { Files.writeString(it, invented) }
        assertFailsWith<IllegalArgumentException> { XmpWriter().write("a.ARW", dir, XmpFrameSettings(0.0), userSidecar = user) }
        assertEquals(invented, Files.readString(user))
    }

    @Test fun scalarControlsAreWrittenFromTheDataAndOthersAreRefused() {
        val dir = Files.createTempDirectory("keylapse-xmp-scalars")
        val out = XmpWriter().write("a.ARW", dir, XmpFrameSettings(0.0, scalars = mapOf("Contrast2012" to 25.4, "Shadows2012" to -60.0)))
        val text = Files.readString(out)
        assertTrue("crs:Contrast2012=\"25\"" in text, text)
        assertTrue("crs:Shadows2012=\"-60\"" in text, text)
        assertTrue("crs:Whites2012=\"0\"" in text)
        assertFailsWith<IllegalArgumentException> { XmpWriter().write("b.ARW", dir, XmpFrameSettings(0.0, scalars = mapOf("Contrast2012" to 101.0))) }
        assertFailsWith<IllegalArgumentException> { XmpWriter().write("b.ARW", dir, XmpFrameSettings(0.0, scalars = mapOf("Compensation" to 1.0))) }
        assertEquals(listOf("Exposure2012", "Temperature", "Tint", "Contrast2012", "Highlights2012", "Shadows2012", "Whites2012", "Blacks2012", "Clarity2012", "Dehaze", "Vibrance", "Saturation"), AdobeEngine(null, dir).controls("1.0").map { it.key })
        assertTrue("Whites2012" in AdobeEngine(null, dir).candidateControls("1.0").map { it.key })
    }

    @Test fun declaresItsTrackColours() {
        val colours = AdobeControls.entries.associate { it.spec.key to it.spec.trackColour }
        assertEquals(io.github.brianm998.keylapse.engine.TrackColour.BLUE_YELLOW, colours["Temperature"])
        assertEquals(io.github.brianm998.keylapse.engine.TrackColour.GREEN_MAGENTA, colours["Tint"])
        assertEquals(io.github.brianm998.keylapse.engine.TrackColour.GREY_MULTICOLOUR, colours["Vibrance"])
        assertEquals(io.github.brianm998.keylapse.engine.TrackColour.GREY_MULTICOLOUR, colours["Saturation"])
        assertTrue(colours.filterKeys { it !in setOf("Temperature", "Tint", "Vibrance", "Saturation") }.values.all { it == io.github.brianm998.keylapse.engine.TrackColour.NEUTRAL })
    }

    @Test fun toneAndPresenceControlsAreGrouped() {
        val specs = AdobeEngine(null, Files.createTempDirectory("keylapse-xmp-tone")).controls("19.1")
        assertEquals(listOf("contrast", "highlights", "shadows", "whites", "blacks"), specs.filter { it.group == "Tone" }.map { it.cliName })
        assertEquals(listOf("clarity", "dehaze"), specs.filter { it.group == "Presence" }.map { it.cliName })
    }

    @Test fun colourControlsAreGroupedAndWrittenForPreviewsAndFinals() {
        val dir = Files.createTempDirectory("keylapse-xmp-colour")
        val specs = AdobeEngine(null, dir).controls("19.1")
        assertEquals(listOf("Temperature", "Tint"), specs.filter { it.group == "White Balance" }.map { it.key })
        assertEquals(listOf("Vibrance", "Saturation"), specs.filter { it.group == "Color" }.map { it.key })
        assertEquals(listOf("vibrance", "saturation"), specs.filter { it.group == "Color" }.map { it.cliName })
        assertEquals(null, specs.single { it.key == "Exposure2012" }.group)
        assertTrue(specs.none { it.cliName.startsWith("rt-") })
        // Both routes go through the same job settings, so one write covers previews and finals.
        val out = XmpWriter().write("a.ARW", dir, XmpFrameSettings(0.0, scalars = mapOf("Vibrance" to 30.0, "Saturation" to -45.0)))
        val text = Files.readString(out)
        assertTrue("crs:Vibrance=\"30\"" in text, text)
        assertTrue("crs:Saturation=\"-45\"" in text, text)
        assertTrue("crs:Vibrance=\"0\"" in Files.readString(XmpWriter().write("b.ARW", dir, XmpFrameSettings(0.0, scalars = mapOf("Vibrance" to 0.0)))))
    }
}
