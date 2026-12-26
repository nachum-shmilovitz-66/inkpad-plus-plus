package app.inkpad.core

import app.inkpad.generated.Sci
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The table behind upstream's defineDocType; its effect on Scintilla is tested on a device. */
class LexerRecipeTest {
    private fun recipe(language: String) = LexerRecipe.recipe(language)

    private fun property(language: String, key: String) = recipe(language).allProperties.firstOrNull { it.first == key }?.second

    @Test
    fun htmlAndPhpShareTheEmbeddedSetup() {
        val html = recipe("html")
        for (name in listOf("php", "asp", "jsp")) assertEquals(html, recipe(name))
        assertEquals("hypertext", html.lexer)
        assertEquals(LexerRecipe.Words("javascript", 0), html.keywordSets!![1])
        assertEquals(LexerRecipe.Words("php", 0), html.keywordSets[4])
        assertEquals(
            listOf(Sci.SCE_H_TAG, Sci.SCE_H_ATTRIBUTE, Sci.SCE_HJ_WORD, Sci.SCE_HPHP_WORD, Sci.SCE_HB_WORD),
            html.substyles.map { it.base },
        )
        assertEquals(listOf("html", "javascript", "php", "asp"), html.embeddedStyles)
        assertTrue(Sci.SCE_HJ_DEFAULT in html.eolFilled)
        assertEquals("1", property("html", "fold.html"))
    }

    @Test
    fun theCFamily() {
        assertEquals("1", property("cpp", "fold.preprocessor"))
        assertEquals("0", property("cpp", "lexer.cpp.track.preprocessor"))
        assertEquals(listOf(LexerRecipe.Substyles(Sci.SCE_C_IDENTIFIER, 8, null, 9)), recipe("cpp").substyles)
        assertEquals(LexerRecipe.Words("cpp", 3), recipe("c").keywordSets!![2])
        assertEquals(LexerRecipe.Words(null, 3), recipe("rc").keywordSets!![2])
        assertEquals("1", property("go", "lexer.cpp.backquoted.strings"))
        assertEquals("2", property("javascript.js", "lexer.cpp.backquoted.strings"))
        assertEquals(setOf(0, 1, 2), recipe("typescript").keywordSets!!.keys)
        assertEquals(LexerRecipe.Words(null, 3), recipe("objc").keywordSets!![4])
    }

    @Test
    fun otherLanguages() {
        assertEquals("1", property("sql", "sql.backslash.escapes"))
        assertEquals("1", property("json5", "lexer.json.allow.comments"))
        assertNull(property("json", "lexer.json.allow.comments"))
        assertEquals("1", property("python", "fold.quotes.python"))
        assertNull(property("tcl", "fold"))
        assertEquals(LexerRecipe.Words(null, 2), recipe("tcl").keywordSets!![1])
        assertEquals(LexerRecipe.Words(null, 1), recipe("tcl").keywordSets!![2])
        assertEquals("1", property("bash", "fold"))
        assertEquals("0", property("xml", "lexer.xml.allow.scripts"))
        assertEquals(setOf(0, 1, 4, 6), recipe("css").keywordSets!!.keys)
        assertEquals((0..7).toSet(), recipe("lua").keywordSets!!.keys)
        assertTrue(recipe("ini").keywordSets!!.isEmpty())
        assertEquals(listOf(Sci.SCE_PROPS_SECTION), recipe("props").eolFilled)
        assertEquals("1", property("baanc", "fold.baan.sections"))
    }

    @Test
    fun anUnlistedLanguageGetsEveryClassAndTheCommonFolding() {
        val unknown = recipe("nfo")
        assertNull(unknown.keywordSets)
        assertEquals(LexerRecipe.common, unknown.allProperties)
    }

    @Test
    fun indentGuidesAndFoldMargin() {
        assertTrue("python" in LexerRecipe.lookForwardIndentGuides)
        assertTrue("sql" !in LexerRecipe.lookForwardIndentGuides)
        assertTrue("batch" in LexerRecipe.noFoldMargin)
        assertTrue("sql" !in LexerRecipe.noFoldMargin)
    }
}
