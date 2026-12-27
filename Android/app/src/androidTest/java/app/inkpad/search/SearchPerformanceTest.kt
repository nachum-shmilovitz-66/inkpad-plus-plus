package app.inkpad.search

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.inkpad.editorTest
import app.inkpad.generated.Sci
import app.inkpad.workbenchTest
import kotlin.system.measureTimeMillis
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** A 20 MB document with a match on every tenth line. The times go to the log under the tag SearchPerf. */
@RunWith(AndroidJUnit4::class)
class SearchPerformanceTest {
    private val document: String = buildString {
        var line = 0
        while (length < 20 * 1024 * 1024) {
            append(if (line % 10 == 0) "value needle = " else "value hay    = ").append(line++).append(" // some ordinary code\n")
        }
    }
    private val matches = document.lineSequence().count { "needle" in it }

    private fun timed(name: String, limit: Long, work: () -> Unit) {
        val time = measureTimeMillis(work)
        Log.i("SearchPerf", "$name: $time ms ($matches matches)")
        assertTrue("$name took $time ms", time < limit)
    }

    @Test fun countMarkAndReplaceAll() = editorTest {
        text = document
        val engine = SearchEngine(view)
        val all = SearchEngine.AllOutcome.Done(matches, SearchScope.ENTIRE_FILE)
        timed("count", 5_000) { assertEquals(all, engine.count("needle", SearchOptions())) }
        timed("count regex", 10_000) { engine.count("need\\w+", SearchOptions(mode = SearchMode.REGEX)) }
        timed("mark all with bookmarks", 10_000) { Marker(view).markAll("needle", SearchOptions(), bookmarkLine = true, purge = false) }
        timed("find not found", 5_000) { engine.findNext("absent text", SearchOptions()) }
        timed("replace all", 30_000) { engine.replaceAll("needle", "thread", SearchOptions()) }
    }

    /** What the time limit of regex operations must leave room for. */
    @Test fun regexWithMillionsOfMatchesGoesOnToItsEnd() = editorTest {
        val regex = SearchOptions(mode = SearchMode.REGEX)
        text = document
        val engine = SearchEngine(view)
        val letters = document.count { it == 'e' }
        val all = SearchEngine.AllOutcome.Done(letters, SearchScope.ENTIRE_FILE)
        Log.i("SearchPerf", "$letters times the letter e")
        timed("count regex e", 120_000) { assertEquals(all, engine.count("[e]", regex)) }
        timed("replace all regex e", 240_000) { assertEquals(all, engine.replaceAll("[e]", "ee", regex)) }
    }

    /** The operations that have no limit, on a letter that is everywhere; each is asked for by a button, not by typing. */
    @Test fun aLetterWithMillionsOfMatches() = workbenchTest {
        val search = searchFeature()
        (active as app.inkpad.TestDocument).text = document
        val letters = document.count { it == 'e' }
        Log.i("SearchPerf", "$letters times the letter e")
        timed("incremental, one letter", 1_500) { search.incremental.type("e") }
        assertEquals("1/10,000+", context.resolve(search.incremental.status!!))
        search.incremental.toggleHighlightAll()
        timed("incremental, one letter, highlighted", 1_500) { search.incremental.type("e") }
        timed("incremental, not found", 5_000) { search.incremental.type("eq") }
        search.incremental.close()
        search.find.findText = "e"
        timed("count e", 60_000) { search.find.run(SearchMacroStep.Operation.COUNT) }
        timed("mark all e", 120_000) { search.find.run(SearchMacroStep.Operation.MARK_ALL) }
        search.release()
    }

    @Test fun findAllAndTheResultsPanel() = workbenchTest {
        val search = searchFeature()
        (active as app.inkpad.TestDocument).text = document
        search.find.findText = "needle"
        timed("find all with results panel", 20_000) { search.find.run(SearchMacroStep.Operation.FIND_ALL_IN_CURRENT) }
        assertEquals(matches.toLong() + 3, search.results.view.ask(Sci.SCI_GETLINECOUNT))
        timed("next result", 5_000) { search.results.step(true) }
        search.results.clearAll()
        search.find.findText = "e"
        timed("find all e with results panel", 240_000) { search.find.run(SearchMacroStep.Operation.FIND_ALL_IN_CURRENT) }
        val used = Runtime.getRuntime().let { it.totalMemory() - it.freeMemory() shr 20 }
        Log.i("SearchPerf", "memory after find all e: $used of ${Runtime.getRuntime().maxMemory() shr 20} MB")
        search.release()
    }
}
