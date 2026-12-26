package app.inkpad.core

import app.inkpad.generated.codePageTable
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/** uchardet charset names → code pages (upstream's EncodingMapper). uchardet itself is tested on a device. */
class EncodingDetectorTest {
    private fun codePage(name: String) = EncodingDetector.codePage(name)

    @Test
    fun namesUchardetReports() {
        val expected = mapOf(
            "windows-1255" to 1255, "windows-1251" to 1251, "windows-1253" to 1253, "windows-1250" to 1250,
            "ISO-8859-8" to 28598, "ISO-8859-5" to 28595, "ISO-8859-7" to 28597, "IBM866" to 866, "IBM855" to 855,
            "x-mac-cyrillic" to 10007, "Shift_JIS" to 932, "gb18030" to 936, "Big5" to 950, "EUC-KR" to 51949, "UTF-8" to 65001,
            "WINDOWS-1255" to 1255, "shift_jis" to 932, "KOI8-R" to 20866, "ISO-8859-8-I" to 28598,
        )
        for ((name, value) in expected) assertEquals(name, value, codePage(name))
    }

    @Test
    fun ignoredAndUnknownNames() {
        for (name in listOf("TIS-620", "", "x-euc-tw", "ASCII")) assertNull(name, codePage(name))
    }

    @Test
    fun noDetectorOrNoTextGivesNothing() {
        assertNull(EncodingDetector.detectCodePage(bytes(0xE9), null))
        assertNull(EncodingDetector.detectCodePage(ByteArray(0), { "windows-1255" }))
        assertNull(EncodingDetector.detectCodePage(bytes(0xE9), { null }))
        assertEquals(1255, EncodingDetector.detectCodePage(bytes(0xE9), { "windows-1255" }))
    }

    @Test
    fun everyTableEntryHasANameAndAGroup() {
        assertEquals(46, codePageTable.size)
        for (info in codePageTable) {
            assertFalse(info.name.isEmpty())
            assertFalse(info.group.isEmpty())
            assertFalse(info.aliases.isEmpty())
        }
    }
}
