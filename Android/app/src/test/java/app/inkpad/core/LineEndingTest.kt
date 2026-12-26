package app.inkpad.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** EOL detection and conversion: upstream keeps the first line ending in the file. */
class LineEndingTest {
    private fun detect(text: String) = LineEnding.detect(text.toByteArray())

    private fun convert(text: String, to: LineEnding) = LineEnding.convert(text.toByteArray(), to).decodeToString()

    @Test
    fun detection() {
        assertEquals(LineEnding.CRLF, detect("one\r\ntwo"))
        assertEquals(LineEnding.LF, detect("one\ntwo"))
        assertEquals(LineEnding.CR, detect("one\rtwo"))
        assertEquals(LineEnding.CR, detect("one\r"))
        assertNull(detect("single line"))
        assertNull(detect(""))
    }

    @Test
    fun theFirstEndingWins() {
        assertEquals(LineEnding.LF, detect("one\ntwo\r\n"))
        assertEquals(LineEnding.CRLF, detect("one\r\ntwo\n"))
        assertEquals(LineEnding.CR, detect("one\rtwo\n"))
        assertEquals(LineEnding.LF, detect("\nrest"))
        assertEquals(LineEnding.CRLF, detect("\r\nrest"))
    }

    @Test
    fun eachDirection() {
        assertEquals("a\nb\n", convert("a\r\nb\r\n", LineEnding.LF))
        assertEquals("a\rb\r", convert("a\r\nb\r\n", LineEnding.CR))
        assertEquals("a\r\nb\r\n", convert("a\nb\n", LineEnding.CRLF))
        assertEquals("a\rb", convert("a\nb", LineEnding.CR))
        assertEquals("a\r\nb\r\n", convert("a\rb\r", LineEnding.CRLF))
        assertEquals("a\nb", convert("a\rb", LineEnding.LF))
    }

    @Test
    fun mixedAndEdgeCases() {
        assertEquals("1\r\n2\r\n3\r\n4", convert("1\r\n2\n3\r4", LineEnding.CRLF))
        assertEquals("1\n2\n3\n4", convert("1\r\n2\n3\r4", LineEnding.LF))
        assertEquals("a\n\nb", convert("a\n\rb", LineEnding.LF))
        assertEquals("a\n\n\nb", convert("a\r\n\r\n\r\nb", LineEnding.LF))
        assertEquals("a\r\n", convert("a\r", LineEnding.CRLF))
        assertEquals("no line ending", convert("no line ending", LineEnding.CRLF))
        assertEquals("", convert("", LineEnding.CRLF))
        assertEquals("x\r\ny\r\n", convert("x\r\ny\r\n", LineEnding.CRLF))
        assertEquals("héllo\r\n🙂", convert("héllo\n🙂", LineEnding.CRLF))
    }

    @Test
    fun scintillaModesNamesAndMenuOrder() {
        assertEquals(listOf(0, 1, 2), listOf(LineEnding.CRLF, LineEnding.CR, LineEnding.LF).map { it.eolMode })
        assertEquals(listOf("Windows (CR LF)", "Unix (LF)", "Macintosh (CR)"), LineEnding.menuOrder.map { it.statusName })
    }
}
