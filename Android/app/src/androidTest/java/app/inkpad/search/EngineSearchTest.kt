package app.inkpad.search

import app.inkpad.EditorHost
import app.inkpad.editorTest
import app.inkpad.engine.MarkIndicator
import app.inkpad.generated.Sci
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import androidx.test.ext.junit.runners.AndroidJUnit4

private fun EditorHost.select(start: Long, end: Long = start) = view.ask(Sci.SCI_SETSEL, start, end)
private fun EditorHost.selected() = view.selectionStart to view.selectionEnd
private val regex = SearchOptions(mode = SearchMode.REGEX)

@RunWith(AndroidJUnit4::class)
class EngineSearchTest {
    @Test fun findNextWrapsAround() = editorTest {
        text = "one two one"
        val engine = SearchEngine(view)
        assertEquals(SearchEngine.Outcome.Found(Span(0, 3)), engine.findNext("one", SearchOptions()))
        assertEquals(SearchEngine.Outcome.Found(Span(8, 11)), engine.findNext("one", SearchOptions()))
        assertEquals(SearchEngine.Outcome.Found(Span(0, 3), wrapped = true), engine.findNext("one", SearchOptions()))
        assertEquals(0L to 3L, selected())
    }

    @Test fun backwardAndWithoutWrap() = editorTest {
        // Like upstream, a search upwards from a bare caret starts one byte before it: hence the trailing space.
        text = "one two one "
        val engine = SearchEngine(view)
        select(12)
        val options = SearchOptions(backward = true, wrapAround = false)
        assertEquals(SearchEngine.Outcome.Found(Span(8, 11)), engine.findNext("one", options))
        assertEquals(SearchEngine.Outcome.Found(Span(0, 3)), engine.findNext("one", options))
        assertEquals(SearchEngine.Outcome.NotFound, engine.findNext("one", options))
    }

    @Test fun matchCaseWholeWordAndExtended() = editorTest {
        text = "Cat cats cat\ttab"
        val engine = SearchEngine(view)
        assertEquals(SearchEngine.AllOutcome.Done(3, SearchScope.ENTIRE_FILE), engine.count("cat", SearchOptions()))
        assertEquals(SearchEngine.AllOutcome.Done(2, SearchScope.ENTIRE_FILE), engine.count("cat", SearchOptions(matchCase = true)))
        assertEquals(SearchEngine.AllOutcome.Done(2, SearchScope.ENTIRE_FILE), engine.count("cat", SearchOptions(wholeWord = true)))
        assertEquals(SearchEngine.AllOutcome.Done(1, SearchScope.ENTIRE_FILE), engine.count("\\t", SearchOptions(mode = SearchMode.EXTENDED)))
    }

    /** A clock that goes on by two seconds each time it is looked at: every match is a slow one. */
    private fun slowClock(): () -> Long = 0L.let { var now = it; { now.also { now += 2_000_000_000 } } }

    @Test fun manySlowMatchesEndTheWholeOperation() = editorTest {
        val original = "ab\n".repeat(100)
        text = original
        select(4, 5)
        fun engine() = SearchEngine(view, slowClock())
        assertEquals(SearchEngine.AllOutcome.TooComplex, engine().count("a", regex))
        assertEquals(SearchEngine.AllOutcome.TooComplex, engine().replaceAll("a", "long", regex))
        assertEquals(original, text)
        assertEquals(4L to 5L, selected())
        assertEquals("plain text has no limit", SearchEngine.AllOutcome.Done(100, SearchScope.ENTIRE_FILE), engine().count("a", SearchOptions()))
        assertEquals("the last match is found", SearchEngine.AllOutcome.Done(1, SearchScope.ENTIRE_FILE), engine().count("(?s)a.*", regex))
    }

    @Test fun givingUpEmptyReplacementsKeepsTheUsersLastEdit() = editorTest {
        text = "a\n".repeat(100)
        view.ask(Sci.SCI_SETEMPTYSELECTION, 0)
        view.send(Sci.SCI_REPLACESEL, 0L, "typed")
        assertEquals(SearchEngine.AllOutcome.TooComplex, SearchEngine(view, slowClock()).replaceAll("^", "", regex))
        assertTrue(text.startsWith("typed"))
        view.ask(Sci.SCI_UNDO)
        assertEquals("a\n".repeat(100), text)
    }

    @Test fun regexIsUpstreamsBoost() = editorTest {
        text = "key=1\r\nשלום=2\r\n"
        val engine = SearchEngine(view)
        assertEquals(SearchEngine.AllOutcome.Done(2, SearchScope.ENTIRE_FILE), engine.count("^\\w+(?==)", regex))
        engine.replaceAll("(\\w+)=(\\d)", "\\2:\\U\\1", regex)
        assertEquals("1:KEY\r\n2:שלום\r\n", text)
        assertEquals(SearchEngine.Outcome.InvalidRegex, engine.findNext("(", regex))
        assertEquals(SearchEngine.AllOutcome.InvalidRegex, engine.count("[", regex))
    }

    @Test fun dotMatchesNewlineOnRequest() = editorTest {
        text = "a\nb"
        val engine = SearchEngine(view)
        assertEquals(SearchEngine.Outcome.NotFound, engine.findNext("a.b", regex))
        assertEquals(SearchEngine.Outcome.Found(Span(0, 3)), engine.findNext("a.b", regex.copy(dotMatchesNewline = true)))
    }

    @Test fun emptyMatchesEndAndAreOneUndoStep() = editorTest {
        text = "a\r\nb\r\nc"
        val engine = SearchEngine(view)
        assertEquals(SearchEngine.AllOutcome.Done(3, SearchScope.ENTIRE_FILE), engine.replaceAll("$", ";", regex))
        assertEquals("a;\r\nb;\r\nc;", text)
        view.ask(Sci.SCI_UNDO)
        assertEquals("a\r\nb\r\nc", text)
    }

    @Test fun findNextPassesEmptyMatches() = editorTest {
        text = "ab\ncd"
        val engine = SearchEngine(view)
        val positions = (1..3).map { (engine.findNext("^", regex) as SearchEngine.Outcome.Found).match.start }
        assertEquals(listOf(0L, 3L, 0L), positions)
    }

    @Test fun replaceReplacesOnlyASelectedMatch() = editorTest {
        text = "aa bb aa"
        val engine = SearchEngine(view)
        assertEquals(SearchEngine.ReplaceOutcome.FoundOnly(Span(0, 2)), engine.replace("aa", "x", SearchOptions()))
        val second = engine.replace("aa", "x", SearchOptions()) as SearchEngine.ReplaceOutcome.Replaced
        assertEquals(SearchEngine.Outcome.Found(Span(5, 7)), second.next)
        assertEquals("x bb aa", text)
        assertEquals(SearchEngine.ReplaceOutcome.ReplacedOnly, engine.replace("aa", "y", SearchOptions(), stopAfterReplacing = true))
        assertEquals(SearchEngine.ReplaceOutcome.NotFound, engine.replace("aa", "y", SearchOptions()))
    }

    @Test fun replaceAllInSelectionAndToTheEnd() = editorTest {
        text = "a a a a"
        val engine = SearchEngine(view)
        select(2, 5)
        assertEquals(SearchEngine.AllOutcome.Done(2, SearchScope.SELECTION), engine.replaceAll("a", "bbb", SearchOptions(inSelection = true)))
        assertEquals("a bbb bbb a", text)
        assertEquals(2L to 9L, selected())
        select(9)
        val outcome = engine.replaceAll("a", "c", SearchOptions(wrapAround = false))
        assertEquals(SearchEngine.AllOutcome.Done(1, SearchScope.CARET_TO_END), outcome)
        assertEquals("a bbb bbb c", text)
    }

    @Test fun aReadOnlyDocumentIsNotReplacedIn() = editorTest {
        text = "a"
        view.ask(Sci.SCI_SETREADONLY, 1)
        val engine = SearchEngine(view)
        assertEquals(SearchEngine.ReplaceOutcome.ReadOnly, engine.replace("a", "b", SearchOptions()))
        assertEquals(SearchEngine.AllOutcome.ReadOnly, engine.replaceAll("a", "b", SearchOptions()))
        assertEquals("a", text)
    }
}

@RunWith(AndroidJUnit4::class)
class MarkerTest {
    private fun EditorHost.marked(indicator: Int) = Marker(view).ranges(indicator)

    @Test fun markAllPaintsBookmarksAndPurges() = editorTest {
        text = "x y\nz\nx"
        val marker = Marker(view)
        marker.markAll("x", SearchOptions(), bookmarkLine = true, purge = false)
        assertEquals(listOf(Span(0, 1), Span(6, 7)), marked(MarkIndicator.FIND_MARK))
        assertEquals(listOf(0L, 2L), marker.bookmarkedLines)
        marker.markAll("z", SearchOptions(), bookmarkLine = true, purge = true)
        assertEquals(listOf(Span(4, 5)), marked(MarkIndicator.FIND_MARK))
        assertEquals(listOf(1L), marker.bookmarkedLines)
        marker.clearMarks(inSelection = false, bookmarkLine = false)
        assertTrue(marked(MarkIndicator.FIND_MARK).isEmpty())
        assertEquals(listOf(1L), marker.bookmarkedLines)
    }

    @Test fun tokenStylesJumpAndCopy() = editorTest {
        text = "foo bar Foo foobar"
        val marker = Marker(view)
        select(1)
        assertEquals(2, marker.styleAllOccurrences(0))
        assertEquals(listOf(Span(0, 3), Span(8, 11)), marked(tokenStyles[0]))
        select(5)
        marker.styleOneToken(1)
        assertEquals("foo\r\nbar\r\nFoo\r\n", marker.markedText(tokenStyles))
        select(0)
        assertTrue(marker.jump(tokenStyles[0], down = true))
        assertEquals(8L to 11L, selected())
        assertTrue(marker.jump(tokenStyles[0], down = true))
        assertEquals(0L to 3L, selected())
        assertTrue(marker.jump(tokenStyles[0], down = false))
        assertEquals(8L, view.ask(Sci.SCI_GETCURRENTPOS))
        assertFalse(marker.jump(tokenStyles[4], down = true))
        marker.clearStyle(tokenStyles[0])
        assertEquals("bar", marker.markedText(tokenStyles))
        marker.clearAllStyles()
        assertNull(marker.markedText(tokenStyles))
    }

    @Test fun bookmarkedLines() = editorTest {
        text = "a\nb\nc\nd"
        val marker = Marker(view)
        assertFalse(marker.gotoBookmark(true))
        marker.setBookmarks(listOf(1, 3, 99))
        assertEquals("b\nd", marker.bookmarkedLinesText())
        assertTrue(marker.gotoBookmark(true))
        assertEquals(1L, view.ask(Sci.SCI_LINEFROMPOSITION, view.selectionStart))
        assertTrue(marker.gotoBookmark(false))
        assertEquals(3L, view.ask(Sci.SCI_LINEFROMPOSITION, view.selectionStart))
        marker.replaceBookmarkedLines("Z")
        assertEquals("a\nZ\nc\nZ", text)
        marker.inverseBookmarks()
        assertEquals(listOf(0L, 2L), marker.bookmarkedLines)
        marker.removeBookmarkedLines()
        assertEquals("Z\nZ", text)
        view.ask(Sci.SCI_UNDO)
        assertEquals("a\nZ\nc\nZ", text)
        marker.setBookmarks(listOf(1))
        marker.removeUnbookmarkedLines()
        assertEquals("Z\n", text)
    }
}

@RunWith(AndroidJUnit4::class)
class IncrementalAndGoToTest {
    @Test fun typingSearchesFromTheMatchAndNextGoesOn() = editorTest {
        text = "ab abc ab"
        val search = IncrementalSearch(view)
        assertEquals(IncrementalSearch.Status.FOUND, search.search("a", false, IncrementalSearch.Kind.FIRST))
        assertEquals(IncrementalSearch.Status.FOUND, search.search("abc", false, IncrementalSearch.Kind.FIRST))
        assertEquals(3L to 6L, selected())
        assertEquals(IncrementalSearch.Status.END_REACHED, search.search("abc", false, IncrementalSearch.Kind.NEXT))
        assertEquals(IncrementalSearch.Status.TOP_REACHED, search.search("abc", false, IncrementalSearch.Kind.PREVIOUS))
        assertEquals(IncrementalSearch.Status.NOT_FOUND, search.search("zz", false, IncrementalSearch.Kind.FIRST))
        assertEquals(3, search.matches("ab", false).size)
    }

    @Test fun highlightAllMarksTheSelectedText() = editorTest {
        text = "ab ab"
        val search = IncrementalSearch(view)
        search.search("ab", false, IncrementalSearch.Kind.FIRST)
        search.highlightAll(true, "ab", false)
        assertEquals(2, Marker(view).ranges(MarkIndicator.INCREMENTAL).size)
        search.clearHighlight()
        assertTrue(Marker(view).ranges(MarkIndicator.INCREMENTAL).isEmpty())
    }

    @Test fun goToLineAndOffset() = editorTest {
        text = "one\r\nשש\r\nthree"
        assertEquals(3L, GoTo.maximum(view, GoTo.Mode.LINE))
        GoTo.go(view, GoTo.Mode.LINE, 2)
        assertEquals(2L, GoTo.current(view, GoTo.Mode.LINE))
        assertEquals(5L, GoTo.current(view, GoTo.Mode.OFFSET))
        GoTo.go(view, GoTo.Mode.OFFSET, 4)
        assertTrue(GoTo.current(view, GoTo.Mode.OFFSET) in listOf(3L, 5L))
        GoTo.go(view, GoTo.Mode.OFFSET, 6)
        assertEquals(0L, (GoTo.current(view, GoTo.Mode.OFFSET) - 5) % 2)
        GoTo.go(view, GoTo.Mode.OFFSET, 10_000)
        assertEquals(view.length, GoTo.current(view, GoTo.Mode.OFFSET))
        GoTo.go(view, GoTo.Mode.LINE, 0)
        assertEquals(0L, view.selectionStart)
    }
}
