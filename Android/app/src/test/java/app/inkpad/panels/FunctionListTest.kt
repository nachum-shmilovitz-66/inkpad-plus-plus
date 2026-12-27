package app.inkpad.panels

import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The parser's rules, with Java's regex in the engine's place; upstream's fixtures are compared on the device. */
class FunctionListTest {
    private class PlainText(private val content: String) : SearchText {
        override val length = content.length
        override fun search(pattern: String, from: Int, to: Int): Span? {
            val options = setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL, RegexOption.MULTILINE)
            val match = Regex(pattern, options).find(content.substring(0, to), from) ?: return null
            return Span(match.range.first, match.range.last + 1)
        }

        override fun text(from: Int, to: Int) = content.substring(from, to)
    }

    private val folder = File(System.getProperty("inkpad.repository"), "vendor/upstream/PowerEditor/installer/functionList")

    private fun definition(name: String) = FunctionParserDefinition.parse(File(folder, "$name.xml").readBytes())

    private fun parse(text: String, definition: FunctionParserDefinition) =
        runBlocking { FunctionListParser(PlainText(text), definition).parse() }

    private fun unit(comment: String? = null) =
        FunctionParserDefinition("t", comment, FunctionParserDefinition.Function("^def \\w+", listOf("\\w+$"), emptyList()), null)

    @Test
    fun parserDefinitions() {
        val cpp = definition("cpp")!!
        assertEquals("cplusplus_syntax", cpp.id)
        assertNotNull("C++ is a mixed parser", cpp.classRange)
        assertNotNull(cpp.function)
        assertEquals("javascript_function", definition("javascript.js")!!.id)
        assertEquals("functionList/javascript.js.xml", FunctionParserDefinition.fileName("javascript"))
        assertEquals("functionList/python.xml", FunctionParserDefinition.fileName("python"))
        assertNull(FunctionParserDefinition.parse("<NotepadPlus/>".toByteArray()))
        assertNull(FunctionParserDefinition.parse("not xml <".toByteArray()))
        assertNull("no entities", FunctionParserDefinition.parse("<!DOCTYPE a []><a/>".toByteArray()))
    }

    @Test
    fun everyShippedParserLoads() {
        val failed = folder.listFiles { file -> file.extension == "xml" && file.name != "overrideMap.xml" }!!
            .filter { FunctionParserDefinition.parse(it.readBytes()) == null }.map { it.name }
        assertEquals(emptyList<String>(), failed)
    }

    @Test
    fun lineBreaksInExpressionsSurviveTheXmlParser() {
        val xml = "<NotepadPlus><functionList><parser id=\"x\"><function mainExpr=\"(?x) # note\n  def\"/></parser></functionList></NotepadPlus>"
        assertEquals("(?x) # note\n  def", FunctionParserDefinition.parse(xml.toByteArray())!!.function!!.mainExpr)
    }

    @Test
    fun functionsOutsideCommentsAreFoundByName() {
        val text = "def one\n\n/*\ndef hidden\n*/\ndef two\n\n"
        val found = parse(text, unit("/\\*.*?\\*/"))
        assertEquals(listOf("one", "two"), found.map { it.name })
        assertEquals(text.indexOf("two"), found[1].position)
    }

    @Test
    fun aMatchEndingAtTheRangesEndIsDropped() {
        assertEquals(listOf("one"), parse("def one\ndef two", unit()).map { it.name })
    }

    @Test
    fun classBodiesAreBraceMatchedAndTheRestIsReadOutside() {
        val definition = FunctionParserDefinition(
            "t", null, FunctionParserDefinition.Function("fun \\w+", listOf("\\w+$"), emptyList()),
            FunctionParserDefinition.ClassRange(
                "class \\w+\\s*\\{", "\\{", "\\}", listOf("\\w+(?=\\s*\\{)"),
                FunctionParserDefinition.Function("fun \\w+", listOf("\\w+$"), emptyList()),
            ),
        )
        val found = parse("class A { fun inner() { } fun other() { } }\nfun outer()\n", definition)
        assertEquals(listOf("A" to "inner", "A" to "other", "" to "outer"), found.map { it.className to it.name })
    }

    /** The engine gives a search up that takes too long. */
    @Test
    fun whatWasFoundBeforeASearchGaveUpIsKept() {
        val plain = PlainText("def one\ndef two\ndef three\ndef four\n")
        var searches = 0
        val text = object : SearchText by plain {
            override fun search(pattern: String, from: Int, to: Int): Span? {
                if (from > plain.text(0, plain.length).indexOf("def two")) throw SearchGaveUpException()
                searches++
                return plain.search(pattern, from, to)
            }
        }
        val function = FunctionParserDefinition.Function("^def \\w+", emptyList(), emptyList())
        val parser = FunctionListParser(text, FunctionParserDefinition("t", null, function, null))
        assertEquals(listOf("def one", "def two"), runBlocking { parser.parse() }.map { it.name })
        assertTrue(parser.gaveUp)
        assertEquals("no search after the one that gave up", 2, searches)
        val easy = FunctionListParser(plain, unit())
        assertEquals(4, runBlocking { easy.parse() }.size)
        assertEquals(false, easy.gaveUp)
    }

    @Test
    fun treeSortingAndSearch() {
        val entries = listOf(
            FunctionEntry("zeta", "", 10), FunctionEntry("beta", "K", 5), FunctionEntry("Alpha", "", 30), FunctionEntry("gamma", "K", 1),
        )
        val tree = FunctionTree.from("f", entries)
        assertEquals("K holds both of its methods", 3, tree.items.size)
        assertEquals(listOf("Alpha", "beta", "gamma", "zeta"), tree.sorted(true).leaves.map { it.name })
        val byPosition = tree.sorted(false).leaves.map { it.name }
        assertEquals("class K sorts by its first method's position", listOf("gamma", "beta", "zeta", "Alpha"), byPosition)
        assertEquals("flat, ignoring case", listOf("zeta", "beta"), tree.filtered("ET").leaves.map { it.name })
        assertTrue(tree.filtered("nothing").items.isEmpty())
    }
}
