package app.inkpad.edit

import app.inkpad.engine.ScintillaView
import app.inkpad.generated.Sci
import app.inkpad.search.RegexTime
import app.inkpad.search.SearchGivenUpException
import app.inkpad.search.Span
import app.inkpad.search.attempt
import app.inkpad.search.undoStep
import java.io.ByteArrayOutputStream
import kotlin.math.max
import kotlin.math.min

enum class Trim { TRAILING, LEADING, BOTH }

enum class TabConversion { TAB_TO_SPACE, SPACE_TO_TAB_ALL, SPACE_TO_TAB_LEADING }

/**
 * upstream's Edit › Line Operations and Edit › Blank Operations on one editor. Each command is one undo step; "blank"
 * means space and tab only, as in upstream. Those that search throw [SearchGivenUpException], changing nothing.
 */
class LineOperations(private val editor: ScintillaView, private val clock: () -> Long = System::nanoTime) {
    private fun send(message: Int, wParam: Long = 0, lParam: Long = 0) = editor.send(message, wParam, lParam)

    /**
     * getSelectionLinesRange: the selection's lines, without the last one when the selection ends at its column 0; the
     * caret line when nothing is selected.
     */
    val selectionLines: LongRange
        get() {
            val end = editor.selectionEnd
            val first = line(editor.selectionStart)
            var last = line(end)
            if (last > first && end == lineStart(last)) last--
            return first..last
        }

    private val hasSelection: Boolean get() = editor.selectionEnd > editor.selectionStart
    private val isRectangular: Boolean
        get() = send(Sci.SCI_GETSELECTIONMODE).toInt().let { it == Sci.SC_SEL_RECTANGLE || it == Sci.SC_SEL_THIN }

    private fun line(position: Long) = send(Sci.SCI_LINEFROMPOSITION, position)
    private fun lineStart(line: Long) = send(Sci.SCI_POSITIONFROMLINE, line)
    private fun lineEnd(line: Long) = send(Sci.SCI_GETLINEENDPOSITION, line)
    private val lineCount: Long get() = send(Sci.SCI_GETLINECOUNT)
    private val length: Long get() = editor.length

    /** The document's line ending (getEOLString). */
    private val eol: String
        get() = when (send(Sci.SCI_GETEOLMODE).toInt()) {
            Sci.SC_EOL_CRLF -> "\r\n"
            Sci.SC_EOL_CR -> "\r"
            else -> "\n"
        }

    private fun replace(start: Long, end: Long, text: ByteArray) {
        send(Sci.SCI_SETTARGETRANGE, start, end)
        editor.replaceTarget(text)
    }

    private inline fun <T> undoGroup(body: () -> T): T = editor.undoStep(body)

    /** One undo step of searches, all taken back when one of them is given up. */
    private fun searching(start: Long, end: Long, work: () -> Unit) {
        val isDone = editor.attempt(Span(start, end)) {
            try {
                work()
                true
            } catch (_: SearchGivenUpException) {
                false
            }
        }
        if (!isDone) throw SearchGivenUpException()
    }

    /** Where the target's search found [pattern], or null. */
    private fun search(pattern: ByteArray): Long? {
        val found = editor.searchInTarget(pattern)
        if (found < -1) throw SearchGivenUpException()   // the patterns here are valid
        return found.takeIf { it >= 0 }
    }

    /** Replace-all of a Boost regex with nothing in the range; the range's new end, or null when nothing matched. */
    private fun deleteAll(pattern: String, from: Long, to: Long): Long? {
        val bytes = pattern.toByteArray()
        var start = from
        var end = to
        var changed = false
        var matches = 0
        val time = RegexTime(clock)
        send(Sci.SCI_SETSEARCHFLAGS, (Sci.SCFIND_REGEXP or Sci.SCFIND_POSIX).toLong())
        while (start <= end) {
            if (matches > 0 && time.isOver(start - end + to - from, matches)) throw SearchGivenUpException()
            send(Sci.SCI_SETTARGETRANGE, start, end)
            val found = search(bytes) ?: break
            matches++
            val matchEnd = send(Sci.SCI_GETTARGETEND)
            if (matchEnd == found) {   // never loop on an empty match
                start = found + 1
                continue
            }
            editor.replaceTarget(ByteArray(0))
            end -= matchEnd - found
            start = found
            changed = true
        }
        return end.takeIf { changed }
    }

    // region Line Operations

    fun duplicateLine() {
        send(Sci.SCI_LINEDUPLICATE)
    }

    fun moveLines(up: Boolean) {
        if (isRectangular) send(Sci.SCI_SETSELECTIONMODE, Sci.SC_SEL_STREAM.toLong())
        send(if (up) Sci.SCI_MOVESELECTEDLINESUP else Sci.SCI_MOVESELECTEDLINESDOWN)
    }

    /** The selected lines become one, each line end replaced by a space unless the line already ends with one. */
    fun joinLines() {
        val lines = selectionLines
        if (lines.last <= lines.first) return
        undoGroup {
            send(Sci.SCI_SETTARGETRANGE, lineStart(lines.first), lineEnd(lines.last))
            send(Sci.SCI_LINESJOIN)
        }
    }

    /** Re-flows the selected lines at the edge column, or at the window width when there is no edge. */
    fun splitLines() {
        if (send(Sci.SCI_GETSELECTIONS) != 1L) return
        val lines = selectionLines
        val start = lineStart(lines.first)
        val end = lineEnd(lines.last)
        send(Sci.SCI_SETSEL, start, end)
        var width = 0L
        val mode = send(Sci.SCI_GETEDGEMODE).toInt()
        if (mode != Sci.EDGE_NONE) {
            var column = send(Sci.SCI_GETEDGECOLUMN)
            if (mode == Sci.EDGE_MULTILINE) {
                var index = 0L
                while (true) {
                    val next = send(Sci.SCI_GETMULTIEDGECOLUMN, index++)
                    if (next < 0) break
                    column = next
                }
            }
            width = editor.send(Sci.SCI_TEXTWIDTH, Sci.STYLE_DEFAULT.toLong(), "P") * (column + 1)
        }
        undoGroup {
            send(Sci.SCI_SETTARGETRANGE, start, end)
            send(Sci.SCI_LINESSPLIT, width)
        }
    }

    /** The caret moves onto the new line. */
    fun insertBlankLine(above: Boolean) {
        val current = line(send(Sci.SCI_GETCURRENTPOS))
        val eol = eol
        if (above) {
            val at = if (current == 0L) 0 else lineStart(current) - eol.length
            editor.send(Sci.SCI_INSERTTEXT, at, eol)
            send(Sci.SCI_SETEMPTYSELECTION, lineStart(current))
        } else {
            val at = if (current == lineCount - 1) length else lineEnd(current) + eol.length
            editor.send(Sci.SCI_INSERTTEXT, at, eol)
            send(Sci.SCI_SETEMPTYSELECTION, lineStart(current + 1))
        }
    }

    /** Each run of identical lines (line endings included) keeps its first line. */
    fun removeConsecutiveDuplicateLines() {
        val range = if (hasSelection) selectionLines else 0L..lineCount - 1
        if (range.last <= range.first) return
        fun whole(line: Long) = editor.utf8(lineStart(line), lineStart(line + 1))
        undoGroup {
            var index = range.first
            var last = range.last
            while (index < last) {
                val current = whole(index)
                var runEnd = index + 1
                while (runEnd <= last && runEnd + 1 <= lineCount - 1 && whole(runEnd).contentEquals(current)) runEnd++
                if (runEnd > index + 1) {
                    send(Sci.SCI_DELETERANGE, lineStart(index + 1), lineStart(runEnd) - lineStart(index + 1))
                    last -= runEnd - index - 1
                }
                index++
            }
            // The last line has no line ending: compare it without the previous one's.
            if (last == lineCount - 1 && last > range.first) {
                val lastText = editor.utf8(lineStart(last), length)
                val previous = editor.utf8(lineStart(last - 1), lineEnd(last - 1))
                if (lastText.isNotEmpty() && lastText.contentEquals(previous)) {
                    send(Sci.SCI_DELETERANGE, lineStart(last - 1), lineStart(last) - lineStart(last - 1))
                }
            }
        }
    }

    /** Lines as byte ranges of [bytes], split at the line ending, as Swift's components(separatedBy:). */
    private fun split(bytes: ByteArray, eol: String): List<IntRange> {
        val end = eol.toByteArray()
        val lines = ArrayList<IntRange>()
        var start = 0
        var i = 0
        while (i + end.size <= bytes.size) {
            if (bytes[i] == end[0] && (end.size == 1 || bytes[i + 1] == end[1])) {
                lines += start until i
                i += end.size
                start = i
            } else {
                i++
            }
        }
        lines += start until bytes.size
        return lines
    }

    private fun join(bytes: ByteArray, lines: List<IntRange>, order: IntArray, eol: String, trailing: Boolean): ByteArray {
        val end = eol.toByteArray()
        val out = ByteArrayOutputStream(bytes.size + end.size)
        for ((n, index) in order.withIndex()) {
            if (n > 0) out.write(end)
            val line = lines[index]
            out.write(bytes, line.first, line.last - line.first + 1)
        }
        if (trailing) out.write(end)
        return out.toByteArray()
    }

    /** Every repeat of an earlier line goes, order kept, with upstream's handling of the final empty line. */
    fun removeDuplicateLines() {
        val range = if (hasSelection) selectionLines else 0L..lineCount - 1
        if (hasSelection && range.last <= range.first) return
        val wholeEnd = range.last == lineCount - 1
        val start = lineStart(range.first)
        val end = if (wholeEnd) length else lineStart(range.last + 1)
        val original = editor.utf8(start, end)
        val eol = eol
        var lines = split(original, eol)
        if (!wholeEnd && lines.last().isEmpty()) lines = lines.dropLast(1)
        // One byte to one character: lines compare exactly, whatever their encoding.
        val latin = String(original, Charsets.ISO_8859_1)
        val seen = HashSet<String>()
        val order = lines.indices.filter { seen.add(latin.substring(lines[it].first, lines[it].last + 1)) }.toIntArray()
        val joined = join(original, lines, order, eol, !wholeEnd)
        if (!joined.contentEquals(original)) undoGroup { replace(start, end, joined) }
    }

    /** Over the selection or the whole document; like upstream, the document's final line ending goes too. */
    fun removeEmptyLines(includingBlank: Boolean) {
        val selected = hasSelection
        var start = if (selected) editor.selectionStart else 0
        var end = if (selected) editor.selectionEnd else length
        val reachesEnd = end == length
        searching(start, end) {
            deleteAll(if (includingBlank) "^(?>[\\t ]*[\\r\\n]+)+" else "^[\\r\\n]+", start, end)?.let { end = it }
            if (reachesEnd) {
                val from = max(start, lineStart(max(lineCount - 2, 0)))
                val pattern = if (includingBlank) "[\\r\\n]+^[\\t ]*$|^[\\t ]+$" else "[\\r\\n]+^$"
                send(Sci.SCI_SETSEARCHFLAGS, (Sci.SCFIND_REGEXP or Sci.SCFIND_POSIX).toLong())
                send(Sci.SCI_SETTARGETRANGE, from, length)
                search(pattern.toByteArray())?.let { send(Sci.SCI_DELETERANGE, it, length - it) }
                end = length
            }
        }
        if (selected) {
            start = min(start, length)
            send(Sci.SCI_SETSEL, start, min(end, length))
        }
    }

    // endregion
    // region Sorting

    /**
     * Sorts, reverses or shuffles the selected lines (a single line does nothing), the lines of a column selection by
     * the selected columns, or the whole document. Throws [SortException], changing nothing.
     */
    fun sortLines(kind: SortKind, descending: Boolean = false) {
        var first = 0L
        var last = lineCount - 1
        var columns: IntRange? = null
        // Replacing the lines empties the selection, so what was selected is remembered.
        val selected = hasSelection
        if (send(Sci.SCI_GETSELECTIONS) > 1) {
            if (!isRectangular) return
            val anchor = send(Sci.SCI_GETRECTANGULARSELECTIONANCHOR)
            val caret = send(Sci.SCI_GETRECTANGULARSELECTIONCARET)
            first = min(line(anchor), line(caret))
            last = max(line(anchor), line(caret))
            val a = anchor - lineStart(line(anchor)) + send(Sci.SCI_GETRECTANGULARSELECTIONANCHORVIRTUALSPACE)
            val c = caret - lineStart(line(caret)) + send(Sci.SCI_GETRECTANGULARSELECTIONCARETVIRTUALSPACE)
            columns = min(a, c).toInt() until max(a, c).toInt()
        } else if (selected) {
            val lines = selectionLines
            if (lines.last <= lines.first) return
            first = lines.first
            last = lines.last
        }
        // upstream's Locale sort leaves an empty last line where it is.
        if (kind == SortKind.LOCALE && !selected && last > first && lineStart(last) == length) last--

        val start = lineStart(first)
        val documentEnd = last == lineCount - 1
        val end = if (documentEnd) length else lineStart(last + 1)
        val original = editor.utf8(start, end)
        val eol = eol
        var lines = split(original, eol)
        if (!documentEnd && lines.last().isEmpty()) lines = lines.dropLast(1)

        val keys = lines.map { line ->
            val size = line.last - line.first + 1
            val from = columns?.first ?: 0
            // An empty column range means from there to the end of the line.
            val to = columns?.let { if (it.isEmpty()) size else min(it.last + 1, size) } ?: size
            if (from >= to) "" else String(original, line.first + from, to - from, Charsets.UTF_8)
        }
        val joined = join(original, lines, LineSorter.order(keys, kind, descending), eol, !documentEnd)
        if (joined.contentEquals(original)) return
        undoGroup { replace(start, end, joined) }
        if (send(Sci.SCI_GETSELECTIONS) == 1L && selected) {
            send(Sci.SCI_SETSEL, lineStart(first), lineEnd(min(last, lineCount - 1)))
        }
    }

    // endregion
    // region Blank Operations

    /** Over the selected lines or everything. */
    fun trim(which: Trim) {
        if (isRectangular) return
        val selected = hasSelection
        val lines = selectionLines
        val start = if (selected) lineStart(lines.first) else 0
        val end = if (selected) lineEnd(lines.last) else length
        val pattern = when (which) {
            Trim.TRAILING -> "[\\t ]+$"
            Trim.LEADING -> "^[\\t ]+"
            Trim.BOTH -> "^[\\t ]+|[\\t ]+$"
        }
        val wasWhole = start == 0L && end == length
        var newEnd: Long? = null
        searching(start, end) { newEnd = deleteAll(pattern, start, end) }
        if (hasSelection || !wasWhole) newEnd?.let { send(Sci.SCI_SETSEL, start, it) }
    }

    fun eolToSpace() {
        if (isRectangular) return
        val start = if (hasSelection) editor.selectionStart else 0
        val end = if (hasSelection) editor.selectionEnd else length
        undoGroup {
            send(Sci.SCI_SETTARGETRANGE, start, end)
            send(Sci.SCI_LINESJOIN)
        }
    }

    fun trimAndEolToSpace() {
        if (isRectangular) return
        searching(0, length) {
            trim(Trim.BOTH)
            if (hasSelection) send(Sci.SCI_SETTARGETRANGE, editor.selectionStart, editor.selectionEnd)
            else send(Sci.SCI_SETTARGETRANGE, 0, length)
            send(Sci.SCI_LINESJOIN)
        }
    }

    /** Column-aware, with the document's tab width. */
    fun convertTabs(conversion: TabConversion) {
        if (isRectangular) return
        val lines = if (hasSelection) selectionLines else 0L..lineCount - 1
        val width = max(send(Sci.SCI_GETTABWIDTH).toInt(), 1)
        var changed = false
        undoGroup {
            // From the last line, so that the lines before keep their positions.
            for (index in lines.last downTo lines.first) {
                val start = lineStart(index)
                val end = lineEnd(index)
                val original = editor.utf8(start, end)
                val converted = when (conversion) {
                    TabConversion.TAB_TO_SPACE -> Whitespace.tabsToSpaces(original, width)
                    TabConversion.SPACE_TO_TAB_ALL -> Whitespace.spacesToTabs(original, width, leadingOnly = false)
                    TabConversion.SPACE_TO_TAB_LEADING -> Whitespace.spacesToTabs(original, width, leadingOnly = true)
                }
                if (!converted.contentEquals(original)) {
                    replace(start, end, converted)
                    changed = true
                }
            }
        }
        if (changed && hasSelection) send(Sci.SCI_SETSEL, lineStart(lines.first), lineEnd(lines.last))
    }

    // endregion
}
