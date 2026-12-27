package app.inkpad.search

import androidx.test.ext.junit.runners.AndroidJUnit4
import app.inkpad.TestDocument
import app.inkpad.TestWorkbench
import app.inkpad.commands.CommandEntry
import app.inkpad.commands.MenuEntry
import app.inkpad.commands.SubmenuEntry
import app.inkpad.commands.commandId
import app.inkpad.engine.EditorNotification
import app.inkpad.engine.MarkIndicator
import app.inkpad.generated.Sci
import app.inkpad.instrumentation
import app.inkpad.onMain
import app.inkpad.workbenchTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

class TestClipboard : SearchClipboard {
    var text: String? = null
    var isFull = false
    override fun copy(text: String): Boolean {
        if (!isFull) this.text = text
        return !isFull
    }
    override fun paste() = text
}

fun TestWorkbench.searchFeature(tree: FileTree? = null, clipboard: SearchClipboard = TestClipboard()): SearchFeature {
    val search = SearchFeature(
        this, pickFolder = {}, save = { true }, treeFor = { tree }, folderName = { "folder" }, clipboard = clipboard,
    )
    search.register(commands)
    feature = search
    return search
}

private fun TestWorkbench.run(action: String, tag: Int = 0) = commands.perform(commandId(action, tag))
private val TestWorkbench.document get() = active as TestDocument
private fun TestWorkbench.text(value: String) {
    document.text = value
}

@RunWith(AndroidJUnit4::class)
class SearchFeatureTest {
    private fun ids(entries: List<MenuEntry>): List<String> = entries.flatMap {
        when (it) {
            is CommandEntry -> listOf(it.id)
            is SubmenuEntry -> ids(it.entries())
            else -> emptyList()
        }
    }

    @Test fun everyMenuEntryIsARegisteredCommand() = workbenchTest {
        val search = searchFeature()
        val all = ids(search.menu())
        assertEquals(59, all.size)
        assertEquals(all.size, all.toSet().size)
        for (id in all) assertNotNull(id, commands[id])
        search.release()
    }

    @Test fun findShowsThePanelSeededWithTheWordAtTheCaret() = workbenchTest {
        val search = searchFeature()
        text("alpha beta alpha")
        active.view.ask(Sci.SCI_SETSEL, 7, 7)
        run("showFindPanel:")
        assertTrue(search.find.isShown)
        assertEquals("beta", search.find.findText)
        assertTrue(search.onBack())
        assertFalse(search.find.isShown)
        assertFalse(search.onBack())
    }

    @Test fun findNextReportsWrapAndFailureInUpstreamsWords() = workbenchTest {
        val search = searchFeature()
        val find = search.find
        text("alpha beta")
        find.findText = "alpha"
        find.run(SearchMacroStep.Operation.FIND_NEXT)
        assertEquals(null, find.status)
        find.run(SearchMacroStep.Operation.FIND_NEXT)
        assertEquals("Find: Reached document end, first occurrence from the top found.", context.resolve(find.status!!.text))
        find.findText = "gamma"
        find.change { it.copy(matchCase = true) }
        find.run(SearchMacroStep.Operation.FIND_NEXT)
        assertEquals("Find: Can't find the text \"gamma\" in entire file", context.resolve(find.status!!.text))
        assertNotNull(find.hint)
        assertEquals(1, beeps)
        assertEquals(listOf("gamma", "alpha"), find.findHistory.items)
    }

    @Test fun countsAndReplacesAllWithTheDesktopsMessages() = workbenchTest {
        val find = searchFeature().find
        text("a a a")
        find.findText = "a"
        find.run(SearchMacroStep.Operation.COUNT)
        assertEquals("Count: 3 matches in entire file", context.resolve(find.status!!.text))
        find.replaceText = "b"
        find.run(SearchMacroStep.Operation.REPLACE_ALL)
        assertEquals("Replace All: 3 occurrences were replaced in entire file", context.resolve(find.status!!.text))
        assertEquals("b b b", document.text)
        document.isReadOnly = true
        find.findText = "b"
        find.run(SearchMacroStep.Operation.REPLACE_ALL)
        assertEquals("Replace All: Cannot replace text. The current document is read only", context.resolve(find.status!!.text))
    }

    @Test fun findAllFillsTheResultsPanelAndSteppingSelectsInTheDocument() = workbenchTest {
        val search = searchFeature()
        val first = document
        text("x\nmore x x")
        val second = add("second", "x")
        focus(first)
        search.find.findText = "x"
        search.find.isShown = true
        search.find.run(SearchMacroStep.Operation.FIND_ALL_IN_OPENED)
        val results = search.results
        assertTrue(results.isShown)
        assertFalse("the dialog closes, as upstream's", search.find.isShown)
        assertEquals("Search results - (4 hits)", results.title)
        val pane = String(results.view.utf8())
        assertEquals(
            "Search \"x\" (4 hits in 2 files of 2 searched) [Normal]\r\n  new 1 (3 hits)\r\n\tLine 1: x\r\n\tLine 2: more x x\r\n" +
                "  second (1 hit)\r\n\tLine 1: x\r\n",
            pane,
        )
        assertEquals(SearchResultsPane.HIT_STYLE, results.view.ask(Sci.SCI_GETSTYLEAT, results.view.ask(Sci.SCI_POSITIONFROMLINE, 2) + 9).toInt())
        run("nextSearchResult:")
        assertEquals(first, active)
        assertEquals("x", first.view.text(first.view.selectionStart, first.view.selectionEnd))
        run("previousSearchResult:")
        assertEquals("the last hit is in the other document", second, active)
        results.activate(3)
        assertEquals(first, active)
        assertEquals(7L, first.view.selectionStart)
        results.view.ask(Sci.SCI_GOTOLINE, 2)
        results.removeCurrent()
        assertEquals(2, results.model.blocks[0].files[0].hits.size + results.model.blocks[0].files[1].hits.size)
        results.clearAll()
        assertEquals("Search results", results.title)
        search.release()
    }

    @Test fun replaceAllInOpenedDocumentsAsksFirst() = workbenchTest {
        val find = searchFeature().find
        val first = document
        text("a")
        val second = add("second", "a a")
        second.isReadOnly = false
        find.findText = "a"
        find.replaceText = "b"
        find.run(SearchMacroStep.Operation.REPLACE_ALL_IN_OPENED)
        assertEquals("the safe answer changes nothing", "a", first.text)
        answer = { _, _ -> 0 }
        find.run(SearchMacroStep.Operation.REPLACE_ALL_IN_OPENED)
        assertEquals(listOf("b", "b b"), listOf(first.text, second.text))
        assertEquals("Replace in Opened Files: 3 occurrences were replaced.", context.resolve(find.status!!.text))
    }

    @Test fun recordedStepsReplayWithTheirOwnFields() = workbenchTest {
        val search = searchFeature()
        val recorded = mutableListOf<SearchMacroStep>()
        search.record = { step, run ->
            recorded += step
            run()
        }
        text("a a")
        search.find.findText = "a"
        search.find.replaceText = "c"
        search.find.run(SearchMacroStep.Operation.REPLACE_ALL)
        text("a a")
        search.find.findText = "other"
        var done = false
        search.find.perform(recorded.single()) { done = it }
        assertTrue(done)
        assertEquals("c c", document.text)
        assertEquals("other", search.find.findText)
        assertEquals(1, recorded.size)
    }

    @Test fun optionsAndHistorySurviveARestart() = workbenchTest {
        val search = searchFeature()
        search.find.change { it.copy(mode = SearchMode.REGEX, inSelection = true) }
        text("a")
        search.find.findText = "a"
        search.find.run(SearchMacroStep.Operation.COUNT)
        val again = searchFeature().find
        assertEquals(SearchMode.REGEX, again.options.mode)
        assertFalse(again.options.inSelection)
        assertEquals(listOf("a"), again.findHistory.items)
    }

    @Test fun bookmarkCommandsAndTheMarginTap() = workbenchTest {
        val clipboard = TestClipboard()
        val search = searchFeature(clipboard = clipboard)
        text("a\nb\nc")
        val tap = EditorNotification(
            code = Sci.SCN_MARGINCLICK, position = 2, character = 0, modifiers = 0, modificationType = 0, length = 0, linesAdded = 0, line = 0,
            margin = 1, updated = 0, message = 0, wParam = 0, lParam = 0, text = null,
        )
        search.onNotification(document, tap)
        assertEquals(listOf(1L), Marker(active.view).bookmarkedLines)
        run("copyBookmarkedLines:")
        assertEquals("b\n", clipboard.text)
        document.isReadOnly = true
        run("cutBookmarkedLines:")
        assertEquals("a\nb\nc", document.text)
        assertEquals(1, beeps)
        document.isReadOnly = false
        clipboard.isFull = true
        run("cutBookmarkedLines:")
        assertEquals("what the clipboard refused stays", "a\nb\nc", document.text)
        clipboard.isFull = false
        run("cutBookmarkedLines:")
        assertEquals("a\nc", document.text)
    }

    @Test fun styleCommandsCopyWhatTheyStyled() = workbenchTest {
        val clipboard = TestClipboard()
        searchFeature(clipboard = clipboard)
        text("one two one")
        active.view.ask(Sci.SCI_SETSEL, 0, 3)
        run("styleAllOccurrences:", 2)
        run("copyStyledText:", 5)
        assertEquals("one\r\none\r\n", clipboard.text)
        run("jumpDown:", 2)
        assertEquals(8L, active.view.selectionStart)
        run("clearStyle:", 5)
        clipboard.text = null
        run("copyStyledText:", 2)
        assertEquals(null, clipboard.text)
    }

    @Test fun incrementalSearchCountsAsYouType() = workbenchTest {
        val search = searchFeature()
        text("ab ab ab")
        run("showIncrementalSearch:")
        search.incremental.type("ab")
        assertEquals("1/3", context.resolve(search.incremental.status!!))
        search.incremental.next()
        assertEquals("2/3", context.resolve(search.incremental.status!!))
        search.incremental.type("abz")
        assertTrue(search.incremental.isNotFound)
        assertTrue(search.onBack())
    }

    @Test fun tooManyMatchesAreNotCounted() = workbenchTest {
        val search = searchFeature()
        text("x".repeat(IncrementalSearch.LIMIT))
        search.incremental.type("x")
        assertEquals("1/10,000", context.resolve(search.incremental.status!!))
        text("x".repeat(30_000))
        search.incremental.toggleHighlightAll()
        active.view.ask(Sci.SCI_SETSEL, 0, 0)
        search.incremental.type("x")
        assertEquals("1/10,000+", context.resolve(search.incremental.status!!))
        active.view.ask(Sci.SCI_SETSEL, 20_000, 20_000)
        search.incremental.type("x")
        assertEquals("10,000+", context.resolve(search.incremental.status!!))
        val marked = Marker(active.view).ranges(MarkIndicator.INCREMENTAL).single()
        assertTrue("$marked", marked.start in 1..19_000 && marked.end in 21_000..29_999)
        search.release()
    }

    private val hard = "x x " + "a".repeat(60)

    /** Boost gives up at the row of a's, after two matches. */
    private fun SearchFeature.isGivenUp(operation: SearchMacroStep.Operation): String {
        find.findText = "x|(a+)+b"
        find.replaceText = "y"
        find.change { it.copy(mode = SearchMode.REGEX) }
        find.run(operation)
        return find.status?.text?.let(instrumentation.targetContext::resolve).orEmpty()
    }

    @Test fun aSearchThatIsGivenUpSaysSo() = workbenchTest {
        val search = searchFeature()
        val givenUp = "Find: The search was given up. The expression takes too long for this text."
        text(hard)
        active.view.ask(Sci.SCI_SETSEL, 4, 4)
        for (operation in listOf(
            SearchMacroStep.Operation.FIND_NEXT, SearchMacroStep.Operation.REPLACE,
            SearchMacroStep.Operation.COUNT, SearchMacroStep.Operation.MARK_ALL,
            SearchMacroStep.Operation.FIND_ALL_IN_CURRENT, SearchMacroStep.Operation.FIND_ALL_IN_OPENED,
        )) {
            search.find.change { it.copy(wrapAround = false) }
            assertEquals(operation.name, givenUp, search.isGivenUp(operation))
        }
        assertEquals(hard, document.text)
        search.release()
    }

    @Test fun aReplaceAllThatIsGivenUpChangesNothing() = workbenchTest {
        val search = searchFeature()
        val nothing = "Replace All: Nothing was replaced. The expression takes too long for this text."
        text(hard)
        assertEquals(nothing, search.isGivenUp(SearchMacroStep.Operation.REPLACE_ALL))
        assertEquals(hard, document.text)
        assertFalse(document.isModified)
        // Inside a macro's undo step, what came before it stays.
        val view = document.view
        view.ask(Sci.SCI_BEGINUNDOACTION)
        view.send(Sci.SCI_INSERTTEXT, 0, "x")
        var done: Boolean? = null
        search.find.perform(search.find.step(SearchMacroStep.Operation.REPLACE_ALL)) { done = it }
        view.ask(Sci.SCI_ENDUNDOACTION)
        assertEquals("a macro ends here", false, done)
        assertEquals("x$hard", document.text)
        view.ask(Sci.SCI_UNDO)
        assertEquals(hard, document.text)
        answer = { _, _ -> 0 }
        assertEquals(nothing, search.isGivenUp(SearchMacroStep.Operation.REPLACE_ALL_IN_OPENED))
        assertEquals(hard, document.text)
        // The other documents are replaced, and the one that is not is named.
        val first = document
        val other = add("b.txt", "x")
        search.isGivenUp(SearchMacroStep.Operation.REPLACE_ALL_IN_OPENED)
        assertEquals("y", other.text)
        assertEquals(hard, first.text)
        assertTrue(messages.single().second.endsWith(":\n" + first.name))
        search.release()
    }

    @Test fun aSearchWithTooLittleMemoryEndsWithAMessage() = workbenchTest {
        var told = 0
        commands.onOutOfMemory = { told++ }
        text("x")
        val failing: (SearchResultsBlock) -> Unit = { throw OutOfMemoryError() }
        val find = FindReplaceModel(this, ResourceTexts(context), failing, { null }, { it }, { true }, TestClipboard())
        find.findText = "x"
        var done: Boolean? = null
        find.perform(find.step(SearchMacroStep.Operation.FIND_ALL_IN_CURRENT)) { done = it }
        assertEquals("a macro ends here", false, done)
        assertEquals(1, told)
    }

    @Test fun goToMovesTheCaret() = workbenchTest {
        val search = searchFeature()
        text("a\nb\nc")
        run("showGoTo:")
        assertEquals(3L, search.goTo.maximum)
        search.goTo.text = "3"
        search.goTo.go()
        assertFalse(search.goTo.isShown)
        assertEquals(4L, active.view.selectionStart)
    }

    @Test fun findInFilesRunsInTheBackgroundAndReports() {
        val tree = MemoryTree(mapOf("a.txt" to "x".toByteArray()))
        val bench = onMain { TestWorkbench() }
        try {
            val search = onMain { bench.searchFeature(tree) }
            var done = false
            onMain {
                search.find.findText = "x"
                search.find.replaceText = "y"
                search.find.run(SearchMacroStep.Operation.FIND_IN_FILES)
                assertEquals("Find in Files: choose a folder.", bench.context.resolve(search.find.status!!.text))
                search.find.directory = "content://app.inkpad.memory/tree"
                bench.answer = { _, _ -> 0 }
                search.find.perform(search.find.step(SearchMacroStep.Operation.REPLACE_IN_FILES)) { done = it }
            }
            val end = System.currentTimeMillis() + 10_000
            while (!onMain { done } && System.currentTimeMillis() < end) Thread.sleep(20)
            onMain {
                assertTrue(done)
                assertEquals("y", tree.text("a.txt"))
                assertEquals("Replace in Files: 1 occurrence was replaced.", bench.context.resolve(search.find.status!!.text))
                assertFalse(search.find.isRunning)
                search.release()
            }
        } finally {
            onMain { bench.close() }
        }
    }
}
