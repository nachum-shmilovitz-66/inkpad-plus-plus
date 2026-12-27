package app.inkpad.search

import app.inkpad.engine.MarkIndicator
import app.inkpad.engine.ScintillaView
import app.inkpad.generated.Sci

/**
 * upstream's incremental search (FindIncrementDlg): literal text, Match case only, always wrapping.
 * Typing searches again from the current match; next goes on, previous goes back.
 */
class IncrementalSearch(private val editor: ScintillaView) {
    enum class Status { FOUND, END_REACHED, TOP_REACHED, NOT_FOUND, GIVEN_UP }

    enum class Kind { FIRST, NEXT, PREVIOUS }

    /** Searches and selects the match (caret at its end). An empty text finds nothing and changes nothing. */
    fun search(text: String, matchCase: Boolean, kind: Kind): Status {
        if (text.isEmpty()) return Status.FOUND
        val options = SearchOptions(matchCase = matchCase, backward = kind == Kind.PREVIOUS)
        val outcome = SearchEngine(editor).findNext(
            text, options, fromSelectionStart = kind == Kind.FIRST, nextIncremental = kind != Kind.FIRST,
        )
        if (outcome == SearchEngine.Outcome.TooComplex) return Status.GIVEN_UP
        val found = outcome as? SearchEngine.Outcome.Found ?: return Status.NOT_FOUND
        editor.ask(Sci.SCI_CHOOSECARETX)
        return when {
            !found.wrapped -> Status.FOUND
            kind == Kind.PREVIOUS -> Status.TOP_REACHED
            else -> Status.END_REACHED
        }
    }

    /** The document's matches from [from] on, at most [LIMIT] and one more, which tells that there are too many to count. */
    fun matches(text: String, matchCase: Boolean, from: Long = 0): List<Span> {
        val ranges = ArrayList<Span>()
        if (text.isEmpty()) return ranges
        val options = SearchOptions(matchCase = matchCase)
        SearchEngine(editor).processAll(SearchEngine.AllOperation.COUNT, text, "", options, from, LIMIT + 1) { ranges += it }
        return ranges
    }

    /**
     * Highlight all: every occurrence of the selected text (the match just found), cleared first. With too many of
     * them it is those around the match: this runs with each letter that is typed.
     */
    fun highlightAll(enabled: Boolean, fieldText: String, matchCase: Boolean) {
        clearHighlight()
        val start = editor.selectionStart
        val end = editor.selectionEnd
        if (!enabled || fieldText.isEmpty() || end <= start) return
        val token = editor.text(start, end)
        val all = matches(token, matchCase)
        for (range in if (all.size > LIMIT) matches(token, matchCase, from = maxOf(start - SHOWN_BEFORE, 0)) else all) {
            if (range.end <= range.start) continue
            editor.ask(Sci.SCI_SETINDICATORCURRENT, MarkIndicator.INCREMENTAL.toLong())
            editor.ask(Sci.SCI_INDICATORFILLRANGE, range.start, range.end - range.start)
        }
    }

    fun clearHighlight() {
        editor.ask(Sci.SCI_SETINDICATORCURRENT, MarkIndicator.INCREMENTAL.toLong())
        editor.ask(Sci.SCI_INDICATORCLEARRANGE, 0, editor.length)
    }

    companion object {
        /** More matches than this are not counted: a single letter has millions in a large file. */
        const val LIMIT = 10_000

        /** Bytes before the match, some screens of text; no more than half of [LIMIT], so that the match itself is reached. */
        private const val SHOWN_BEFORE = 5_000L
    }
}
