package app.inkpad.edit

import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class LineSorterTest {
    private fun sort(lines: List<String>, kind: SortKind, descending: Boolean = false) =
        LineSorter.order(lines, kind, descending, locale = Locale.US).map { lines[it] }

    @Test fun lexicographicIsByCodeUnitsAndIgnoringCaseKeepsTiesInOrder() {
        val lines = listOf("b", "B", "a", "A")
        assertEquals(listOf("A", "B", "a", "b"), sort(lines, SortKind.LEXICOGRAPHIC))
        assertEquals(listOf("a", "A", "b", "B"), sort(lines, SortKind.IGNORING_CASE))
        assertEquals(listOf("b", "B", "a", "A"), sort(lines, SortKind.IGNORING_CASE, descending = true))
        assertEquals(listOf("c", "b", "a"), sort(listOf("a", "c", "b"), SortKind.LEXICOGRAPHIC, descending = true))
    }

    @Test fun integersSortNaturally() {
        assertEquals(
            listOf("-5", "3", "007", "7", "abc", "item1", "item2", "item10"),
            sort(listOf("item10", "item2", "item1", "-5", "3", "007", "7", "abc"), SortKind.INTEGERS),
        )
        assertTrue(LineSorter.naturalCompare("007", "7") < 0)
        assertTrue(LineSorter.naturalCompare("-10", "-2") < 0)
    }

    @Test fun manyMixedLinesSortWithoutFailing() {
        val lines = List(3000) { listOf("-", "-1", "a-2", "007", "7", "x", "", "1-", "a1b-3", "--4")[it * 7 % 10] + it % 13 }
        assertEquals(lines.size, sort(lines, SortKind.INTEGERS).size)
        assertEquals(lines.size, sort(lines, SortKind.LOCALE).size)
    }

    @Test fun decimalsReadThePrefixAndPutOtherLinesFirstOrLast() {
        assertEquals(listOf("abc", "-1", "1e5", "2.5", "10"), sort(listOf("2.5", "abc", "-1", "10", "1e5"), SortKind.DECIMALS_DOT))
        assertEquals(listOf("1,25", "1,5"), sort(listOf("1,5", "1,25"), SortKind.DECIMALS_COMMA))
        assertEquals(listOf("2", "1", ""), sort(listOf("2", "", "1"), SortKind.DECIMALS_DOT, descending = true))
        assertEquals(2, assertThrows(SortException::class.java) { sort(listOf("1", "-", "2"), SortKind.DECIMALS_DOT) }.line)
    }

    @Test fun lengthLocaleReverseAndRandom() {
        assertEquals(listOf("a", "bb", "ccc"), sort(listOf("ccc", "a", "bb"), SortKind.LENGTH))
        assertEquals(listOf("file1", "File2", "file10"), sort(listOf("file10", "File2", "file1"), SortKind.LOCALE))
        assertEquals(listOf("3", "2", "1"), sort(listOf("1", "2", "3"), SortKind.REVERSE))
        assertEquals(setOf("1", "2", "3"), sort(listOf("1", "2", "3"), SortKind.RANDOMIZE).toSet())
    }

    @Test fun tabAndSpaceConversions() {
        fun spaces(line: String) = String(Whitespace.tabsToSpaces(line.toByteArray(), 4))
        fun tabs(line: String, leading: Boolean) = String(Whitespace.spacesToTabs(line.toByteArray(), 4, leading))
        assertEquals("a   b       c", spaces("a\tb\t\tc"))
        assertEquals("é   x", spaces("é\tx"))
        assertEquals("\tx\ty", tabs("    x   y", false))
        assertEquals("\tx       y", tabs("    x       y", true))
        assertEquals("abc d", tabs("abc d", false))
    }
}
