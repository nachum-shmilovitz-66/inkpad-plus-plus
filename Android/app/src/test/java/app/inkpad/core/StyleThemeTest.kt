package app.inkpad.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Parsing of stylers.model.xml and the themes. */
class StyleThemeTest {
    private val fixture = """<?xml version="1.0" encoding="UTF-8" ?>
<NotepadPlus>
  <LexerStyles>
    <LexerType name="cpp" desc="C++" ext="Foo bar">
      <WordsStyle name="KEYWORD" styleID="5" fgColor="112233" bgColor="" fontStyle="3" fontSize="" keywordClass="instre1">
        my words
      </WordsStyle>
    </LexerType>
    <LexerType name="ini" />
  </LexerStyles>
  <GlobalStyles>
    <WidgetStyle name="Default Style" styleID="32" fgColor="FFFFFF" bgColor="141414" fontName="Courier New" fontStyle="-1" fontSize="10" />
  </GlobalStyles>
</NotepadPlus>"""

    @Test
    fun coloursAreSwappedToBgr() {
        assertEquals(0x332211, scintillaColour("112233"))
        for (hex in listOf("", "12345", "1234567", "-00001", "GGGGGG")) assertNull(hex, scintillaColour(hex))
    }

    @Test
    fun attributeRules() {
        val theme = StyleTheme(fixture.toByteArray())
        assertTrue(theme.isLoaded)
        val keyword = theme.lexerStyles.getValue("cpp").single()
        assertEquals(StyleEntry("KEYWORD", 5, 0x332211, null, null, 3, null, "instre1", "my words"), keyword)
        assertTrue(keyword.isBold && keyword.isItalic && !keyword.isUnderline)
        val default = theme.global("Default Style")!!
        assertNull(default.fontStyle)
        assertEquals(10, default.fontSize)
        assertEquals("Courier New", default.fontName)
        assertNull(theme.global("missing"))
        assertEquals(mapOf("cpp" to listOf("foo", "bar")), theme.userExtensions)
        assertEquals(mapOf("cpp" to "C++", "ini" to "ini"), theme.lexerDescriptions)
    }

    @Test
    fun aParsedDocumentCanBeReadAgain() {
        val theme = StyleTheme(SafeXml.parse(fixture.toByteArray()))
        assertTrue(theme.isLoaded)
        assertEquals(1, theme.globalStyles.size)
    }

    @Test
    fun aRefusedOrBrokenFileGivesAnEmptyTheme() {
        for (data in listOf(null, "<broken".toByteArray(), "<!DOCTYPE x><NotepadPlus/>".toByteArray())) {
            val theme = StyleTheme(data)
            assertFalse(theme.isLoaded)
            assertTrue(theme.globalStyles.isEmpty() && theme.lexerStyles.isEmpty())
        }
    }

    @Test
    fun everyRealThemeLoads() {
        for (file in TestData.themes() + TestData.stylers) {
            val theme = StyleTheme(file.readBytes())
            assertTrue(file.name, theme.isLoaded)
            assertNotNull(file.name, theme.global("Default Style"))
            assertTrue(file.name, theme.lexerStyles.containsKey("cpp"))
        }
    }
}
