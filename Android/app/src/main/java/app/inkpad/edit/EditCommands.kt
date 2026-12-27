package app.inkpad.edit

import app.inkpad.core.LanguageDefinition
import app.inkpad.engine.ScintillaView
import app.inkpad.generated.Sci
import java.util.stream.IntStream
import kotlin.math.max
import kotlin.math.min

enum class CommentMode { TOGGLE, COMMENT, UNCOMMENT }

/** A language's comment tokens (langs.model.xml); null where it has none. */
data class CommentTokens(val line: String? = null, val start: String? = null, val end: String? = null) {
    companion object {
        fun of(definition: LanguageDefinition?) = CommentTokens(
            definition?.commentLine?.ifEmpty { null }, definition?.commentStart?.ifEmpty { null }, definition?.commentEnd?.ifEmpty { null },
        )
    }
}

/** Where Begin/End Select started, and in which of its two modes. */
data class SelectionBegin(val position: Long, val column: Boolean)

/** Where [token] stands in a text that was read once, kept up to date while pieces of the text are deleted. */
private class Places(private val token: ByteArray, text: ByteArray) {
    /** In order; only the first [size] count. */
    private var places = find(text)
    private var size = places.size

    private fun find(text: ByteArray): IntArray =
        IntStream.rangeClosed(0, text.size - token.size).filter { at -> token.indices.all { text[at + it] == token[it] } }.toArray()

    /** The number of places before [position]. */
    private fun before(position: Int): Int = places.binarySearch(position, 0, size).let { if (it < 0) -it - 1 else it }

    private fun at(index: Int): Int? = if (index in 0 until size) places[index] else null

    /** The last one that ends at or before [position]. */
    fun last(position: Int): Int? = at(before(position - token.size + 1) - 1)

    fun next(from: Int): Int? = at(before(from))

    /** [count] bytes at [at] are gone from [editor]'s text, and what stood around them may make a token now. */
    fun deleted(at: Int, count: Int, editor: ScintillaView) {
        val from = max(at - token.size + 1, 0)
        val joined = find(editor.utf8(from.toLong(), min(at + token.size - 1L, editor.length)))
        val first = before(from)
        val rest = before(at + count)
        val moved = first + joined.size
        val newSize = moved + size - rest
        if (newSize > places.size) places = places.copyOf(newSize)
        places.copyInto(places, moved, rest, size)
        for (i in joined.indices) places[first + i] = joined[i] + from
        for (i in moved until newSize) places[i] -= count
        size = newSize
    }
}

/** Edit menu commands on one editor. */
class EditCommands(private val editor: ScintillaView) {
    private fun send(message: Int, wParam: Long = 0, lParam: Long = 0) = editor.send(message, wParam, lParam)
    private fun line(position: Long) = send(Sci.SCI_LINEFROMPOSITION, position)
    private fun lineStart(line: Long) = send(Sci.SCI_POSITIONFROMLINE, line)
    private fun lineEnd(line: Long) = send(Sci.SCI_GETLINEENDPOSITION, line)
    private fun insert(text: String, at: Long) {
        editor.send(Sci.SCI_INSERTTEXT, at, text)
    }

    private fun delete(start: Long, count: Long) {
        send(Sci.SCI_DELETERANGE, start, count)
    }

    private fun replace(start: Long, end: Long, text: ByteArray) {
        send(Sci.SCI_SETTARGETRANGE, start, end)
        editor.replaceTarget(text)
    }

    private inline fun <T> undoGroup(body: () -> T): T {
        send(Sci.SCI_BEGINUNDOACTION)
        try {
            return body()
        } finally {
            send(Sci.SCI_ENDUNDOACTION)
        }
    }

    // region Convert Case

    private class Piece(val start: Long, val end: Long, val caretFirst: Boolean)

    /** The selection (every piece of it) converted; nothing happens without a selection. */
    fun convertCase(conversion: CaseConversion) {
        val count = send(Sci.SCI_GETSELECTIONS)
        if (count == 1L) {
            val start = editor.selectionStart
            val end = editor.selectionEnd
            if (end <= start) return
            val converted = conversion.apply(editor.utf8(start, end))
            undoGroup { replace(start, end, converted) }
            send(Sci.SCI_SETSEL, start, start + converted.size)
            return
        }
        // Several pieces: each converted on its own, in document order, keeping the selections.
        val pieces = (0 until count).map { i ->
            val anchor = send(Sci.SCI_GETSELECTIONNANCHOR, i)
            val caret = send(Sci.SCI_GETSELECTIONNCARET, i)
            Piece(min(anchor, caret), max(anchor, caret), caret < anchor)
        }.sortedBy { it.start }
        var offset = 0L
        val results = ArrayList<Piece>(pieces.size)
        undoGroup {
            for (piece in pieces) {
                val start = piece.start + offset
                val end = piece.end + offset
                val converted = conversion.apply(editor.utf8(start, end))
                replace(start, end, converted)
                offset += start + converted.size - end
                results += Piece(start, start + converted.size, piece.caretFirst)
            }
        }
        if (send(Sci.SCI_GETSELECTIONMODE).toInt() == Sci.SC_SEL_RECTANGLE) return
        for ((i, r) in results.withIndex()) {
            val message = if (i == 0) Sci.SCI_SETSELECTION else Sci.SCI_ADDSELECTION
            send(message, if (r.caretFirst) r.start else r.end, if (r.caretFirst) r.end else r.start)
        }
    }

    // endregion

    /** SCI_TAB / SCI_BACKTAB over several lines or selections; one line moves by a tab width, the caret staying in its text. */
    fun indent(increase: Boolean) {
        val start = editor.selectionStart
        val end = editor.selectionEnd
        if (send(Sci.SCI_GETSELECTIONS) > 1 || line(start) != line(end)) {
            send(if (increase) Sci.SCI_TAB else Sci.SCI_BACKTAB)
            return
        }
        val line = line(start)
        val oldIndent = send(Sci.SCI_GETLINEINDENTPOSITION, line)
        val current = send(Sci.SCI_GETLINEINDENTATION, line)
        val width = send(Sci.SCI_GETTABWIDTH)
        send(Sci.SCI_SETLINEINDENTATION, line, max(current + if (increase) width else -width, 0))
        val newIndent = send(Sci.SCI_GETLINEINDENTPOSITION, line)
        fun moved(position: Long) = if (position >= oldIndent) position + newIndent - oldIndent else min(position, newIndent)
        send(Sci.SCI_SETSEL, moved(start), moved(end))
    }

    // region Comment / Uncomment

    private fun restoreSelection(start: Long, end: Long, caretFirst: Boolean) {
        if (caretFirst) {
            send(Sci.SCI_GOTOPOS, end)
            send(Sci.SCI_SETCURRENTPOS, start)
        } else {
            send(Sci.SCI_SETSEL, start, end)
        }
    }

    /**
     * upstream's doBlockComment: the line token plus a space at each line's indentation (blank lines skipped); toggle
     * works line by line. Without a line token, each line is wrapped in the block tokens.
     */
    fun lineComment(mode: CommentMode, tokens: CommentTokens, language: String = ""): Boolean {
        val wraps: Boolean
        if (tokens.line != null) {
            wraps = false
        } else if (tokens.start != null && tokens.end != null) {
            if (mode == CommentMode.UNCOMMENT) return blockUncomment(tokens)
            wraps = true
        } else {
            return false
        }
        val symbol = if (wraps) tokens.start!! else tokens.line!!
        val comment = if (language == "baanc") symbol else "$symbol "
        val endComment = if (wraps) " " + tokens.end else ""
        val caret = send(Sci.SCI_GETCURRENTPOS)
        val anchor = send(Sci.SCI_GETANCHOR)
        var selStart = min(caret, anchor)
        var selEnd = max(caret, anchor)
        val firstLine = line(selStart)
        var lastLine = line(selEnd)
        if (lastLine > firstLine && selEnd == lineStart(lastLine)) lastLine--
        var uncommented = 0
        undoGroup {
            for (index in firstLine..lastLine) {
                val indent = if (language == "fortran77" || language == "baanc") lineStart(index) else send(Sci.SCI_GETLINEINDENTPOSITION, index)
                val end = lineEnd(index)
                if (indent == end && language != "baanc") continue   // blank line
                val text = editor.text(indent, end)
                if (mode != CommentMode.COMMENT && text.startsWith(symbol, ignoreCase = true) && (!wraps || text.endsWith(tokens.end!!))) {
                    var removeEnd = 0L
                    if (wraps) {
                        val endToken = tokens.end!!
                        val space = text.dropLast(endToken.length).endsWith(" ")
                        removeEnd = (endToken.toByteArray().size + if (space) 1 else 0).toLong()
                        delete(end - removeEnd, removeEnd)
                    }
                    val space = text.drop(symbol.length).startsWith(" ")
                    val removeStart = (symbol.toByteArray().size + if (space) 1 else 0).toLong()
                    delete(indent, removeStart)
                    fun shift(position: Long) = when {
                        position > end -> position - removeStart - removeEnd
                        position > indent + removeStart -> position - removeStart
                        position > indent -> indent
                        else -> position
                    }
                    selStart = shift(selStart)
                    selEnd = shift(selEnd)
                    uncommented++
                    continue
                }
                if (mode == CommentMode.UNCOMMENT) continue
                if (wraps) insert(endComment, end)
                insert(comment, indent)
                val added = comment.toByteArray().size
                if (selStart >= indent) selStart += added
                if (selEnd >= indent) selEnd += added
                if (wraps && selEnd > end + added) selEnd += endComment.toByteArray().size
            }
        }
        restoreSelection(selStart, selEnd, caret < anchor)
        if (mode == CommentMode.UNCOMMENT && uncommented == 0 && tokens.start != null) return blockUncomment(tokens)
        return true
    }

    /** The block tokens around the selection, or around the current line's text; with only a line token, comments the lines. */
    fun blockComment(tokens: CommentTokens, language: String = "") {
        val start = tokens.start
        val end = tokens.end
        if (start == null || end == null) {
            if (tokens.line != null) lineComment(CommentMode.COMMENT, tokens, language)
            return
        }
        var selStart = editor.selectionStart
        var selEnd = editor.selectionEnd
        val caretFirst = send(Sci.SCI_GETCURRENTPOS) < send(Sci.SCI_GETANCHOR)
        if (selStart == selEnd) {
            val line = line(selStart)
            selStart = send(Sci.SCI_GETLINEINDENTPOSITION, line)
            selEnd = lineEnd(line)
        }
        val open = "$start "
        undoGroup {
            insert(" $end", selEnd)
            insert(open, selStart)
        }
        val added = open.toByteArray().size
        restoreSelection(selStart + added, selEnd + added, caretFirst)
    }

    /** undoStreamComment: removes every block comment the selection is in or covers, with one space inside each token. */
    fun blockUncomment(tokens: CommentTokens, language: String = ""): Boolean {
        val open = tokens.start?.toByteArray()
        val close = tokens.end?.toByteArray()
        if (open == null || close == null) {
            return tokens.line != null && lineComment(CommentMode.UNCOMMENT, CommentTokens(line = tokens.line), language)
        }
        // The text is read once: a large one would otherwise be copied and searched again for each comment.
        val bytes = editor.utf8()
        val opens = Places(open, bytes)
        val closes = Places(close, bytes)
        fun enclosing(p: Int): Pair<Int, Int>? {
            val s = opens.last(p) ?: return null
            val e = closes.next(max(p, s + open.size)) ?: return null
            closes.last(p)?.let { if (it > s) return null }
            opens.next(p)?.let { if (it < e) return null }
            return s to e
        }
        fun isSpace(at: Int) = send(Sci.SCI_GETCHARAT, at.toLong()) == ' '.code.toLong()
        fun remove(at: Int, count: Int) {
            delete(at.toLong(), count.toLong())
            opens.deleted(at, count, editor)
            closes.deleted(at, count, editor)
        }
        var removed = false
        undoGroup {
            for (turn in 0 until 1000) {
                val selStart = editor.selectionStart.toInt()
                val selEnd = editor.selectionEnd.toInt()
                var pair = enclosing(selStart) ?: enclosing(selEnd)
                if (pair == null) {
                    val s = opens.next(selStart)
                    if (s != null && s < selEnd) pair = closes.next(s + open.size)?.let { s to it }
                }
                val (s, e) = pair ?: break
                val inside = s + open.size
                val end = if (e > inside && isSpace(e - 1)) e - 1 else e
                val start = if (inside < end && isSpace(inside)) inside + 1 else inside
                remove(end, e + close.size - end)
                remove(s, start - s)
                removed = true
            }
        }
        return removed
    }

    // endregion

    /**
     * The first call remembers the caret, the second selects from there (as a column in column mode). Answers the new
     * pending start; while one mode waits, the other one does nothing.
     */
    fun beginOrEndSelect(begin: SelectionBegin?, column: Boolean): SelectionBegin? {
        if (begin != null && begin.column != column) return begin
        val current = send(Sci.SCI_GETCURRENTPOS)
        if (begin == null) return SelectionBegin(current, column)
        val start = begin.position.coerceAtMost(editor.length)
        send(Sci.SCI_CHANGESELECTIONMODE, (if (column) Sci.SC_SEL_RECTANGLE else Sci.SC_SEL_STREAM).toLong())
        if (column) send(Sci.SCI_SETANCHOR, start) else send(Sci.SCI_SETSEL, start, current)
        return null
    }
}
