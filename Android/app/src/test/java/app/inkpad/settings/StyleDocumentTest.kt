package app.inkpad.settings

import app.inkpad.core.StyleEntry
import app.inkpad.core.StyleTheme
import app.inkpad.core.TestData
import app.inkpad.core.scintillaColour
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class StyleDocumentTest {
    @get:Rule
    val temporary = TemporaryFolder()

    private val document = StyleDocument(TestData.stylers.readBytes())
    private val word = StyleRef("cpp", "INSTRUCTION WORD")

    @Test
    fun languagesAreSortedWithSearchResultLast() {
        val descriptions = document.languages.map { it.second }
        assertEquals("searchResult", document.languages.last().first)
        assertEquals(descriptions.dropLast(1).sortedWith(String.CASE_INSENSITIVE_ORDER), descriptions.dropLast(1))
        assertTrue("Default Style" in document.styleNames(null) && "Global override" in document.styleNames(null))
        assertEquals("PREPROCESSOR", document.styleNames("cpp").first())
    }

    @Test
    fun editsPatchOnlyTheAttributesTheFileHas() {
        assertFalse(document.isDirty)
        document.setForeground(word, scintillaColour("123456")!!)
        assertEquals("123456", document.attribute(word, "fgColor"))
        assertTrue(document.isDirty)
        document.setFontStyle(word, 2, true)
        assertEquals(2, document.fontStyle(word) and 2)
        document.setFontStyle(word, 2, false)
        assertEquals(0, document.fontStyle(word) and 2)
        val caret = StyleRef(null, "Caret colour")
        assertNull(document.attribute(caret, "bgColor"))
        document.setBackground(caret, 0xFFFFFF)
        assertNull("a missing colour is not added", document.attribute(caret, "bgColor"))
        document.setFontSize(word, 14)
        assertEquals("14", document.attribute(word, "fontSize"))
        document.setFontSize(word, null)
        assertEquals("", document.attribute(word, "fontSize"))
    }

    @Test
    fun userKeywordsOnlyOnKeywordStylesAndUserExtensions() {
        document.setUserKeywords(word, "foo <bar> & \"baz\"\u0001\nqux")
        assertEquals("foo <bar> & \"baz\"\nqux", document.userKeywords(word))
        val comment = StyleRef("cpp", "COMMENT")
        document.setUserKeywords(comment, "nope")
        assertEquals("", document.userKeywords(comment))
        document.setUserExtensions("python", "pyw2 sage")
        assertEquals(listOf("pyw2", "sage"), document.theme.userExtensions["python"])
        val saved = StyleTheme(document.xml())
        assertTrue("what was pasted can be read again", saved.isLoaded)
        assertEquals("foo <bar> & \"baz\"\nqux", saved.lexerStyles["cpp"]!!.first { it.name == "INSTRUCTION WORD" }.userWords)
    }

    @Test
    fun savingKeepsTheRestOfTheFile() {
        val before = document.theme
        document.setForeground(StyleRef("python", "COMMENT LINE"), 0x00FF00)
        val file = File(temporary.root, "made/stylers.xml")
        document.save(file)
        assertFalse(document.isDirty)
        val saved = StyleTheme(file.readBytes())
        assertEquals(before.lexerStyles.keys, saved.lexerStyles.keys)
        assertEquals(before.globalStyles, saved.globalStyles)
        assertEquals(before.lexerStyles["cpp"], saved.lexerStyles["cpp"])
        assertEquals(0x00FF00, saved.lexerStyles["python"]!!.first { it.name == "COMMENT LINE" }.foreground)
    }

    @Test
    fun whatTheAppDoesNotKnowIsKept() {
        val xml = """<?xml version="1.0" encoding="UTF-8" ?><!-- mine --><NotepadPlus extra="a&quot;b"><Unknown x="1"><!-- in --></Unknown>
            <GlobalStyles><WidgetStyle name="Default Style" fgColor="000000" more="yes" /></GlobalStyles></NotepadPlus>"""
        val text = String(StyleDocument(xml.toByteArray()).xml())
        for (kept in listOf("<!-- mine -->", "extra=\"a&quot;b\"", "<Unknown x=\"1\"><!-- in --></Unknown>", "more=\"yes\"")) {
            assertTrue("$kept in $text", kept in text)
        }
    }

    @Test
    fun hexIsUpstreamsOrder() {
        assertEquals("FF8000", StyleDocument.hex(scintillaColour("FF8000")!!))
    }

    private fun style(fg: Int?, bg: Int?, font: String? = "Courier New", size: Int? = 10, fontStyle: Int? = 0) =
        StyleEntry("X", 5, fg, bg, font, fontStyle, size, null, "")

    @Test
    fun globalOverride() {
        val override = style(0xAAAAAA, null, "Menlo", 14, 1)
        val plain = style(0x111111, 0x222222, fontStyle = 2)
        assertEquals(plain, GlobalOverride().apply(plain, 5, override))
        val flags = GlobalOverride(foreground = true, background = true, font = true, fontSize = true, bold = true)
        val forced = flags.apply(plain, 5, override)
        assertEquals(0xAAAAAA, forced.foreground)
        assertNull("the override has no background: the style inherits the default's", forced.background)
        assertEquals("Menlo", forced.fontName)
        assertEquals(14, forced.fontSize)
        assertEquals("bold forced on, italic kept", 3, forced.fontStyle)
        assertEquals("the Default Style keeps its own background", 0x222222, flags.apply(plain, 32, override).background)
        assertEquals(plain, flags.apply(plain, 5, null))
    }
}
