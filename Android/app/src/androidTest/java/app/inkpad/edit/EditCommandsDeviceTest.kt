package app.inkpad.edit

import android.util.Log
import app.inkpad.EditorHost
import app.inkpad.editorTest
import app.inkpad.engine.ScintillaView
import app.inkpad.generated.Sci
import app.inkpad.search.SearchGivenUpException
import kotlin.random.Random
import kotlin.system.measureTimeMillis
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

private fun EditorHost.select(start: Long, end: Long) = view.select(start, end)
private fun EditorHost.caret(position: Long) = view.send(Sci.SCI_SETEMPTYSELECTION, position, 0)
private fun EditorHost.selection() = view.selectionStart to view.selectionEnd
private fun EditorHost.undo() = view.send(Sci.SCI_UNDO, 0L, 0L)

private fun EditorHost.rectangle(anchor: Long, caret: Long) {
    view.send(Sci.SCI_SETRECTANGULARSELECTIONANCHOR, anchor, 0)
    view.send(Sci.SCI_SETRECTANGULARSELECTIONCARET, caret, 0)
}

class LineOperationsDeviceTest {
    private fun run(text: String, expected: String, caretAt: Long = 0, work: LineOperations.(ScintillaView) -> Unit) = editorTest {
        this.text = text
        caret(caretAt)
        LineOperations(view).work(view)
        assertEquals(expected, this.text)
        undo()
        assertEquals("one undo step", text, this.text)
    }

    @Test fun duplicateMoveAndJoin() {
        run("a\nb", "a\na\nb") { duplicateLine() }
        run("a\nb\nc", "b\na\nc", caretAt = 2) { moveLines(up = true) }
        run("a\nb\nc", "a\nc\nb", caretAt = 2) { moveLines(up = false) }
        editorTest {
            text = "one\ntwo \nthree\nfour"
            select(1, 12)
            LineOperations(view).joinLines()
            assertEquals("one two three\nfour", text)
        }
    }

    @Test fun blankLines() {
        run("a\nb", "a\n\nb", caretAt = 2) { insertBlankLine(above = true) }
        run("a\nb", "\na\nb") { insertBlankLine(above = true) }
        run("a\nb", "a\n\nb") { insertBlankLine(above = false) }
        run("a\nb", "a\nb\n", caretAt = 2) { insertBlankLine(above = false) }
        run("a\n\n \nb\n\n", "a\n \nb") { removeEmptyLines(includingBlank = false) }
        run("a\n\n \t\nb\n  \n", "a\nb") { removeEmptyLines(includingBlank = true) }
    }

    @Test fun linesThatTakeTooLongAreLeftAlone() = editorTest {
        val original = "a\n\n".repeat(50)
        text = original
        caret(1)
        view.send(Sci.SCI_REPLACESEL, 0L, "b")
        var now = 0L
        val operations = LineOperations(view) { now.also { now += 2_000_000_000 } }
        assertThrows(SearchGivenUpException::class.java) { operations.removeEmptyLines(includingBlank = true) }
        assertEquals("ab" + original.drop(1), text)
        text = "a \n".repeat(50)
        assertThrows(SearchGivenUpException::class.java) { operations.trimAndEolToSpace() }
        assertEquals("a \n".repeat(50), text)
        assertEquals("nothing to save", 0L, view.send(Sci.SCI_GETMODIFY) + view.send(Sci.SCI_GETUNDOSEQUENCE))
    }

    @Test fun duplicates() {
        run("a\na\nb\na\na", "a\nb\na") { removeConsecutiveDuplicateLines() }
        run("a\nb\na\nb\nc", "a\nb\nc") { removeDuplicateLines() }
        run("a\r\nb\r\na", "a\r\nb") {
            it.send(Sci.SCI_SETEOLMODE, Sci.SC_EOL_CRLF.toLong(), 0L)
            removeDuplicateLines()
        }
    }

    @Test fun sorting() {
        run("b\nc\na\n", "\na\nb\nc") { sortLines(SortKind.LEXICOGRAPHIC) }
        run("b\nc\na\n", "a\nb\nc\n") { sortLines(SortKind.LOCALE) }
        run("1\n2\n3", "3\n2\n1") { sortLines(SortKind.REVERSE) }
        editorTest {
            text = "z\nc\nb\na"
            select(2, 5)
            LineOperations(view).sortLines(SortKind.LEXICOGRAPHIC)
            assertEquals("z\nb\nc\na", text)
            assertEquals(2L to 5L, selection())
        }
        editorTest {   // a column selection sorts by its columns
            text = "x3\ny1\nz2"
            rectangle(1, 8)
            LineOperations(view).sortLines(SortKind.INTEGERS)
            assertEquals("y1\nz2\nx3", text)
        }
        editorTest {
            text = "1\nx-\n2"
            text = "1\n-\n2"
            val error = runCatching { LineOperations(view).sortLines(SortKind.DECIMALS_DOT) }.exceptionOrNull()
            assertEquals(2, (error as SortException).line)
            assertEquals("1\n-\n2", text)
        }
    }

    @Test fun splitAtTheEdge() = editorTest {
        text = "aaa bbb ccc ddd eee fff"
        view.send(Sci.SCI_SETEDGEMODE, Sci.EDGE_LINE.toLong(), 0L)
        view.send(Sci.SCI_SETEDGECOLUMN, 8L, 0L)
        LineOperations(view).splitLines()
        assertTrue(text, text.lines().size > 1)
        assertEquals("aaa bbb ccc ddd eee fff", text.replace("\n", ""))
    }

    @Test fun blankOperations() {
        run("  a  \n\tb\t", "  a\n\tb") { trim(Trim.TRAILING) }
        run("  a  \n\tb\t", "a  \nb\t") { trim(Trim.LEADING) }
        run("  a  \n\tb\t", "a\nb") { trim(Trim.BOTH) }
        run("a\nb\nc", "a b c") { eolToSpace() }
        run(" a \n b ", "a b") { trimAndEolToSpace() }
        run("\ta", "    a") { it.send(Sci.SCI_SETTABWIDTH, 4L, 0L); convertTabs(TabConversion.TAB_TO_SPACE) }
        run("        a    b", "\t\ta\t b") { it.send(Sci.SCI_SETTABWIDTH, 4L, 0L); convertTabs(TabConversion.SPACE_TO_TAB_ALL) }
        run("    a    b", "\ta    b") { it.send(Sci.SCI_SETTABWIDTH, 4L, 0L); convertTabs(TabConversion.SPACE_TO_TAB_LEADING) }
    }

    @Test fun twentyMegabytes() = editorTest {
        val count = 500_000
        val original = buildString { repeat(count) { append("line ").append(it % 1000 * 7919 % 1000).append(" of a long document..........\n") } }
        assertTrue(original.length > 18_000_000)
        text = original
        LineOperations(view).sortLines(SortKind.LEXICOGRAPHIC)
        assertEquals((count + 1).toLong(), view.send(Sci.SCI_GETLINECOUNT, 0L, 0L))
        undo()
        assertEquals(original.length.toLong(), view.length)
        LineOperations(view).removeDuplicateLines()
        assertEquals(1001L, view.send(Sci.SCI_GETLINECOUNT, 0L, 0L))
        undo()
        assertEquals(original.length.toLong(), view.length)
    }
}

class EditCommandsDeviceTest {
    @Test fun convertCaseKeepsTheSelections() = editorTest {
        text = "abc def"
        select(0, 3)
        EditCommands(view).convertCase(CaseConversion.UPPER)
        assertEquals("ABC def", text)
        assertEquals(0L to 3L, selection())
        view.send(Sci.SCI_SETSELECTION, 7L, 4L)
        view.send(Sci.SCI_ADDSELECTION, 2L, 0L)
        EditCommands(view).convertCase(CaseConversion.INVERT)
        assertEquals("abC DEF", text)
        assertEquals(2L, view.send(Sci.SCI_GETSELECTIONS, 0L, 0L))
        undo()
        assertEquals("ABC def", text)
    }

    @Test fun indent() = editorTest {
        view.send(Sci.SCI_SETTABWIDTH, 4L, 0L)
        view.send(Sci.SCI_SETUSETABS, 0L, 0L)
        text = "abc"
        caret(1)
        EditCommands(view).indent(increase = true)
        assertEquals("    abc", text)
        assertEquals(5L to 5L, selection())
        EditCommands(view).indent(increase = false)
        assertEquals("abc", text)
        text = "a\nb"
        select(0, 3)
        EditCommands(view).indent(increase = true)
        assertEquals("    a\n    b", text)
    }

    private val c = CommentTokens("//", "/*", "*/")

    private fun comment(text: String, expected: String, start: Long = 0, end: Long = start, work: EditCommands.() -> Unit) = editorTest {
        this.text = text
        select(start, end)
        EditCommands(view).work()
        assertEquals(expected, this.text)
    }

    @Test fun lineComments() {
        comment("  a\n\n  b", "  // a\n\n  // b", 0, 8) { lineComment(CommentMode.TOGGLE, c) }
        comment("  // a\n\n  //b", "  a\n\n  b", 0, 13) { lineComment(CommentMode.TOGGLE, c) }
        comment("a", "// a") { lineComment(CommentMode.COMMENT, c) }
        comment("a /* b */", "a b", 5) { lineComment(CommentMode.UNCOMMENT, c) }
        comment("<a>", "<!-- <a> -->") { lineComment(CommentMode.TOGGLE, CommentTokens(start = "<!--", end = "-->")) }
        comment("<!-- <a> -->", "<a>") { lineComment(CommentMode.TOGGLE, CommentTokens(start = "<!--", end = "-->")) }
        comment("a", "a") { lineComment(CommentMode.TOGGLE, CommentTokens()) }
    }

    @Test fun blockComments() {
        comment("one two", "one /* two */", 4, 7) { blockComment(c) }
        comment("  x", "  /* x */", 2) { blockComment(c) }
        comment("one /* two */", "one two", 8) { blockUncomment(c) }
        comment("/* a */ b /* c */", "a b c", 0, 17) { blockUncomment(c) }
        comment("a /* é */", "a é", 0, 10) { blockUncomment(c) }
        comment("x", "# x") { blockComment(CommentTokens(line = "#")) }
        comment("/* */x", "x", 0, 6) { blockUncomment(c) }
    }

    /** What Block Uncomment did when it read the whole text again for each comment. */
    private fun EditorHost.uncommentSlowly() {
        for (turn in 0 until 1000) {
            val now = view.utf8().toString(Charsets.ISO_8859_1)
            val (from, to) = view.selectionStart.toInt() to view.selectionEnd.toInt()
            fun last(token: String, before: Int) = if (before < 2) -1 else now.lastIndexOf(token, before - 2)
            fun enclosing(p: Int): Pair<Int, Int>? {
                val open = last("/*", p)
                val close = if (open < 0) -1 else now.indexOf("*/", maxOf(p, open + 2))
                val next = now.indexOf("/*", p)
                return if (close < 0 || last("*/", p) > open || next in 0 until close) null else open to close
            }
            val first = now.indexOf("/*", from)
            val inside = if (first < 0 || first >= to) -1 else now.indexOf("*/", first + 2)
            val (open, close) = enclosing(from) ?: enclosing(to) ?: if (inside < 0) return else first to inside
            val end = if (close > open + 2 && now[close - 1] == ' ') close - 1 else close
            val start = if (open + 2 < end && now[open + 2] == ' ') open + 3 else open + 2
            view.send(Sci.SCI_DELETERANGE, end.toLong(), close + 2L - end)
            view.send(Sci.SCI_DELETERANGE, open.toLong(), start.toLong() - open)
        }
    }

    @Test fun uncommentingFindsWhatReadingTheTextAgainWouldFind() = editorTest {
        val random = Random(7)
        val pieces = listOf("/*", "*/", "/* ", " */", "/", "*", " ", "a", "é", "\n")
        repeat(1500) {
            val original = List(random.nextInt(1, 25)) { pieces.random(random) }.joinToString("")
            val ends = List(2) { random.nextInt(original.length + 1) }.map { original.take(it).toByteArray().size.toLong() }.sorted()
            fun result(work: () -> Unit): Pair<String, Pair<Long, Long>> {
                text = original
                select(ends[0], ends[1])
                work()
                return text to selection()
            }
            assertEquals("$original $ends", result { uncommentSlowly() }, result { EditCommands(view).blockUncomment(c) })
        }
    }

    @Test fun uncommentingALargeTextReadsItOnce() = editorTest {
        text = "/* a comment */ and some code that follows it\n".repeat(400_000)
        view.send(Sci.SCI_SELECTALL)
        val time = measureTimeMillis { EditCommands(view).blockUncomment(c) }
        Log.i("EditPerf", "uncomment 1000 of 400,000 comments in ${view.length shr 20} MB: $time ms")
        val left = text
        assertTrue(left.startsWith("a comment and some code"))
        // Not with a Regex: Android copies the whole text for each match.
        assertEquals("a thousand at a time", 399_000, generateSequence(left.indexOf("/*")) { left.indexOf("/*", it + 1) }.takeWhile { it >= 0 }.count())
        assertTrue("$time ms", time < 10_000)
    }

    @Test fun beginEndSelect() = editorTest {
        text = "abcd\nefgh"
        val commands = EditCommands(view)
        caret(1)
        val begin = commands.beginOrEndSelect(null, column = false)!!
        caret(7)
        assertEquals("the other mode waits", begin, commands.beginOrEndSelect(begin, column = true))
        assertNull(commands.beginOrEndSelect(begin, column = false))
        assertEquals(1L to 7L, selection())
        caret(1)
        val column = commands.beginOrEndSelect(null, column = true)
        caret(8)
        assertNull(commands.beginOrEndSelect(column, column = true))
        assertTrue(view.send(Sci.SCI_SELECTIONISRECTANGLE, 0L, 0L) != 0L)
    }
}

class ColumnEditorDeviceTest {
    private val one = ColumnEditorSettings(initial = 1, increase = 1)

    @Test fun fromTheCaretDownAtItsColumn() = editorTest {
        text = "ab\nabcdef\na\nxyz"
        caret(5)
        ColumnEditor.apply(one, view)
        assertEquals("ab\nab1cdef\na 2\nxy3z", text)
        undo()
        assertEquals("ab\nabcdef\na\nxyz", text)
    }

    @Test fun replacesTheColumnSelection() = editorTest {
        text = "aXXb\naXXb\naXXb\n"
        rectangle(1, 13)
        ColumnEditor.apply(ColumnEditorSettings(mode = ColumnEditorSettings.Mode.TEXT, text = "--"), view)
        assertEquals("a--b\na--b\na--b\n", text)
        assertEquals(3L, view.send(Sci.SCI_GETSELECTIONS, 0L, 0L))
        undo()
        assertEquals("aXXb\naXXb\naXXb\n", text)
    }
}
