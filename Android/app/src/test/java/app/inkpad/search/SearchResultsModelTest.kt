package app.inkpad.search

import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

private object PlainTexts : ResultsTexts {
    override fun searchHeader(term: String, hits: Int, files: Int, searched: Int, inSelection: Boolean, mode: String) =
        "Search \"$term\" ($hits/$files/$searched${if (inSelection) " selection" else ""}) $mode"
    override fun fileHeader(path: String, hits: Int) = "  $path ($hits)"
    override fun linePrefix(number: String) = "Line $number: "
    override fun modeLabel(options: SearchOptions) = "[Normal]"
    override fun title(hits: Int?) = "Results $hits"
}

class SearchResultsModelTest {
    private fun hit(line: Long, text: String) =
        SearchResultHit("a.txt", null, line, listOf(Span(0, 1)), "\tLine ${line + 1}: $text", listOf(Span(9, 10)))

    private fun block(name: String, vararg hits: SearchResultHit) =
        SearchResultsBlock("Search $name", listOf(SearchResultsFile("a.txt", null, "  a.txt", hits.toList())), hits.size)

    @Test fun rendersNewestSearchFirstWithAFinalEmptyLine() {
        val model = SearchResultsModel()
        model.add(block("old", hit(0, "x")), purge = false)
        model.add(block("new", hit(1, "y")), purge = false)
        val (text, lines) = model.render()
        assertEquals("Search new\r\n  a.txt\r\n\tLine 2: y\r\nSearch old\r\n  a.txt\r\n\tLine 1: x\r\n", text)
        assertEquals(PaneLine.Hit(0, 0, 0), lines[2])
        assertEquals(PaneLine.End, lines.last())
    }

    @Test fun purgeKeepsOnlyTheNewSearch() {
        val model = SearchResultsModel()
        model.add(block("old", hit(0, "x")), purge = false)
        model.add(block("new", hit(1, "y")), purge = true)
        assertEquals(1, model.blocks.size)
    }

    @Test fun removingTheLastHitRemovesItsFile() {
        val model = SearchResultsModel()
        model.add(block("s", hit(0, "x"), hit(1, "y")), purge = false)
        model.remove(PaneLine.Hit(0, 0, 0))
        assertEquals(1, model.blocks[0].files[0].hits.size)
        model.remove(PaneLine.Hit(0, 0, 0))
        assertTrue(model.blocks[0].files.isEmpty())
        model.remove(PaneLine.SearchHeader(0))
        assertTrue(model.blocks.isEmpty())
    }

    @Test fun copiedLinesDropThePrefixAndRepeats() {
        val model = SearchResultsModel()
        model.add(block("s", hit(0, "same: text"), hit(1, "same: text"), hit(2, "other")), purge = false)
        assertEquals("same: text\r\nother", model.copiedLines(listOf(PaneLine.SearchHeader(0))))
        assertEquals("other", model.copiedLines(listOf(PaneLine.Hit(0, 0, 2))))
    }

    @Test fun eachDocumentIsNamedOnce() {
        val model = SearchResultsModel()
        model.add(block("s", hit(0, "x"), hit(1, "y")), purge = false)
        val lines = listOf(PaneLine.FileHeader(0, 0), PaneLine.Hit(0, 0, 1), PaneLine.End)
        assertEquals(listOf("a.txt" to null), model.documents(lines))
    }

    @Test fun theNumberIsAlignedToTheWidestLine() {
        assertEquals("\tLine    7: ", SearchResultsFormat.hitPrefix(PlainTexts, 6, 1234))
    }

    @Test fun longLinesAreCutOnACharacterBoundary() {
        val cut = SearchResultsFormat.hitText("\t", "é".repeat(1500).toByteArray())
        assertTrue(cut.endsWith(" ..."))
        assertTrue(cut.toByteArray().size <= SearchResultsFormat.CUT_BYTES + 4)
        assertTrue('\uFFFD' !in cut)
        assertEquals("\tshort", SearchResultsFormat.hitText("\t", "short".toByteArray()))
        assertTrue(SearchResultsFormat.hitText("", "a".repeat(5000).toByteArray()).length <= SearchResultsFormat.LINE_CHARACTER_LIMIT + 4)
    }

    @Test fun theHeaderShowsTheTermWithoutLineBreaks() {
        val header = SearchResultsFormat.searchHeader(PlainTexts, "a\r\nb", 3, 1, 2, false, SearchOptions())
        assertEquals("Search \"ab\" (3/1/2) [Normal]", header)
        assertEquals("1,234,567", SearchResultsFormat.commafy(1234567, Locale.US))
    }
}
