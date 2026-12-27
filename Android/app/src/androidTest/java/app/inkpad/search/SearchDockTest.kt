package app.inkpad.search

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.inkpad.TestDocument
import app.inkpad.TestWorkbench
import app.inkpad.generated.Sci
import app.inkpad.onMain
import app.inkpad.ui.WIDE
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SearchDockTest {
    @get:Rule val compose = createComposeRule()

    private lateinit var bench: TestWorkbench
    private lateinit var search: SearchFeature

    @Before fun setUp() {
        onMain {
            bench = TestWorkbench()
            search = bench.searchFeature()
            (bench.active as TestDocument).text = "one two one"
        }
    }

    @After fun tearDown() {
        onMain {
            search.release()
            bench.close()
        }
    }

    private fun show(work: () -> Unit) {
        onMain(work)
        compose.setContent {
            MaterialTheme {
                // The panel lays itself out for the window's width: a wide one has room for one long row.
                val isWide = LocalConfiguration.current.screenWidthDp >= WIDE
                Column(if (isWide) Modifier.fillMaxSize() else Modifier.width(360.dp).fillMaxHeight()) {
                    search.BottomDock()
                    search.Overlays()
                }
            }
        }
        compose.waitForIdle()
    }

    private fun height(tag: String): Dp = compose.onNodeWithTag(tag).getUnclippedBoundsInRoot().let { it.bottom - it.top }

    @Test fun findPanelIsOneRowAndItsButtonsSearch() {
        show { search.find.show(FindReplaceModel.Tab.FIND) }
        assertTrue("collapsed Find takes one row", height("findPanel") <= 72.dp)
        compose.onNodeWithTag("findNext").assertHeightIsAtLeast(48.dp).performClick()
        compose.runOnIdle { assertEquals("one", bench.active.view.text(bench.active.view.selectionStart, bench.active.view.selectionEnd)) }
        compose.onNodeWithTag("options").performClick()
        compose.onNodeWithTag("matchCase").performScrollTo().assertIsDisplayed().performClick()
        compose.runOnIdle { assertTrue(search.find.options.matchCase) }
        compose.onNodeWithTag("modeRegex").performScrollTo().performClick()
        compose.onNodeWithTag("wholeWord").assertIsNotEnabled()
        compose.onNodeWithTag("closeFind").performClick()
        compose.onNodeWithTag("findPanel").assertDoesNotExist()
    }

    @Test fun replaceTypesAndReplacesAll() {
        show {
            search.find.show(FindReplaceModel.Tab.REPLACE)
            search.find.findText = "one"
        }
        assertTrue("two rows", height("findPanel") <= 128.dp)
        compose.onNodeWithTag("replace").performTextInput("1")
        compose.onNodeWithTag("replaceAll").performClick()
        compose.onNodeWithText("Replace All: 2 occurrences were replaced in entire file").assertIsDisplayed()
        compose.runOnIdle { assertEquals("1 two 1", (bench.active as TestDocument).text) }
    }

    @Test fun findInFilesAndMarkShowTheirCommands() {
        show { search.find.show(FindReplaceModel.Tab.FIND_IN_FILES) }
        compose.onNodeWithTag("folder").assertIsDisplayed()
        compose.onNodeWithTag("findAllInFiles").assertIsDisplayed()
        compose.runOnIdle { search.find.show(FindReplaceModel.Tab.MARK) }
        compose.onNodeWithTag("markAll").assertIsDisplayed()
        compose.onNodeWithTag("bookmarkLine").assertExists()
    }

    @Test fun incrementalBarSearchesAsYouType() {
        show { search.incremental.open() }
        compose.onNodeWithTag("incremental").performTextInput("two")
        compose.onNodeWithTag("incrementalStatus").assertTextEquals("1/1")
        compose.runOnIdle { assertEquals(4L, bench.active.view.selectionStart) }
        compose.onNodeWithTag("closeIncremental").performClick()
        compose.onNodeWithTag("incrementalBar").assertDoesNotExist()
    }

    @Test fun resultsPanelShowsAndCloses() {
        show {
            search.find.findText = "one"
            search.find.run(SearchMacroStep.Operation.FIND_ALL_IN_CURRENT)
        }
        compose.onNodeWithTag("results").assertIsDisplayed()
        compose.onNodeWithTag("nextResult").performClick()
        compose.runOnIdle { assertEquals(3L, bench.active.view.selectionEnd) }
        compose.onNodeWithTag("resultsMenu").performClick()
        compose.onNodeWithText("Word wrap long lines").performClick()
        compose.runOnIdle { assertTrue(search.results.wrapLongLines) }
        compose.onNodeWithTag("closeResults").performClick()
        compose.onNodeWithTag("resultsPanel").assertDoesNotExist()
    }

    @Test fun aTapOnAResultOpensIt() {
        show {
            (bench.active as TestDocument).text = "a\nb one"
            search.find.findText = "one"
            search.find.run(SearchMacroStep.Operation.FIND_ALL_IN_CURRENT)
        }
        val point = onMain {
            val view = search.results.view
            // The third line of the pane is the hit; a little below its top, past the line's prefix.
            val start = view.ask(Sci.SCI_POSITIONFROMLINE, 2)
            val density = view.resources.displayMetrics.density
            Offset(view.ask(Sci.SCI_POINTXFROMPOSITION, 0, start + 9) * density, (view.ask(Sci.SCI_POINTYFROMPOSITION, 0, start) + 6) * density)
        }
        compose.onNodeWithTag("results").performTouchInput { click(point) }
        compose.waitForIdle()
        compose.runOnIdle { assertEquals(4L to 7L, bench.active.view.selectionStart to bench.active.view.selectionEnd) }
    }

    @Test fun goToDialog() {
        show { search.goTo.open() }
        compose.onNodeWithTag("goTo").performTextInput("1")
        compose.onNodeWithTag("go").performClick()
        compose.onNodeWithTag("goTo").assertDoesNotExist()
    }
}
