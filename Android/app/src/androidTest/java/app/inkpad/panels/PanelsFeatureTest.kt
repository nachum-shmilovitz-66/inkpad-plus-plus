package app.inkpad.panels

import app.inkpad.TestDocument
import app.inkpad.commands.CommandEntry
import app.inkpad.generated.Sci
import app.inkpad.onMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class PanelsFeatureTest {
    private val fixture = PanelsFixture()
    private val bench = fixture.bench
    private lateinit var panels: PanelsFeature

    private val source = "int alpha(void) {\n    return 1;\n}\n\nstatic void beta(int x) {\n    x++;\n}\n\nint gamma(int y) { return y; }\n"

    @Before fun setUp() {
        panels = fixture.feature()
    }

    @After fun tearDown() = fixture.close(panels)

    private fun open(name: String, text: String, language: String): TestDocument = onMain {
        bench.add(name, text, language).also { panels.onActiveDocument() }
    }

    private fun run(command: String) = onMain { bench.commands.perform("$command:#0") }

    private fun titles() = panels.functionList.rows.map { it.title }

    private fun awaitTitles(vararg expected: String) = await({ "titles ${expected.toList()}, got ${titles()}" }) {
        titles() == expected.toList()
    }

    @Test fun commandsHaveTheIosNamesAndShowChecks() {
        onMain {
            for (id in listOf("openFolderAsWorkspace:", "toggleWorkspace:", "toggleDocumentMap:", "toggleFunctionList:")) {
                assertTrue(id, bench.commands["$id#0"] != null)
            }
            bench.commands.perform("toggleDocumentMap:#0")
            val entries = panels.viewEntries().filterIsInstance<CommandEntry>()
            assertEquals(listOf(false, true, false), entries.map { it.isOn })
            assertEquals("true", bench.values["DocumentMapVisible"])
        }
    }

    @Test fun whatWasShownComesBack() {
        run("toggleFunctionList")
        run("toggleDocumentMap")
        val again = fixture.feature()
        assertEquals(setOf(Panel.FUNCTION_LIST, Panel.DOCUMENT_MAP), onMain { again.visible })
        onMain { bench.values["WorkspaceVisible"] = "true" }
        val third = fixture.feature()
        onMain {
            assertFalse("not without a folder", Panel.WORKSPACE in third.visible)
            again.release()
            third.release()
        }
    }

    @Test fun theFunctionListShowsFunctionsJumpsAndMarksTheCarets() {
        val document = open("code.c", source, "c")
        run("toggleFunctionList")
        awaitTitles("code.c", "alpha(void)", "beta(int x)", "gamma(int y)")
        onMain {
            panels.activate(panels.functionList.rows[2])
            assertEquals(source.indexOf("beta").toLong(), document.view.send(Sci.SCI_GETCURRENTPOS))
            panels.onNotification(document, app.inkpad.engine.EditorNotification(
                Sci.SCN_UPDATEUI, 0, 0, 0, 0, 0, 0, 0, 0, Sci.SC_UPDATE_SELECTION, 0,
            ))
            assertEquals("the caret's function", 2, panels.functionList.marked)
        }
    }

    @Test fun typingReadsTheFunctionsAgainAfterAPause() {
        val document = open("code.c", source, "c")
        run("toggleFunctionList")
        awaitTitles("code.c", "alpha(void)", "beta(int x)", "gamma(int y)")
        onMain { document.view.send(Sci.SCI_APPENDTEXT, 17L, "int delta(void) {}".substring(0, 17) + "}") }
        await({ "the new function, got ${titles()}" }) { "delta(void)" in titles() }
    }

    /** The pattern for C tries nearly every way to split a run of blanks: this file took a minute. */
    @Test fun aFileTheSearchGivesUpOnShowsWhatWasFoundAndIsReadOnce() {
        val document = open("blanks.c", "int alpha(void) {\n    return 1;\n}\n\nint" + " ".repeat(20_000) + "\n", "c")
        val other = open("plain.txt", "text", "normal")
        run("toggleFunctionList")
        fun shown(name: String): Long {
            val start = System.nanoTime()
            await({ "the list of $name, got ${titles()}" }) { !panels.isParsing && titles().firstOrNull() == name.takeIf { it != "plain.txt" } }
            return (System.nanoTime() - start) / 1_000_000
        }
        shown("plain.txt")
        onMain { bench.focus(document) }
        val first = shown("blanks.c")
        assertEquals(listOf("blanks.c", "alpha(void)"), onMain { titles() })
        assertTrue("$first ms", first in 900..6000)
        onMain { bench.focus(other) }
        shown("plain.txt")
        onMain { bench.focus(document) }
        val again = shown("blanks.c")
        assertTrue("nothing changed, so it isn't searched again: $again ms", again < 800)
        assertEquals(listOf("blanks.c", "alpha(void)"), onMain { titles() })
        onMain { document.view.setUtf8(source.toByteArray()) }
        awaitTitles("blanks.c", "alpha(void)", "beta(int x)", "gamma(int y)")
    }

    @Test fun theListFollowsTheActiveDocumentAndItsLanguage() {
        val first = open("code.c", source, "c")
        run("toggleFunctionList")
        awaitTitles("code.c", "alpha(void)", "beta(int x)", "gamma(int y)")
        open("plain.txt", "text", "normal")
        await({ "plain text has no parser" }) { titles().isEmpty() && !panels.isParsing }
        open("tool.py", "def one():\n    pass\n\nclass K:\n    def two(self):\n        pass\n", "python")
        awaitTitles("tool.py", "one()", "K", "two(self)")
        onMain { bench.focus(first) }
        awaitTitles("code.c", "alpha(void)", "beta(int x)", "gamma(int y)")
        run("toggleFunctionList")
        assertFalse(onMain { Panel.FUNCTION_LIST in panels.visible })
    }

    @Test fun theMapSharesTheTextAndScrollsTheEditor() {
        val text = (1..600).joinToString("\n") { "line $it" }
        val document = open("long.txt", text, "normal")
        run("toggleDocumentMap")
        onMain {
            val map = panels.map!!
            layOut(map, 72, 600)
            val view = map.view
            assertEquals(document.view.send(Sci.SCI_GETDOCPOINTER), view.send(Sci.SCI_GETDOCPOINTER))
            assertEquals(-10L, view.send(Sci.SCI_GETZOOM))
            assertFalse(view.isFocusable)
            assertEquals(0L, view.send(Sci.SCI_GETMARGINWIDTHN, 0L))
            assertEquals(document.view.send(Sci.SCI_STYLEGETFORE, 32L), view.send(Sci.SCI_STYLEGETFORE, 32L))
            map.sync()
            val band = map.band!!
            assertTrue(band.height > 0)
            map.moveEditor(500f)
            assertTrue(document.view.send(Sci.SCI_GETFIRSTVISIBLELINE) > 0)
            assertNotEquals(band.top, map.band!!.top)
            document.view.send(Sci.SCI_APPENDTEXT, 6L, "\nadded")
            assertEquals(document.view.length, view.length)
            assertFalse("looking changes nothing", view.send(Sci.SCI_GETSEARCHFLAGS) != 0L)
        }
    }

    @Test fun theMapFollowsTheActiveDocumentAndLetsItGo() {
        val first = open("a", "one", "normal")
        run("toggleDocumentMap")
        val second = open("b", "two", "normal")
        onMain {
            assertEquals(second.view.send(Sci.SCI_GETDOCPOINTER), panels.map!!.view.send(Sci.SCI_GETDOCPOINTER))
            bench.focus(first)
            assertEquals(first.view.send(Sci.SCI_GETDOCPOINTER), panels.map!!.view.send(Sci.SCI_GETDOCPOINTER))
            val map = panels.map!!
            // The document outlives the tab that closes under the map, and the map outlives it.
            second.view.release()
            first.view.release()
            assertEquals(3L, map.view.length)
            bench.commands.perform("toggleDocumentMap:#0")
            assertNull(panels.map)
            assertTrue(map.view.isReleased)
            bench.documents.removeAll { it.view.isReleased }
        }
    }

    @Test fun theMapDoesNotChangeTheDocumentsTabs() {
        val document = open("a.py", "x", "python")
        onMain { document.view.send(Sci.SCI_SETTABWIDTH, 7L) }
        run("toggleDocumentMap")
        assertEquals(7L, onMain { document.view.send(Sci.SCI_GETTABWIDTH) })
    }

    @Test fun inANarrowWindowTheTwoPanelsShareTheBottomAndBackCloses() {
        run("toggleFunctionList")
        onMain {
            bench.values["WorkspaceFolders"] = null
            panels.show(Panel.WORKSPACE)
            assertEquals(Panel.WORKSPACE, panels.bottomPanel)
            bench.commands.perform("toggleFunctionList:#0")
            assertEquals("brought forward, not closed", Panel.FUNCTION_LIST, panels.bottomPanel)
            assertEquals(setOf(Panel.FUNCTION_LIST, Panel.WORKSPACE), panels.visible)
            assertTrue(panels.onBack())
            assertEquals(Panel.WORKSPACE, panels.bottomPanel)
            assertTrue(panels.onBack())
            assertFalse(panels.onBack())
            fixture.narrow = false
            panels.show(Panel.FUNCTION_LIST)
            assertFalse("a wide window has nothing to go back from", panels.onBack())
        }
    }

    @Test fun sizesStayWithinBoundsAndAreRemembered() {
        onMain {
            panels.resizeLeft(10_000f)
            panels.resizeRight(-10_000f)
            panels.resizeBottom(10_000f, 300f)
            panels.saveSizes()
        }
        val again = fixture.feature()
        onMain {
            assertEquals(PanelsFeature.MAX_WIDTH, again.leftWidth)
            assertEquals(PanelsFeature.MIN_WIDTH, again.rightWidth)
            assertEquals(300f, again.bottomHeight)
        }
    }

    private fun layOut(map: DocumentMap, width: Int, height: Int) {
        val density = map.view.resources.displayMetrics.density
        fun exactly(units: Int) = android.view.View.MeasureSpec.makeMeasureSpec((units * density).toInt(), android.view.View.MeasureSpec.EXACTLY)
        map.view.measure(exactly(width), exactly(height))
        map.view.layout(0, 0, map.view.measuredWidth, map.view.measuredHeight)
    }
}
