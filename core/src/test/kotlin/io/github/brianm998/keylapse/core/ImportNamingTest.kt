package io.github.brianm998.keylapse.core

import java.time.LocalDateTime
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ImportNamingTest {
    private val t = LocalDateTime.of(2026, 12, 28, 19, 34, 12)

    @Test
    fun `file name gets the capture time prefix`() {
        assertEquals("20261228-193412_DSC01234.ARW", ImportNaming.fileName("DSC01234.ARW", t, true))
        assertEquals("20261228-193412_dsc01234.arw", ImportNaming.fileName("dsc01234.arw", t, true))
    }

    @Test
    fun `no time, rename off and prefixed names`() {
        assertEquals("DSC1.ARW", ImportNaming.fileName("DSC1.ARW", null, true))
        assertEquals("DSC1.ARW", ImportNaming.fileName("DSC1.ARW", t, false))
        val done = "20261228-193412_DSC1.ARW"
        assertEquals(done, ImportNaming.fileName(done, t, true))
        assertEquals(
            "20261228-193412_20261228-193413_X.ARW",
            ImportNaming.fileName("20261228-193413_X.ARW", t, true),
        )
    }

    @Test
    fun `same number at different times differs and sorts by time`() {
        val a = ImportNaming.fileName("DSC0001.ARW", t, true)
        val b = ImportNaming.fileName("DSC0001.ARW", t.plusSeconds(1), true)
        val c = ImportNaming.fileName("DSC0001.ARW", t.plusYears(1), true)
        assertNotEquals(a, b)
        assertTrue(a < b && b < c)
    }

    @Test
    fun `alternative goes before the extension`() {
        assertEquals("20261228-193412_DSC01234-2.ARW", ImportNaming.alternative("20261228-193412_DSC01234.ARW", 2))
        assertEquals("a.b-3.txt", ImportNaming.alternative("a.b.txt", 3))
        assertEquals("README-2", ImportNaming.alternative("README", 2))
        assertEquals(".hidden-2", ImportNaming.alternative(".hidden", 2))
    }

    @Test
    fun `folder name`() {
        assertEquals("2026-12-28_Harbour-sunset", ImportNaming.folderName("Harbour-sunset", t, true))
        assertEquals("Harbour-sunset", ImportNaming.folderName("Harbour-sunset", t, false))
        assertEquals("Harbour-sunset", ImportNaming.folderName("Harbour-sunset", null, true))
    }

    @Test
    fun `every forbidden character becomes an underscore`() {
        for (c in "/\\:*?\"<>|") assertEquals("a_b", ImportNaming.cleanName("a${c}b"), "char $c")
        for (c in listOf('\u0000', '\u0001', '\u0010', '\u007f', '\u0085')) {
            assertEquals("a_b", ImportNaming.cleanName("a${c}b"))
        }
    }

    @Test
    fun `whitespace and trimming`() {
        assertEquals("Harbour-sunset", ImportNaming.cleanName("  Harbour \t  sunset \n"))
        assertEquals("a-b", ImportNaming.cleanName("a  b"))
        assertEquals("name", ImportNaming.cleanName("...name.. "))
        assertEquals("a.b", ImportNaming.cleanName(".a.b..."))
        assertNull(ImportNaming.cleanName(""))
        assertNull(ImportNaming.cleanName("  "))
        assertNull(ImportNaming.cleanName("..."))
    }

    @Test
    fun `windows reserved names`() {
        for (n in listOf("CON", "nul", "Prn", "AUX", "COM1", "com9", "LPT3", "con.txt", "NUL.tar.gz")) {
            assertEquals("_$n", ImportNaming.cleanName(n), n)
        }
        assertEquals("CONSOLE", ImportNaming.cleanName("CONSOLE"))
        assertEquals("COM10", ImportNaming.cleanName("COM10"))
        assertEquals("xCON", ImportNaming.cleanName("xCON"))
    }

    @Test
    fun `non-ascii letters and emoji stay`() {
        assertEquals("Café-Zürich", ImportNaming.cleanName("Café Zürich"))
        assertEquals("日の出-港", ImportNaming.cleanName("日の出 港"))
        assertEquals("Привет", ImportNaming.cleanName("Привет"))
        assertEquals("sun-🌅", ImportNaming.cleanName("sun 🌅"))
    }

    @Test
    fun `long names are cut without splitting a surrogate pair`() {
        assertEquals(100, ImportNaming.cleanName("a".repeat(300))!!.length)
        assertEquals("a".repeat(99), ImportNaming.cleanName("a".repeat(99) + "🌅" + "tail"))
        val fits = "a".repeat(98) + "🌅"
        assertEquals(fits, ImportNaming.cleanName(fits))
        assertEquals("a".repeat(99), ImportNaming.cleanName("a".repeat(99) + ". b"))
    }

    @Test
    fun `digits do not depend on the default locale`() {
        val saved = Locale.getDefault()
        try {
            for (tag in listOf("ar-SA-u-nu-arab", "th-TH-u-nu-thai", "fa-IR", "hi-IN-u-nu-deva")) {
                Locale.setDefault(Locale.forLanguageTag(tag))
                assertEquals("20261228-193412_X.ARW", ImportNaming.fileName("X.ARW", t, true), tag)
                assertEquals("2026-12-28_S", ImportNaming.folderName("S", t, true), tag)
            }
        } finally {
            Locale.setDefault(saved)
        }
    }
}
