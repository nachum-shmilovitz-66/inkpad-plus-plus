package app.inkpad.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Encoding conversion ("Convert to …") and the dirty state it implies. */
class FileFormatTest {
    private val hebrew = "שלום".toByteArray()
    private val ascii = "hello".toByteArray()

    @Test
    fun convertingChangesTheTargetUntilItIsSavedOrConvertedBack() {
        val format = FileFormat(TextEncoding.Utf8)
        assertFalse(format.isEncodingChanged)
        format.convert(ascii, TextEncoding.Utf16LE)
        assertEquals(TextEncoding.Utf16LE, format.encoding)
        assertEquals(TextEncoding.Utf8, format.savedEncoding)
        assertTrue(format.isEncodingChanged)
        format.convert(ascii, TextEncoding.Utf8)
        assertFalse(format.isEncodingChanged)
        format.convert(ascii, TextEncoding.Ansi)
        format.markSaved()
        assertEquals(TextEncoding.Ansi, format.savedEncoding)
        assertFalse(format.isEncodingChanged)
    }

    @Test
    fun anUnrepresentableConversionChangesNothing() {
        val format = FileFormat(TextEncoding.Utf8)
        assertThrows(UnrepresentableException::class.java) { format.convert(hebrew, TextEncoding.Ansi) }
        assertEquals(TextEncoding.Utf8, format.encoding)
    }

    @Test
    fun aCodePageDocumentCanBeConvertedAwayAndBack() {
        val format = FileFormat(TextEncoding.CodePage(1255))
        format.convert(hebrew, TextEncoding.Utf8)
        format.convert(hebrew, TextEncoding.CodePage(1255))
        assertFalse(format.isEncodingChanged)
        assertThrows(UnrepresentableException::class.java) { format.convert("שלום 🙂".toByteArray(), TextEncoding.CodePage(1255)) }
    }

    @Test
    fun cafeSavesAsWindows1252() {
        assertArrayEquals(bytes(0x63, 0x61, 0x66, 0xE9), TextFile.encode("café".toByteArray(), TextEncoding.Ansi))
    }

    @Test
    fun choicesFollowUpstreamOrderPlusTheCodePage() {
        assertEquals(
            listOf("ANSI", "UTF-8", "UTF-8-BOM", "UTF-16 BE BOM", "UTF-16 LE BOM"),
            FileFormat.choices(TextEncoding.Utf8Bom).map { it.statusName },
        )
        assertEquals(TextEncoding.CodePage(1255), FileFormat.choices(TextEncoding.CodePage(1255)).last())
        assertEquals(6, FileFormat.choices(TextEncoding.CodePage(1255)).size)
    }
}
