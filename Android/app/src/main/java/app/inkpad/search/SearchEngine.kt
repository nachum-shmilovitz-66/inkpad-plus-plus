package app.inkpad.search

import app.inkpad.engine.ScintillaView
import app.inkpad.generated.Sci

/** A message with number arguments and a number answer, whatever their sizes. */
internal fun ScintillaView.ask(message: Int, wParam: Long = 0, lParam: Long = 0): Long = send(message, wParam, lParam)

/**
 * upstream's Find / Replace operations (FindReplaceDlg::processFindNext, processReplace, processAll
 * and processRange) on one Scintilla view. Positions are Scintilla's byte offsets. Main thread only.
 */
class SearchEngine(private val editor: ScintillaView) {
    sealed interface Outcome {
        data class Found(val match: Span, val wrapped: Boolean = false) : Outcome
        data object NotFound : Outcome
        data object InvalidRegex : Outcome

        /** The expression takes too long for this text, or too much memory: whether there is a match is not known. */
        data object TooComplex : Outcome
    }

    /** Which of processFindNext's three callers is searching: each allows empty regex matches differently. */
    enum class FindKind(val flags: Long) {
        FIND_NEXT(BoostFlags.EMPTY_MATCH_ALL or BoostFlags.SKIP_CRLF_AS_ONE),
        REPLACE_NEXT(BoostFlags.EMPTY_MATCH_NOT_AFTER_MATCH or BoostFlags.SKIP_CRLF_AS_ONE),
        FIND_FOR_REPLACE(BoostFlags.EMPTY_MATCH_ALL or BoostFlags.EMPTY_MATCH_ALLOW_AT_START or BoostFlags.SKIP_CRLF_AS_ONE),
    }

    /**
     * processFindNext. [fromSelectionStart] is upstream's FirstIncremental (used by Replace): the current
     * selection may itself be the match. A match is selected with the caret at its end. [nextIncremental]
     * starts one past the selection start going down, so the current match is passed over.
     */
    fun findNext(
        text: String, options: SearchOptions, kind: FindKind = FindKind.FIND_NEXT, fromSelectionStart: Boolean = false,
        nextIncremental: Boolean = false,
    ): Outcome {
        if (text.isEmpty()) return Outcome.NotFound
        val pattern = options.prepared(text).toByteArray()
        val length = editor.length
        val selStart = editor.selectionStart
        val selEnd = editor.selectionEnd
        val up = options.effectiveBackward
        var from = if (fromSelectionStart) (if (up) selEnd else selStart) else (if (up) selEnd - 1 else selEnd)
        val to = if (up) 0 else length
        if (nextIncremental && !up) from = minOf(selStart + 1, length)

        var flags = options.searchFlags or kind.flags
        if (charAt(from - 1) == '\r'.code.toLong() && charAt(from) == '\n'.code.toLong()) {
            flags = flags and BoostFlags.EMPTY_MATCH_MASK.inv()   // between CR and LF: no empty match here
        }

        var wrapped = false
        var result = search(pattern, flags, from, to)
        if (result == Outcome.NotFound && options.wrapAround) {
            wrapped = true
            result = if (up) search(pattern, flags, length, 0) else search(pattern, flags, 0, length)
        }
        val found = result as? Outcome.Found ?: return result
        select(found.match)
        return Outcome.Found(found.match, wrapped)
    }

    sealed interface ReplaceOutcome {
        /** The selection was the match and was replaced; then the next match was looked for. */
        data class Replaced(val next: Outcome) : ReplaceOutcome

        /** Replaced, and ("Replace: Don't move to the following occurrence") no more. */
        data object ReplacedOnly : ReplaceOutcome

        /** The selection was not a match: Replace acted as Find Next and selected this one. */
        data class FoundOnly(val match: Span) : ReplaceOutcome
        data object NotFound : ReplaceOutcome
        data object InvalidRegex : ReplaceOutcome
        data object TooComplex : ReplaceOutcome
        data object ReadOnly : ReplaceOutcome
    }

    /** processReplace: replaces the selection if it is a match, then finds the next one. */
    fun replace(text: String, with: String, options: SearchOptions, stopAfterReplacing: Boolean = false): ReplaceOutcome {
        if (isReadOnly) return ReplaceOutcome.ReadOnly
        val selection = Span(editor.selectionStart, editor.selectionEnd)
        return when (val outcome = findNext(text, options, FindKind.FIND_FOR_REPLACE, fromSelectionStart = true)) {
            Outcome.InvalidRegex -> ReplaceOutcome.InvalidRegex
            Outcome.TooComplex -> ReplaceOutcome.TooComplex
            Outcome.NotFound -> ReplaceOutcome.NotFound
            is Outcome.Found -> {
                if (outcome.match != selection) return ReplaceOutcome.FoundOnly(outcome.match)
                editor.ask(Sci.SCI_SETTARGETRANGE, outcome.match.start, outcome.match.end)
                val caret = outcome.match.start + replaceTarget(with, options)
                editor.ask(Sci.SCI_SETSEL, caret, caret)
                if (stopAfterReplacing) return ReplaceOutcome.ReplacedOnly
                ReplaceOutcome.Replaced(findNext(text, options, FindKind.REPLACE_NEXT, fromSelectionStart = true))
            }
        }
    }

    /** Count (and Mark, which counts and paints), Replace All, and Find All (the results pane). */
    enum class AllOperation { COUNT, REPLACE_ALL, FIND_ALL }

    sealed interface AllOutcome {
        data class Done(val count: Int, val scope: SearchScope) : AllOutcome
        data object InvalidRegex : AllOutcome

        /** Given up on the way: nothing is replaced, though some matches may be painted. */
        data object TooComplex : AllOutcome
        data object ReadOnly : AllOutcome
    }

    /**
     * The range an "all" operation covers (processAll): the selection with In selection, the whole file
     * with Wrap around, otherwise from the caret onwards in the search direction.
     */
    fun scope(operation: AllOperation, options: SearchOptions): Pair<Span, SearchScope> {
        val length = editor.length
        val selStart = editor.selectionStart
        val selEnd = editor.selectionEnd
        if (options.inSelection && hasUsableSelection) return Span(selStart, selEnd) to SearchScope.SELECTION
        // Find All always covers the whole document unless limited to the selection.
        if (operation == AllOperation.FIND_ALL || options.wrapAround) return Span(0, length) to SearchScope.ENTIRE_FILE
        return if (options.effectiveBackward) Span(0, selEnd) to SearchScope.START_TO_CARET
        else Span(selStart, length) to SearchScope.CARET_TO_END
    }

    /** upstream enables In selection only for a non-empty, non-rectangular single selection. */
    val hasUsableSelection: Boolean
        get() = editor.ask(Sci.SCI_GETSELECTIONS) == 1L && editor.ask(Sci.SCI_GETSELECTIONMODE) == Sci.SC_SEL_STREAM.toLong() &&
            editor.selectionEnd > editor.selectionStart

    val isReadOnly: Boolean get() = editor.ask(Sci.SCI_GETREADONLY) != 0L

    fun count(text: String, options: SearchOptions): AllOutcome = processAll(AllOperation.COUNT, text, "", options)

    /** Replace All is one undo step, or nothing at all when the search is given up; with In selection the selection then covers the edited range. */
    fun replaceAll(text: String, with: String, options: SearchOptions): AllOutcome =
        if (isReadOnly) AllOutcome.ReadOnly else processAll(AllOperation.REPLACE_ALL, text, with, options)

    /**
     * processRange. [onMatch] sees each match: Mark All and the token styles are counts that also paint. Matches
     * before [from] are passed over, and it stops after [limit] of them.
     */
    fun processAll(
        operation: AllOperation, text: String, replacement: String, options: SearchOptions, from: Long = 0, limit: Int = Int.MAX_VALUE,
        onMatch: (Span) -> Unit = {},
    ): AllOutcome {
        val (range, scope) = scope(operation, options)
        if (text.isEmpty()) return AllOutcome.Done(0, scope)
        val pattern = options.prepared(text).toByteArray()
        val replacing = operation == AllOperation.REPLACE_ALL
        var flags = options.searchFlags or BoostFlags.SKIP_CRLF_AS_ONE
        if (operation != AllOperation.COUNT) flags = flags or BoostFlags.EMPTY_MATCH_NOT_AFTER_MATCH

        val isInGroup = editor.ask(Sci.SCI_GETUNDOSEQUENCE) != 0L
        val before = if (replacing && isInGroup && options.mode == SearchMode.REGEX) editor.utf8(range.start, range.end) else null
        val (anchor, caret) = editor.ask(Sci.SCI_GETANCHOR) to editor.ask(Sci.SCI_GETCURRENTPOS)
        var isGivenUp = false
        if (replacing) editor.ask(Sci.SCI_BEGINUNDOACTION)
        var start = maxOf(range.start, from)
        var end = range.end
        var count = 0
        try {
            while (true) {
                val found = when (val outcome = search(pattern, flags, start, end)) {
                    Outcome.InvalidRegex -> return AllOutcome.InvalidRegex
                    Outcome.TooComplex -> {
                        isGivenUp = true
                        break
                    }
                    Outcome.NotFound -> break
                    is Outcome.Found -> outcome.match
                }
                if (found.end > end) break
                var delta = 0L
                onMatch(found)
                if (replacing) delta = replaceTarget(replacement, options) - (found.end - found.start)
                count++
                val reachedEnd = found.end == end   // stops an endless "$" replace
                start = found.end + delta
                end += delta
                if (reachedEnd || count >= limit) break
            }
            if (isGivenUp && before != null && count > 0) {
                editor.ask(Sci.SCI_SETTARGETRANGE, range.start, end)
                editor.replaceTarget(before)
            }
        } finally {
            if (replacing) editor.ask(Sci.SCI_ENDUNDOACTION)
        }
        if (isGivenUp) {
            if (replacing && count > 0) {
                // Within a macro's undo group, Undo would take back the steps before this one as well.
                if (before == null) editor.ask(Sci.SCI_UNDO)
                editor.ask(Sci.SCI_SETSEL, anchor, caret)
            }
            return AllOutcome.TooComplex
        }
        if (replacing && scope == SearchScope.SELECTION) editor.ask(Sci.SCI_SETSEL, range.start, end)
        return AllOutcome.Done(count, scope)
    }

    sealed interface FindAllOutcome {
        data class Found(val hits: List<SearchResultHit>) : FindAllOutcome
        data object InvalidRegex : FindAllOutcome
        data object TooComplex : FindAllOutcome
    }

    private class Line(val line: Long, val text: String, val prefixLength: Long, val start: Long, val end: Long) {
        val length = text.toByteArray().size.toLong()
        val ranges = ArrayList<Span>()
        val segments = ArrayList<Span>()
    }

    /**
     * Find All in one document: the whole document, or the selection with In selection. Hits on the same
     * line share one entry.
     */
    fun findAll(text: String, options: SearchOptions, path: String, address: String?, texts: ResultsTexts): FindAllOutcome {
        val lines = ArrayList<Line>()
        val lineCount = editor.ask(Sci.SCI_GETLINECOUNT)
        val outcome = processAll(AllOperation.FIND_ALL, text, "", options) { match ->
            val number = editor.ask(Sci.SCI_LINEFROMPOSITION, match.start)
            var line = lines.lastOrNull()
            if (line == null || line.line != number) {
                val start = editor.ask(Sci.SCI_POSITIONFROMLINE, number)
                val end = editor.ask(Sci.SCI_GETLINEENDPOSITION, number)
                val prefix = SearchResultsFormat.hitPrefix(texts, number, lineCount)
                val shown = editor.utf8(start, minOf(end, start + SearchResultsFormat.LINE_BYTES_USED))
                line = Line(number, SearchResultsFormat.hitText(prefix, shown), prefix.toByteArray().size.toLong(), start, end)
                lines += line
            }
            line.ranges += match
            val from = minOf(line.prefixLength + match.start - line.start, line.length)
            val to = minOf(line.prefixLength + minOf(match.end, line.end) - line.start, line.length)
            line.segments += Span(from, maxOf(from, to))
        }
        if (outcome == AllOutcome.InvalidRegex) return FindAllOutcome.InvalidRegex
        if (outcome == AllOutcome.TooComplex) return FindAllOutcome.TooComplex
        return FindAllOutcome.Found(lines.map { SearchResultHit(path, address, it.line, it.ranges, it.text, it.segments) })
    }

    private fun charAt(position: Long): Long = editor.ask(Sci.SCI_GETCHARAT, position)

    private fun search(pattern: ByteArray, flags: Long, from: Long, to: Long): Outcome {
        if (pattern.isEmpty()) return Outcome.NotFound
        editor.ask(Sci.SCI_SETSEARCHFLAGS, flags)
        editor.ask(Sci.SCI_SETTARGETRANGE, from, to)
        val position = editor.searchInTarget(pattern)
        return when {
            position == -1L -> Outcome.NotFound
            position == -2L -> Outcome.InvalidRegex
            position < 0 -> Outcome.TooComplex
            else -> Outcome.Found(Span(position, editor.ask(Sci.SCI_GETTARGETEND)))
        }
    }

    /** Replaces the target: Boost's format string in Regex mode, the converted text in Extended mode, else the text as is. */
    private fun replaceTarget(replacement: String, options: SearchOptions): Long =
        editor.replaceTarget(options.prepared(replacement).toByteArray(), options.mode == SearchMode.REGEX)

    /** Searching::displaySectionCentered: unfold, scroll into view, select with the caret at the end. */
    private fun select(match: Span) {
        val first = editor.ask(Sci.SCI_LINEFROMPOSITION, match.start)
        val last = editor.ask(Sci.SCI_LINEFROMPOSITION, match.end)
        for (line in first..last) editor.ask(Sci.SCI_ENSUREVISIBLE, line)
        editor.ask(Sci.SCI_GOTOPOS, match.end)
        editor.ask(Sci.SCI_SETANCHOR, match.start)
        editor.ask(Sci.SCI_SCROLLRANGE, match.start, match.end)
    }
}
