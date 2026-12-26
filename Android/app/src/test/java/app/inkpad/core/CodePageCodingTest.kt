package app.inkpad.core

import app.inkpad.generated.codePageTable
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Legacy code pages convert exactly or not at all. */
class CodePageCodingTest {
    @Test
    fun hebrewRoundTrip() {
        val shalom = bytes(0xF9, 0xEC, 0xE5, 0xED)
        assertEquals("שלום", CodePageCoding.decode(shalom, 1255))
        assertArrayEquals(shalom, CodePageCoding.encode("שלום", 1255))
    }

    @Test
    fun cyrillicAndDoubleByteCodePages() {
        assertEquals("При", CodePageCoding.decode(bytes(0xCF, 0xF0, 0xE8), 1251))
        assertEquals("При", CodePageCoding.decode(bytes(0xF0, 0xD2, 0xC9), 20866))
        assertEquals("日本", CodePageCoding.decode(bytes(0x93, 0xFA, 0x96, 0x7B), 932))
    }

    @Test
    fun whatCannotBeConvertedIsRefused() {
        assertNull(CodePageCoding.encode("日本", 1255))
        assertNull(CodePageCoding.encode("\uD800", 1255))
        assertNull(CodePageCoding.decode(bytes(0x93), 932))
        assertNull(CodePageCoding.decode(bytes(0x41), 99999))
        assertNull(CodePageCoding.encode("A", 99999))
        // Shift-JIS encoders like to write the yen sign as a backslash.
        assertNull(CodePageCoding.encode("¥", 932))
    }

    @Test
    fun ourWindows1252AgreesWithThePlatformWhereItIsDefined() {
        val defined = ByteArray(256) { it.toByte() }.filter { (it.toInt() and 0xFF) !in listOf(0x81, 0x8D, 0x8F, 0x90, 0x9D) }.toByteArray()
        val text = String(defined, charset("windows-1252"))
        assertEquals(text, CodePageCoding.decode(defined, 1252))
        assertArrayEquals(defined, CodePageCoding.encode(text, 1252))
        assertNull(CodePageCoding.encode("\u0080", 1252))
    }

    @Test
    fun everyListedCodePageIsAvailable() {
        // The desktop JVM has no OEM 720 and no ISO 8859-14; Android's ICU is checked on a device.
        val missing = codePageTable.map { it.codePage }.filterNot(CodePageCoding::isAvailable)
        assertTrue("cannot convert $missing", missing.all { it == 720 || it == 28604 })
    }

    @Test
    fun everyAvailableCodePageRoundTrips() {
        for (info in codePageTable.filter { CodePageCoding.isAvailable(it.codePage) }) {
            // The characters of all single bytes that convert both ways.
            val single = (0..255).mapNotNull { CodePageCoding.decode(bytes(it), info.codePage) }.joinToString("")
            assertTrue(info.name, single.length >= 128)
            val encoded = CodePageCoding.encode(single, info.codePage)!!
            assertEquals(info.name, single, CodePageCoding.decode(encoded, info.codePage))
            val utf8 = TextFile.decodeCodePage(encoded, info.codePage)!!
            assertArrayEquals(info.name, encoded, TextFile.encode(utf8.utf8, utf8.encoding))
        }
    }

    @Test
    fun eastAsianTextRoundTrips() {
        val samples = mapOf(932 to "日本語のテキスト", 936 to "中文文本文件", 949 to "한국어 텍스트", 950 to "繁體中文檔案", 51949 to "한국어 텍스트")
        for ((codePage, text) in samples) {
            val encoded = CodePageCoding.encode(text, codePage)!!
            assertEquals(text, CodePageCoding.decode(encoded, codePage))
        }
    }
}
