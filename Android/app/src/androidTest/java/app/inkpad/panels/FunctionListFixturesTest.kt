package app.inkpad.panels

import app.inkpad.EditorHost
import app.inkpad.core.TextFile
import app.inkpad.editorTest
import app.inkpad.engine.Uchardet
import app.inkpad.instrumentation
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Test

/** The parsers on the engine's Boost regex, checked against upstream's own function list test files. */
class FunctionListFixturesTest {
    private val assets = instrumentation.context.assets

    private fun bytes(path: String) = assets.open(path).use { it.readBytes() }

    /** The export format of upstream's function list tests. */
    private fun json(tree: FunctionTree): JsonElement = buildJsonObject {
        put("root", tree.root)
        val leaves = tree.items.filterIsInstance<FunctionTree.Leaf>().map { JsonPrimitive(it.entry.name) }
        val nodes = tree.items.filterIsInstance<FunctionTree.Node>()
        if (leaves.isNotEmpty()) put("leaves", buildJsonArray { leaves.forEach { add(it) } })
        if (nodes.isNotEmpty()) {
            put("nodes", buildJsonArray {
                for (node in nodes) {
                    add(buildJsonObject {
                        put("name", node.name)
                        put("leaves", buildJsonArray { node.leaves.forEach { add(JsonPrimitive(it.name)) } })
                    })
                }
            })
        }
    }

    private fun EditorHost.compare(parsers: FunctionParsers, language: String): Boolean {
        val folder = "functionList/$language"
        val expectedText = String(bytes("$folder/unitTest.expected.result"))
        // upstream made the expected results from a Windows checkout, where these files have CRLF
        // line endings, except those whose results show a bare "\n" (nim). This checkout has LF.
        val lfOnly = "\\n" in expectedText && "\\r\\n" !in expectedText
        val names = assets.list(folder)!!.toList()
        val source = names.firstOrNull { it == "unitTest" } ?: names.first { it.equals("unitTest", ignoreCase = true) }
        val lf = String(bytes("$folder/$source")).replace("\r\n", "\n")
        val data = (if (lfOnly) lf else lf.replace("\n", "\r\n")).toByteArray()
        view.setUtf8(TextFile.decode(data, Uchardet).utf8)
        val definition = parsers.forLanguage(language) ?: return false
        val entries = runBlocking { FunctionListParser(EditorSearchText(view), definition).parse() }
        return json(FunctionTree.from("unitTest", entries)) == Json.parseToJsonElement(expectedText)
    }

    @Test
    fun everyUpstreamFixtureMatches() = editorTest {
        val parsers = FunctionParsers(instrumentation.targetContext.assets)
        val languages = listOf(
            "ada", "asm", "autoit", "bash", "batch", "c", "cpp", "cs", "css", "d", "fortran", "fortran77", "gdscript", "haskell",
            "hollywood", "ini", "inno", "java", "javascript", "latex", "lua", "makefile", "nim", "nsis", "pascal", "perl", "php",
            "powershell", "python", "raku", "ruby", "rust", "sas", "sql", "tex", "toml", "typescript", "vb", "vhdl", "xml",
        )
        assertEquals(40, languages.size)
        assertEquals("fixtures whose tree differs from upstream's", emptyList<String>(), languages.filterNot { compare(parsers, it) })
    }

    @Test
    fun theEditorsOwnSearchStaysAsItWas() = editorTest {
        text = "int alpha(void) {\n}\n"
        view.send(app.inkpad.generated.Sci.SCI_SETTARGETRANGE, 2, 5)
        view.send(app.inkpad.generated.Sci.SCI_SETSEARCHFLAGS, app.inkpad.generated.Sci.SCFIND_MATCHCASE, 0)
        assertEquals(Span(4, 9), EditorSearchText(view).search("ALPHA", 0, 20))
        assertEquals(2, view.send(app.inkpad.generated.Sci.SCI_GETTARGETSTART, 0, 0))
        assertEquals(5, view.send(app.inkpad.generated.Sci.SCI_GETTARGETEND, 0, 0))
        assertEquals(app.inkpad.generated.Sci.SCFIND_MATCHCASE, view.send(app.inkpad.generated.Sci.SCI_GETSEARCHFLAGS, 0, 0))
    }
}
