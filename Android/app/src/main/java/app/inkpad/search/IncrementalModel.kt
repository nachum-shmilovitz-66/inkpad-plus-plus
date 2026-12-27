package app.inkpad.search

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.inkpad.R
import app.inkpad.app.Workbench
import app.inkpad.engine.ScintillaView
import app.inkpad.generated.Sci

/** upstream's setFindStatus text; null for none. A [total] above the limit is shown as "10,000+". */
fun incrementalStatus(status: IncrementalSearch.Status, nth: Int?, total: Int?): Phrase? {
    if (status == IncrementalSearch.Status.NOT_FOUND) return Phrase.of(R.string.search_phrase_not_found)
    if (status == IncrementalSearch.Status.GIVEN_UP) return SearchMessages.tooComplex.text
    val limit = IncrementalSearch.LIMIT
    val counted = when {
        total == null || total == 0 -> null
        total > limit -> {
            val many = Phrase.of(R.string.search_or_more, SearchResultsFormat.commafy(limit))
            if (nth == null || nth > limit) many else Phrase.of(R.string.search_nth_of, SearchResultsFormat.commafy(nth), many)
        }
        nth == null -> null
        else -> Phrase.of(R.string.search_nth_of, SearchResultsFormat.commafy(nth), SearchResultsFormat.commafy(total))
    }
    val note = when (status) {
        IncrementalSearch.Status.END_REACHED -> Phrase.of(R.string.search_incremental_end)
        IncrementalSearch.Status.TOP_REACHED -> Phrase.of(R.string.search_incremental_top)
        else -> return counted
    }
    return if (counted == null) note else Phrase.of(R.string.search_two_parts, counted, note)
}

/** The incremental search bar's state: typing searches from the current match. Main thread only. */
class IncrementalModel(private val bench: Workbench) {
    var isShown by mutableStateOf(false)
    var focusRequests by mutableIntStateOf(0)
    var text by mutableStateOf("")
        private set
    var matchCase by mutableStateOf(false)
        private set
    var highlightAll by mutableStateOf(false)
        private set
    var counts by mutableStateOf(true)
        private set
    var status by mutableStateOf<Phrase?>(null)
        private set
    var isNotFound by mutableStateOf(false)
        private set
    var lastStatus = IncrementalSearch.Status.FOUND
        private set

    /** Count's cache: the matches of the current text, dropped when the text, the case option or the document changes. */
    private var matches: List<Span>? = null

    private val editor: ScintillaView? get() = bench.active.view.takeIf { it.takesInput && !it.isReleased }

    /** Search › Incremental Search: the selection, if any, becomes the text and is searched. */
    fun open() {
        isShown = true
        focusRequests++
        val editor = editor ?: return
        val start = editor.selectionStart
        val end = editor.selectionEnd
        if (end > start && end - start <= FindReplaceModel.SEED_LENGTH_LIMIT) type(editor.text(start, end))
    }

    /** Clears the highlights and gives the editor its focus back. */
    fun close() {
        if (!isShown) return
        editor?.let {
            IncrementalSearch(it).clearHighlight()
            it.requestFocus()
        }
        isShown = false
        matches = null
    }

    fun type(value: String) {
        text = value
        matches = null
        search(IncrementalSearch.Kind.FIRST)
    }

    fun next() = search(IncrementalSearch.Kind.NEXT)
    fun previous() = search(IncrementalSearch.Kind.PREVIOUS)

    /** Searches from the current match; when that fails the selection collapses to where it started. */
    fun toggleMatchCase() {
        val start = editor?.selectionStart ?: return
        matchCase = !matchCase
        type(text)
        if (lastStatus == IncrementalSearch.Status.NOT_FOUND) editor?.ask(Sci.SCI_SETSEL, -1, start)
    }

    fun toggleHighlightAll() {
        highlightAll = !highlightAll
        editor?.let { IncrementalSearch(it).highlightAll(highlightAll, text, matchCase) }
    }

    fun toggleCounts() {
        counts = !counts
        matches = null
        search(IncrementalSearch.Kind.FIRST)
    }

    /** The document changed, or another one came forward: the count is stale. */
    fun resetCount() {
        if (matches == null) return
        matches = null
        status = null
    }

    private fun search(kind: IncrementalSearch.Kind) {
        val editor = editor ?: return
        val search = IncrementalSearch(editor)
        lastStatus = search.search(text, matchCase, kind)
        show(search, editor)
        search.highlightAll(highlightAll, text, matchCase)
    }

    private fun show(search: IncrementalSearch, editor: ScintillaView) {
        isNotFound = lastStatus == IncrementalSearch.Status.NOT_FOUND && text.isNotEmpty()
        if (text.isEmpty()) {
            status = null
            return
        }
        var nth: Int? = null
        var total: Int? = null
        if (counts && lastStatus != IncrementalSearch.Status.NOT_FOUND && lastStatus != IncrementalSearch.Status.GIVEN_UP) {
            val found = matches ?: search.matches(text, matchCase).also { matches = it }
            total = found.size
            val at = found.binarySearchBy(editor.selectionStart) { it.start }
            if (at >= 0 && found[at].end == editor.selectionEnd) nth = at + 1
        }
        status = incrementalStatus(lastStatus, nth, total)
    }
}

/** Search › Go To…'s state; the mode is kept while the app runs, as upstream keeps its dialog's. */
class GoToModel(private val bench: Workbench) {
    var isShown by mutableStateOf(false)
    var mode by mutableStateOf(GoTo.Mode.LINE)
        private set
    var text by mutableStateOf("")
    var current by mutableStateOf(0L)
        private set
    var maximum by mutableStateOf(0L)
        private set

    fun open() {
        text = ""
        isShown = true
        refresh()
    }

    fun choose(mode: GoTo.Mode) {
        this.mode = mode
        refresh()
    }

    private fun refresh() {
        val view = bench.active.view
        current = GoTo.current(view, mode)
        maximum = GoTo.maximum(view, mode)
    }

    /** Go: an empty field moves nothing. */
    fun go() {
        val value = GoTo.parse(text) ?: return
        isShown = false
        val view = bench.active.view
        if (!view.takesInput || view.isReleased) return
        GoTo.go(view, mode, value)
        view.requestFocus()
        view.post { if (!view.isReleased) view.ask(Sci.SCI_SCROLLCARET) }
    }
}
