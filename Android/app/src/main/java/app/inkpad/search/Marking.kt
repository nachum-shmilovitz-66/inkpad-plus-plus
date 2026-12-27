package app.inkpad.search

import app.inkpad.engine.MarkIndicator
import app.inkpad.engine.ScintillaView
import app.inkpad.generated.Sci

/** "Mark Style 1" to "Mark Style 5" (SCE_UNIVERSAL_FOUND_STYLE_EXT1 to 5). */
val tokenStyles = listOf(25, 24, 23, 22, 21)

/**
 * Mark All, the five token styles and bookmarks, ported from upstream's FindReplaceDlg (Mark tab),
 * NppCommands.cpp and Notepad_plus.cpp, on one Scintilla view.
 */
class Marker(private val editor: ScintillaView) {
    private val engine = SearchEngine(editor)

    /**
     * Mark All: every match in the scope gets the Find Mark indicator; with [bookmarkLine] the lines it
     * spans are bookmarked too. Empty matches are skipped. [purge] clears earlier marks first, only when
     * there is something to search.
     */
    fun markAll(text: String, options: SearchOptions, bookmarkLine: Boolean, purge: Boolean): SearchEngine.AllOutcome {
        val (range, _) = engine.scope(SearchEngine.AllOperation.COUNT, options)
        if (purge && text.isNotEmpty() && range.end > range.start) {
            clearMarks(options.inSelection && engine.hasUsableSelection, bookmarkLine)
        }
        return engine.processAll(SearchEngine.AllOperation.COUNT, text, "", options) { match ->
            if (match.end <= match.start) return@processAll
            fill(MarkIndicator.FIND_MARK, match.start, match.end)
            if (bookmarkLine) {
                for (line in lineOf(match.start)..lineOf(match.end - 1)) addBookmark(line)
            }
        }
    }

    /**
     * Clear all marks: the Find Mark indicator (in the selection, or everywhere), and the bookmarks of the
     * same lines only when Bookmark line is ticked.
     */
    fun clearMarks(inSelection: Boolean, bookmarkLine: Boolean) {
        if (inSelection) {
            val start = editor.selectionStart
            val end = editor.selectionEnd
            clear(MarkIndicator.FIND_MARK, start, end)
            if (bookmarkLine && end > start) {
                for (line in lineOf(start)..lineOf(end - 1)) removeBookmark(line)
            }
        } else {
            clear(MarkIndicator.FIND_MARK, 0, editor.length)
            if (bookmarkLine) clearAllBookmarks()
        }
    }

    /**
     * Style All Occurrences of Token: the selection, or the word at the caret (which becomes selected),
     * marked everywhere as a whole word, ignoring case.
     */
    fun styleAllOccurrences(style: Int, matchCase: Boolean = false, wholeWord: Boolean = true): Int {
        val (start, end) = selectionOrWord() ?: return 0
        if (editor.selectionStart == editor.selectionEnd) editor.ask(Sci.SCI_SETSEL, start, end)
        val token = editor.text(start, end)
        val options = SearchOptions(matchCase = matchCase, wholeWord = wholeWord)
        val outcome = engine.processAll(SearchEngine.AllOperation.COUNT, token, "", options) { match ->
            if (match.end > match.start) fill(tokenStyles[style], match.start, match.end)
        }
        return (outcome as? SearchEngine.AllOutcome.Done)?.count ?: 0
    }

    /** Style One Token: just the selection, or the word at the caret. */
    fun styleOneToken(style: Int) {
        val (start, end) = selectionOrWord() ?: return
        fill(tokenStyles[style], start, end)
    }

    fun clearStyle(indicator: Int) = clear(indicator, 0, editor.length)

    /** "Clear all Styles": the five token styles, not the Find Mark. */
    fun clearAllStyles() = tokenStyles.forEach(::clearStyle)

    /**
     * Jump Down / Up to the next range of one indicator, wrapping around. Down selects it with the caret
     * at its end, Up with the caret at its start. False when there is no such range.
     */
    fun jump(indicator: Int, down: Boolean): Boolean {
        val length = editor.length
        if (length <= 0) return false
        val caret = editor.ask(Sci.SCI_GETCURRENTPOS)
        val range = if (down) {
            val from = if (isMarked(indicator, caret)) indicatorEnd(indicator, caret) else caret
            rangeStartingAt(indicator, from) ?: rangeStartingAt(indicator, 0)
        } else {
            val from = if (caret > 0 && isMarked(indicator, caret - 1)) indicatorStart(indicator, caret - 1) else caret
            rangeEndingAt(indicator, from) ?: rangeEndingAt(indicator, length)
        } ?: return false
        editor.ask(Sci.SCI_ENSUREVISIBLE, lineOf(range.start))
        if (down) editor.ask(Sci.SCI_SETSEL, range.start, range.end) else editor.ask(Sci.SCI_SETSEL, range.end, range.start)
        editor.ask(Sci.SCI_SCROLLCARET)
        return true
    }

    /**
     * Copy Marked / Styled Text: the ranges of [indicators] in document order, joined by CR LF, or by
     * CR LF "----" CR LF when any of them spans lines, with a trailing CR LF when there are several.
     * Null when nothing is marked (upstream leaves the clipboard alone).
     */
    fun markedText(indicators: List<Int>): String? {
        val pieces = indicators.flatMap(::ranges).sortedBy { it.start }.map { editor.text(it.start, it.end) }
        if (pieces.isEmpty()) return null
        val multiLine = pieces.size > 1 && pieces.any { '\r' in it || '\n' in it }
        val joined = pieces.joinToString(if (multiLine) "\r\n----\r\n" else "\r\n")
        return if (pieces.size > 1) joined + "\r\n" else joined
    }

    /** Every range of [indicator], in order. */
    fun ranges(indicator: Int): List<Span> {
        val result = ArrayList<Span>()
        var position = 0L
        while (true) {
            val range = rangeStartingAt(indicator, position) ?: break
            if (result.isNotEmpty() && range.start <= result.last().start) break
            result += range
            position = range.end
        }
        return result
    }

    fun hasBookmark(line: Long): Boolean = editor.ask(Sci.SCI_MARKERGET, line) and BOOKMARK_MASK != 0L

    fun addBookmark(line: Long) {
        if (!hasBookmark(line)) editor.ask(Sci.SCI_MARKERADD, line, MarkIndicator.BOOKMARK.toLong())
    }

    fun removeBookmark(line: Long) {
        while (hasBookmark(line)) editor.ask(Sci.SCI_MARKERDELETE, line, MarkIndicator.BOOKMARK.toLong())
    }

    /** Toggle Bookmark; the caret line when [line] is null. */
    fun toggleBookmark(line: Long? = null) {
        val at = line ?: caretLine
        if (hasBookmark(at)) removeBookmark(at) else addBookmark(at)
    }

    val bookmarkedLines: List<Long>
        get() {
            val lines = ArrayList<Long>()
            var line = editor.ask(Sci.SCI_MARKERNEXT, 0, BOOKMARK_MASK)
            while (line >= 0) {
                lines += line
                line = editor.ask(Sci.SCI_MARKERNEXT, line + 1, BOOKMARK_MASK)
            }
            return lines
        }

    fun setBookmarks(lines: List<Long>) {
        clearAllBookmarks()
        val count = editor.ask(Sci.SCI_GETLINECOUNT)
        for (line in lines) if (line in 0 until count) addBookmark(line)
    }

    fun clearAllBookmarks() {
        editor.ask(Sci.SCI_MARKERDELETEALL, MarkIndicator.BOOKMARK.toLong())
    }

    /** Next / Previous Bookmark, wrapping around. False when there are none. */
    fun gotoBookmark(next: Boolean): Boolean {
        val current = caretLine
        var line = if (next) editor.ask(Sci.SCI_MARKERNEXT, current + 1, BOOKMARK_MASK)
        else editor.ask(Sci.SCI_MARKERPREVIOUS, current - 1, BOOKMARK_MASK)
        if (line < 0) {
            line = if (next) editor.ask(Sci.SCI_MARKERNEXT, 0, BOOKMARK_MASK)
            else editor.ask(Sci.SCI_MARKERPREVIOUS, editor.ask(Sci.SCI_GETLINECOUNT), BOOKMARK_MASK)
        }
        if (line < 0) return false
        editor.ask(Sci.SCI_ENSUREVISIBLEENFORCEPOLICY, line)
        editor.ask(Sci.SCI_GOTOLINE, line)
        editor.ask(Sci.SCI_CHOOSECARETX)
        return true
    }

    /** Copy Bookmarked Lines: each line with its own line ending, in document order. */
    fun bookmarkedLinesText(): String {
        val out = java.io.ByteArrayOutputStream()
        for (line in bookmarkedLines) {
            val start = editor.ask(Sci.SCI_POSITIONFROMLINE, line)
            out.write(editor.utf8(start, start + editor.ask(Sci.SCI_LINELENGTH, line)))
        }
        return String(out.toByteArray(), Charsets.UTF_8)
    }

    /** The lines removed in one undo step, as after Cut Bookmarked Lines has copied them. */
    fun removeBookmarkedLines() = removeLines { hasBookmark(it) }
    fun removeUnbookmarkedLines() = removeLines { !hasBookmark(it) }

    /** Paste to (Replace) Bookmarked Lines: each bookmarked line's text (not its ending) becomes [text], as is. */
    fun replaceBookmarkedLines(text: String) {
        val lines = bookmarkedLines
        if (lines.isEmpty()) return
        val bytes = text.toByteArray()
        editor.ask(Sci.SCI_BEGINUNDOACTION)
        for (line in lines.asReversed()) {
            editor.ask(Sci.SCI_SETTARGETRANGE, editor.ask(Sci.SCI_POSITIONFROMLINE, line), editor.ask(Sci.SCI_GETLINEENDPOSITION, line))
            editor.replaceTarget(bytes)
        }
        editor.ask(Sci.SCI_ENDUNDOACTION)
    }

    /** Inverse Bookmark: every line flips. */
    fun inverseBookmarks() {
        for (line in 0 until editor.ask(Sci.SCI_GETLINECOUNT)) toggleBookmark(line)
    }

    /** Deletes each matching line with its line ending, bottom-up, as one undo step. */
    private fun removeLines(matches: (Long) -> Boolean) {
        editor.ask(Sci.SCI_BEGINUNDOACTION)
        for (line in editor.ask(Sci.SCI_GETLINECOUNT) - 1 downTo 0) {
            if (!matches(line)) continue
            removeBookmark(line)
            editor.ask(Sci.SCI_DELETERANGE, editor.ask(Sci.SCI_POSITIONFROMLINE, line), editor.ask(Sci.SCI_LINELENGTH, line))
        }
        editor.ask(Sci.SCI_ENDUNDOACTION)
    }

    private val caretLine: Long get() = lineOf(editor.ask(Sci.SCI_GETCURRENTPOS))

    private fun lineOf(position: Long): Long = editor.ask(Sci.SCI_LINEFROMPOSITION, position)

    private fun selectionOrWord(): Pair<Long, Long>? {
        var start = editor.selectionStart
        var end = editor.selectionEnd
        if (start == end) {
            start = editor.ask(Sci.SCI_WORDSTARTPOSITION, start, 1)
            end = editor.ask(Sci.SCI_WORDENDPOSITION, end, 1)
        }
        return if (end > start) start to end else null
    }

    private fun fill(indicator: Int, start: Long, end: Long) {
        editor.ask(Sci.SCI_SETINDICATORCURRENT, indicator.toLong())
        editor.ask(Sci.SCI_INDICATORFILLRANGE, start, end - start)
    }

    private fun clear(indicator: Int, start: Long, end: Long) {
        if (end <= start) return
        editor.ask(Sci.SCI_SETINDICATORCURRENT, indicator.toLong())
        editor.ask(Sci.SCI_INDICATORCLEARRANGE, start, end - start)
    }

    private fun isMarked(indicator: Int, position: Long) = editor.ask(Sci.SCI_INDICATORVALUEAT, indicator.toLong(), position) != 0L
    private fun indicatorStart(indicator: Int, position: Long) = editor.ask(Sci.SCI_INDICATORSTART, indicator.toLong(), position)
    private fun indicatorEnd(indicator: Int, position: Long) = editor.ask(Sci.SCI_INDICATOREND, indicator.toLong(), position)

    private fun rangeStartingAt(indicator: Int, position: Long): Span? {
        val length = editor.length
        if (position >= length) return null
        val start = if (isMarked(indicator, position)) position else indicatorEnd(indicator, position)
        if (start >= length || !isMarked(indicator, start)) return null
        return Span(start, indicatorEnd(indicator, start))
    }

    private fun rangeEndingAt(indicator: Int, position: Long): Span? {
        if (position <= 0) return null
        var last = position - 1
        if (!isMarked(indicator, last)) last = indicatorStart(indicator, last) - 1
        if (last < 0 || !isMarked(indicator, last)) return null
        return Span(indicatorStart(indicator, last), indicatorEnd(indicator, last))
    }

    private companion object {
        const val BOOKMARK_MASK = 1L shl MarkIndicator.BOOKMARK
    }
}
