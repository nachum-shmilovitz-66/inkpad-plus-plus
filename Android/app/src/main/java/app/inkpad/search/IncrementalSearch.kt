package app.inkpad.search

import app.inkpad.engine.MarkIndicator
import app.inkpad.engine.ScintillaView
import app.inkpad.generated.Sci

/**
 * upstream's incremental search (FindIncrementDlg): literal text, Match case only, always wrapping.
 * Typing searches again from the current match; next goes on, previous goes back.
 */
class IncrementalSearch(private val editor: ScintillaView) {
    enum class Status { FOUND, END_REACHED, TOP_REACHED, NOT_FOUND }

    enum class Kind { FIRST, NEXT, PREVIOUS }

    /** Searches and selects the match (caret at its end). An empty text finds nothing and changes nothing. */
    fun search(text: String, matchCase: Boolean, kind: Kind): Status {
        if (text.isEmpty()) return Status.FOUND
        val options = SearchOptions(matchCase = matchCase, backward = kind == Kind.PREVIOUS)
        val outcome = SearchEngine(editor).findNext(
            text, options, fromSelectionStart = kind == Kind.FIRST, nextIncremental = kind != Kind.FIRST,
        )
        val found = outcome as? SearchEngine.Outcome.Found ?: return Status.NOT_FOUND
        editor.ask(Sci.SCI_CHOOSECARETX)
        return when {
            !found.wrapped -> Status.FOUND
            kind == Kind.PREVIOUS -> Status.TOP_REACHED
            else -> Status.END_REACHED
        }
    }

    /** Every match in the document (Count's cache). */
    fun matches(text: String, matchCase: Boolean): List<Span> {
        val ranges = ArrayList<Span>()
        if (text.isEmpty()) return ranges
        SearchEngine(editor).processAll(SearchEngine.AllOperation.COUNT, text, "", SearchOptions(matchCase = matchCase)) { ranges += it }
        return ranges
    }

    /** Highlight all: every occurrence of the selected text (the match just found), cleared first. */
    fun highlightAll(enabled: Boolean, fieldText: String, matchCase: Boolean) {
        clearHighlight()
        val start = editor.selectionStart
        val end = editor.selectionEnd
        if (!enabled || fieldText.isEmpty() || end <= start) return
        val token = editor.text(start, end)
        for (range in matches(token, matchCase)) {
            if (range.end <= range.start) continue
            editor.ask(Sci.SCI_SETINDICATORCURRENT, MarkIndicator.INCREMENTAL.toLong())
            editor.ask(Sci.SCI_INDICATORFILLRANGE, range.start, range.end - range.start)
        }
    }

    fun clearHighlight() {
        editor.ask(Sci.SCI_SETINDICATORCURRENT, MarkIndicator.INCREMENTAL.toLong())
        editor.ask(Sci.SCI_INDICATORCLEARRANGE, 0, editor.length)
    }
}
