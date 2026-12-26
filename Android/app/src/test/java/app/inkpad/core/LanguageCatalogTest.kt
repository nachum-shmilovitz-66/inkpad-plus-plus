package app.inkpad.core

import app.inkpad.generated.languageTable
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** langs.model.xml parsing and upstream's getLangFromExt order. */
class LanguageCatalogTest {
    /** Only languages of upstream's own table are accepted. "inc" is deliberately claimed twice, cpp first. */
    private val fixture = """<?xml version="1.0" encoding="UTF-8" ?>
<NotepadPlus>
  <Languages>
    <Language name="cpp" ext="cpp hpp inc" commentLine="//" commentStart="/*" commentEnd="*/">
      <Keywords name="instre1">if else while</Keywords>
      <Keywords name="type1">int char</Keywords>
      <Keywords name="substyle1">not a keyword set</Keywords>
    </Language>
    <Language name="php" ext="php inc" commentLine="//" />
    <Language name="python" ext="py" commentLine="#" tabSettings="132" backspaceUnindent="yes" />
    <Language name="makefile" ext="mk" tabSettings="-1" />
    <Language name="cmake" ext="cmake" />
    <Language name="definitely-not-an-upstream-language" ext="zzz" />
  </Languages>
</NotepadPlus>"""

    private val catalog = LanguageCatalog(fixture.toByteArray())

    private fun language(name: String) = catalog.language(name, emptyMap<String, List<String>>()).name

    @Test
    fun extensionPicksTheLanguageIgnoringCase() {
        assertEquals("cpp", language("main.cpp"))
        assertEquals("cpp", language("MAIN.CPP"))
        assertEquals("cpp", language("Main.Hpp"))
        assertEquals("python", language("script.py"))
        assertEquals("cpp", language("shared.inc"))
    }

    @Test
    fun unknownAndMissingExtensionsArePlainText() {
        for (name in listOf("notes.unheardof", "README", ".py", "thing.zzz", "a.")) assertEquals(name, "normal", language(name))
        assertEquals("normal", catalog.language(null, emptyMap()).name)
        assertNull(catalog.languages["definitely-not-an-upstream-language"])
    }

    @Test
    fun specialFileNamesBeatTheExtensionList() {
        assertEquals("makefile", language("Makefile"))
        assertEquals("makefile", language("GNUmakefile"))
        assertEquals("cmake", language("CMakeLists.txt"))
    }

    @Test
    fun userExtensionsComeFirst() {
        val user = mapOf("python" to listOf("inc", "zz"), "nothing" to listOf("cpp"))
        assertEquals("python", catalog.language("a.inc", user).name)
        assertEquals("python", catalog.language("a.zz", user).name)
        assertEquals("cpp", catalog.language("a.cpp", user).name)
    }

    @Test
    fun theFirstLineDecidesOnlyForPlainText() {
        val script = "#!/bin/sh\necho hi\n".toByteArray()
        assertEquals("bash", catalog.language("run", script, emptyMap()).name)
        assertEquals("python", catalog.language("a.py", "<?xml ?>".toByteArray(), emptyMap()).name)
        assertEquals("normal", catalog.language("notes", "hello there".toByteArray(), emptyMap()).name)
    }

    @Test
    fun definitionsAreParsed() {
        val cpp = catalog.languages.getValue("cpp")
        assertEquals("if else while", cpp.keywords[0])
        assertEquals("int char", cpp.keywords[2])
        assertEquals(3, cpp.keywords.size)
        assertEquals(listOf("cpp", "hpp", "inc"), cpp.extensions)
        assertEquals(listOf("//", "/*", "*/"), listOf(cpp.commentLine, cpp.commentStart, cpp.commentEnd))
        assertNull(cpp.tabSettings)
        val python = catalog.languages.getValue("python")
        assertNull(python.commentStart)
        assertEquals(132, python.tabSettings)
        assertTrue(python.backspaceUnindent)
        assertNull(catalog.languages.getValue("makefile").tabSettings)
    }

    @Test
    fun aMissingOrBrokenFileLeavesAnEmptyCatalog() {
        assertTrue(LanguageCatalog(null as ByteArray?).languages.isEmpty())
        assertTrue(LanguageCatalog("<broken".toByteArray()).languages.isEmpty())
        assertTrue(LanguageCatalog("<!DOCTYPE x><NotepadPlus/>".toByteArray()).languages.isEmpty())
        assertEquals("cpp", LanguageCatalog(null as ByteArray?).language("cpp")?.name)
        assertNull(catalog.language("no such language"))
    }

    @Test
    fun keywordClassNames() {
        assertEquals(
            listOf(0, 1, 2, 8, 0, 8, 9, 16),
            listOf("instre1", "instre2", "type1", "type7", "0", "8", "substyle1", "substyle8").map(::keywordClassIndex),
        )
        for (name in listOf("9", "substyle9", "nonsense")) assertNull(name, keywordClassIndex(name))
    }

    @Test
    fun theLanguageTableIsWellFormed() {
        assertEquals("normal", languageTable.first().name)
        assertEquals("c", languageTable[2].name)
        assertEquals(languageTable.size, languageTable.map { it.name }.toSet().size)
        assertTrue(languageTable.all { it.name.isNotEmpty() && it.lexer.isNotEmpty() && it.langType.startsWith("L_") })
    }

    @Test
    fun theRealLangsModelXml() {
        val real = TestData.langs.inputStream().use { LanguageCatalog(it) }
        assertTrue(real.languages.size > 50)
        assertEquals("python", real.language("a.py", emptyMap()).name)
        assertEquals("cpp", real.language("a.cpp", emptyMap()).name)
        assertEquals("xml", real.language("a.xml", emptyMap()).lexer)
        assertEquals("makefile", real.language("Makefile", emptyMap()).name)
        assertTrue(real.languages.getValue("cpp").keywords.isNotEmpty())
    }
}
