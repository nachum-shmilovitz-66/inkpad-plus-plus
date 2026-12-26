package app.inkpad.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test

/** Encoding detection, decode and byte-exact save: an unedited file never changes. */
class TextFileTest {
    private val utf8Bom = bytes(0xEF, 0xBB, 0xBF)
    private val utf16LEBom = bytes(0xFF, 0xFE)
    private val utf16BEBom = bytes(0xFE, 0xFF)

    private fun decode(data: ByteArray) = TextFile.decode(data, null)

    private fun assertRoundTrip(original: ByteArray, expected: TextEncoding) {
        val loaded = decode(original)
        assertEquals(expected, loaded.encoding)
        assertArrayEquals(original, TextFile.encode(loaded.utf8, loaded.encoding))
    }

    @Test
    fun plainAsciiIsUtf8WithoutBomAndIsNotCopied() {
        val data = "hello".toByteArray()
        val loaded = decode(data)
        assertEquals(TextEncoding.Utf8, loaded.encoding)
        assertSame(data, loaded.utf8)
        assertSame(data, TextFile.encode(data, TextEncoding.Utf8))
    }

    @Test
    fun multibyteUtf8WithoutBomIsUtf8() {
        val loaded = decode("שלום × café 🙂".toByteArray())
        assertEquals(TextEncoding.Utf8, loaded.encoding)
        assertEquals("שלום × café 🙂", loaded.utf8.decodeToString())
    }

    @Test
    fun theUtf8BomIsStrippedFromTheBuffer() {
        val loaded = decode(utf8Bom + "hello".toByteArray())
        assertEquals(TextEncoding.Utf8Bom, loaded.encoding)
        assertEquals("hello", loaded.utf8.decodeToString())
    }

    @Test
    fun utf16WithBom() {
        val little = decode(utf16LEBom + "hi".toByteArray(Charsets.UTF_16LE))
        assertEquals(TextEncoding.Utf16LE, little.encoding)
        assertEquals("hi", little.utf8.decodeToString())
        val big = decode(utf16BEBom + "hi".toByteArray(Charsets.UTF_16BE))
        assertEquals(TextEncoding.Utf16BE, big.encoding)
        assertEquals("hi", big.utf8.decodeToString())
    }

    @Test
    fun invalidUtf8FallsBackToAnsi() {
        val loaded = decode(bytes(0x63, 0x61, 0x66, 0xE9))
        assertEquals(TextEncoding.Ansi, loaded.encoding)
        assertEquals("café", loaded.utf8.decodeToString())
    }

    @Test
    fun theBytesWindows1252LeavesUndefinedSaveBackExactly() {
        val original = bytes(0x41, 0x80, 0x81, 0x8D, 0x8F, 0x90, 0x9D, 0x42)
        assertEquals("A€\u0081\u008D\u008F\u0090\u009DB", decode(original).utf8.decodeToString())
        assertRoundTrip(original, TextEncoding.Ansi)
    }

    @Test
    fun everyByteSurvivesAnsi() {
        // 0xC0 alone is never UTF-8, so the file is read as ANSI.
        assertRoundTrip(bytes(0xC0) + ByteArray(256) { it.toByte() }, TextEncoding.Ansi)
    }

    @Test
    fun brokenUtf16IsOpenedAsAnsiSoThatNothingChanges() {
        assertRoundTrip(utf16LEBom + bytes(0x41), TextEncoding.Ansi)  // odd length
        assertRoundTrip(utf16LEBom + bytes(0x00, 0xD8, 0x41, 0x00), TextEncoding.Ansi)  // unpaired surrogate
        assertRoundTrip(utf16BEBom + bytes(0xD8, 0x00), TextEncoding.Ansi)
    }

    @Test
    fun emptyFile() {
        val loaded = decode(ByteArray(0))
        assertEquals(TextEncoding.Utf8, loaded.encoding)
        assertNull(loaded.lineEnding)
        assertEquals(0, loaded.utf8.size)
    }

    @Test
    fun saveIsByteExactForEveryEncoding() {
        assertRoundTrip("plain".toByteArray(), TextEncoding.Utf8)
        assertRoundTrip(utf8Bom + "plain".toByteArray(), TextEncoding.Utf8Bom)
        assertRoundTrip(utf8Bom + bytes(0xFF), TextEncoding.Utf8Bom)
        assertRoundTrip(utf16LEBom + "plain 🙂".toByteArray(Charsets.UTF_16LE), TextEncoding.Utf16LE)
        assertRoundTrip(utf16BEBom + "\uFEFFplain".toByteArray(Charsets.UTF_16BE), TextEncoding.Utf16BE)
        assertRoundTrip(bytes(0x63, 0x61, 0x66, 0xE9), TextEncoding.Ansi)
    }

    @Test
    fun aLargeFileCrossesTheConversionChunks() {
        val text = "a🙂ש\r\n".repeat(20_000)
        assertRoundTrip(utf16LEBom + text.toByteArray(Charsets.UTF_16LE), TextEncoding.Utf16LE)
        assertEquals(text, decode(utf16LEBom + text.toByteArray(Charsets.UTF_16LE)).utf8.decodeToString())
    }

    @Test
    fun ansiRefusesWhatItCannotRepresent() {
        val error = assertThrows(UnrepresentableException::class.java) {
            TextFile.encode("שלום".toByteArray(), TextEncoding.Ansi)
        }
        assertEquals(TextEncoding.Ansi, error.encoding)
    }

    @Test
    fun aBufferThatIsNotUtf8IsNotReplacedOnSave() {
        for (encoding in listOf(TextEncoding.Utf16LE, TextEncoding.Ansi, TextEncoding.CodePage(1255))) {
            assertThrows(UnrepresentableException::class.java) { TextFile.encode(bytes(0x41, 0xFF), encoding) }
        }
    }

    @Test
    fun utf16KeepsHebrew() {
        val saved = TextFile.encode("שלום".toByteArray(), TextEncoding.Utf16LE)
        assertEquals("שלום", decode(saved).utf8.decodeToString())
    }

    @Test
    fun theDetectorIsAskedOnlyForTextThatIsNotUtf8() {
        var samples = 0
        val detector = CharsetDetector { samples++; "windows-1255" }
        assertEquals(TextEncoding.Utf8, TextFile.decode("abc".toByteArray(), detector).encoding)
        assertEquals(0, samples)
        val hebrew = TextFile.decode(bytes(0xF9, 0xEC, 0xE5, 0xED), detector)
        assertEquals(TextEncoding.CodePage(1255), hebrew.encoding)
        assertEquals("שלום", hebrew.utf8.decodeToString())
    }

    @Test
    fun theDetectorSeesOnlyTheSample() {
        var seen = 0
        TextFile.decode(ByteArray(EncodingDetector.SAMPLE_SIZE + 10) { 0xE9.toByte() }, { seen = it.size; null })
        assertEquals(EncodingDetector.SAMPLE_SIZE, seen)
    }

    @Test
    fun aDetectedCodePageThatCannotBeUsedFallsBackToAnsi() {
        // TIS-620 is ignored, UTF-8 cannot be right, and an unknown name means nothing.
        for (name in listOf("TIS-620", "UTF-8", "nonsense")) {
            assertEquals(TextEncoding.Ansi, TextFile.decode(bytes(0xE9), { name }).encoding)
        }
        // A lead byte with nothing after it is not Shift-JIS.
        assertEquals(TextEncoding.Ansi, TextFile.decode(bytes(0x41, 0x93), { "Shift_JIS" }).encoding)
    }

    @Test
    fun aCodePageFileThatWouldNotSaveBackExactlyIsOpenedAsAnsi() {
        // NEC's and IBM's codes for the same character: only one of them can be written back.
        val nec = bytes(0x87, 0x90)
        assertNull(TextFile.decodeCodePage(nec, 932))
        assertRoundTrip(nec, TextEncoding.Ansi)
    }

    @Test
    fun latin1IsReportedAsAnsi() {
        for (codePage in listOf(1252, 28591)) {
            assertEquals(TextEncoding.Ansi, TextFile.decodeCodePage(bytes(0xE9), codePage)!!.encoding)
        }
        assertNotNull(TextFile.decodeCodePage(bytes(0xE9), 1251))
        assertNull(TextFile.decodeCodePage(bytes(0xE9), 12345))
    }

    @Test
    fun filesOverTheLimitAreRefused() {
        TextFile.checkSize(TextFile.MAXIMUM_OPEN_SIZE)
        val error = assertThrows(TooLargeException::class.java) { TextFile.checkSize(TextFile.MAXIMUM_OPEN_SIZE + 1) }
        assertEquals(TextFile.MAXIMUM_OPEN_SIZE + 1, error.size)
    }

    @Test
    fun statusNamesMatchUpstream() {
        assertEquals(
            listOf("UTF-8", "UTF-8-BOM", "UTF-16 LE BOM", "UTF-16 BE BOM", "ANSI", "Windows-1255", "Code page 1"),
            listOf(TextEncoding.Utf8, TextEncoding.Utf8Bom, TextEncoding.Utf16LE, TextEncoding.Utf16BE, TextEncoding.Ansi,
                TextEncoding.CodePage(1255), TextEncoding.CodePage(1)).map { it.statusName },
        )
    }
}
