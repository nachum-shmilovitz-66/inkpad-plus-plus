package app.inkpad.search

import app.inkpad.R
import app.inkpad.generated.Sci
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SearchOptionsTest {
    @Test fun defaultsAreUpstreams() {
        val options = SearchOptions()
        assertEquals(SearchMode.NORMAL, options.mode)
        assertTrue(options.wrapAround)
        assertTrue(options.inAllSubfolders)
        assertEquals(0L, options.searchFlags)
    }

    @Test fun regexModeIgnoresWholeWordAndBackward() {
        val options = SearchOptions(mode = SearchMode.REGEX, wholeWord = true, backward = true, matchCase = true, dotMatchesNewline = true)
        assertEquals(false, options.effectiveWholeWord)
        assertEquals(false, options.effectiveBackward)
        val expected = Sci.SCFIND_MATCHCASE.toLong() or Sci.SCFIND_REGEXP.toLong() or Sci.SCFIND_POSIX.toLong() or BoostFlags.DOT_MATCHES_NEWLINE
        assertEquals(expected, options.searchFlags)
    }

    @Test fun dotMatchesNewlineOnlyCountsInRegexMode() {
        assertEquals(Sci.SCFIND_WHOLEWORD.toLong(), SearchOptions(wholeWord = true, dotMatchesNewline = true).searchFlags)
    }

    @Test fun missingKeysKeepTheirDefaults() {
        val options = Json.decodeFromString<SearchOptions>("""{"mode":"extended","matchCase":true}""")
        assertEquals(SearchOptions(mode = SearchMode.EXTENDED, matchCase = true), options)
    }

    @Test fun onlyExtendedModeReadsEscapes() {
        assertEquals("a\\n", SearchOptions().prepared("a\\n"))
        assertEquals("a\n", SearchOptions(mode = SearchMode.EXTENDED).prepared("a\\n"))
    }
}

class ExtendedEscapesTest {
    private fun converted(text: String) = ExtendedEscapes.convert(text)

    @Test fun simpleEscapes() = assertEquals("\r\n\t\u0000\\", converted("\\r\\n\\t\\0\\\\"))

    @Test fun numericEscapes() = assertEquals("AAAAא", converted("\\b01000001\\o101\\d065\\x41\\u05D0"))

    @Test fun malformedEscapesStayAsWritten() {
        assertEquals("\\x4", converted("\\x4"))
        assertEquals("\\xZZ", converted("\\xZZ"))
        assertEquals("\\d9A9", converted("\\d9A9"))
        assertEquals("\\q\\", converted("\\q\\"))
    }
}

class FindHistoryTest {
    @Test fun mostRecentFirstWithoutDuplicatesIgnoringCase() {
        val history = FindHistory().adding("one").adding("two").adding("ONE").adding("")
        assertEquals(listOf("ONE", "two"), history.items)
    }

    @Test fun savesTheTenMostRecentShortEntries() {
        var history = FindHistory()
        for (i in 1..12) history = history.adding("entry $i")
        history = history.adding("x".repeat(2048))
        assertEquals(10, history.saved.size)
        assertEquals("entry 12", history.saved.first())
    }
}

class SearchMessagesTest {
    @Test fun longTextIsShortenedByCodePoints() {
        assertEquals("a".repeat(32), SearchMessages.abbreviated("a".repeat(32)))
        assertEquals("a".repeat(28) + "...", SearchMessages.abbreviated("a".repeat(33)))
        assertEquals("😀".repeat(28) + "...", SearchMessages.abbreviated("😀".repeat(40)))
    }

    @Test fun theHintIsForNarrowedSearches() {
        assertNull(SearchMessages.hint(SearchOptions()))
        assertNotNull(SearchMessages.hint(SearchOptions(matchCase = true)))
        assertNotNull(SearchMessages.hint(SearchOptions(wrapAround = false)))
        assertNull(SearchMessages.hint(SearchOptions(mode = SearchMode.REGEX, wholeWord = true)))
    }

    @Test fun incrementalStatusTexts() {
        assertNull(incrementalStatus(IncrementalSearch.Status.FOUND, null, null))
        assertNotNull(incrementalStatus(IncrementalSearch.Status.NOT_FOUND, null, null))
        assertEquals(listOf("2", "5"), incrementalStatus(IncrementalSearch.Status.FOUND, 2, 5)?.args)
        assertEquals(2, incrementalStatus(IncrementalSearch.Status.END_REACHED, 1, 5)?.args?.size)
        // Right up to the limit, then only that there are more.
        assertEquals(listOf("9,999", "10,000"), incrementalStatus(IncrementalSearch.Status.FOUND, 9_999, 10_000)?.args)
        val many = Phrase.of(R.string.search_or_more, "10,000")
        assertEquals(Phrase.of(R.string.search_nth_of, "3", many), incrementalStatus(IncrementalSearch.Status.FOUND, 3, 10_001))
        assertEquals(many, incrementalStatus(IncrementalSearch.Status.FOUND, null, 10_001))
        assertEquals(SearchMessages.tooComplex.text, incrementalStatus(IncrementalSearch.Status.GIVEN_UP, null, null))
    }

    @Test fun goToReadsLeadingDigits() {
        assertNull(GoTo.parse("  "))
        assertEquals(12L, GoTo.parse(" 12x3 "))
        assertEquals(0L, GoTo.parse("-4"))
    }
}

class SearchMacroStepTest {
    @Test fun theJsonHasEveryKeyOfTheDesktops() {
        val step = SearchMacroStep(SearchMacroStep.Operation.FIND_ALL_IN_CURRENT, "a", options = SearchOptions())
        val json = Json.encodeToString(SearchMacroStep.serializer(), step)
        val keys = Json.parseToJsonElement(json).jsonObject
        assertEquals(setOf("operation", "findText", "replaceText", "options", "directory", "filters"), keys.keys)
        assertEquals(
            setOf(
                "mode", "matchCase", "wholeWord", "wrapAround", "backward", "inSelection", "dotMatchesNewline", "bookmarkLine", "purge",
                "inAllSubfolders", "inHiddenFolders",
            ),
            keys.getValue("options").jsonObject.keys,
        )
        assertTrue("\"findAllInCurrent\"" in json && "\"normal\"" in json)
        assertEquals(step, Json.decodeFromString(SearchMacroStep.serializer(), json))
    }
}
