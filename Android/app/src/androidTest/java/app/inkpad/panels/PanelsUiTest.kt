package app.inkpad.panels

import android.content.res.Configuration
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.foundation.layout.Row
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.click
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import app.inkpad.generated.Sci
import app.inkpad.onMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

class PanelsUiTest {
    @get:Rule val compose = createComposeRule()

    private val fixture = PanelsFixture()
    private lateinit var panels: PanelsFeature

    /** A folder in memory is enough for the screens. */
    private object Folders : WorkspaceFiles {
        override fun keepAccess(root: String) {}
        override fun rootId(root: String) = "top"
        override fun rootEntry(root: String) = WorkspaceEntry("top", "Project", true)
        override fun list(root: String, folder: String) =
            Listing(if (folder == "top") listOf(WorkspaceEntry("top/readme.txt", "readme.txt", false)) else emptyList())
        override fun documentUri(root: String, id: String) = "content://app.inkpad.test/$id"
        override fun path(root: String, id: String) = "/$id"
        override fun ancestors(root: String, document: String): List<String>? = null
    }

    @Before fun setUp() {
        panels = fixture.feature(Folders)
    }

    @After fun tearDown() = fixture.close(panels)

    private fun show(width: Int) = compose.setContent {
        val configuration = Configuration(LocalConfiguration.current).apply { screenWidthDp = width }
        CompositionLocalProvider(LocalConfiguration provides configuration) {
            MaterialTheme {
                if (width >= PanelsFeature.WIDE_DP) {
                    Row {
                        panels.LeftDock()
                        panels.RightDock()
                    }
                } else {
                    Row {
                        panels.BottomDock()
                        panels.NarrowMap()
                    }
                }
            }
        }
    }

    @Test fun theFunctionListFiltersAndJumps() {
        val source = "int alpha(void) {\n}\n\nint gamma(void) {\n}\n"
        val document = onMain { fixture.bench.add("code.c", source, "c") }
        onMain { panels.show(Panel.FUNCTION_LIST) }
        show(400)
        compose.waitUntil(5000) { panels.functionList.rows.size == 3 }
        compose.onNodeWithText("gamma(void)").performClick()
        assertEquals(source.indexOf("gamma").toLong(), onMain { document.view.send(Sci.SCI_GETCURRENTPOS) })
        compose.onNodeWithContentDescription("Search").performTextInput("alp")
        compose.onNodeWithText("alpha(void)").assertIsDisplayed()
        compose.onNodeWithText("gamma(void)").assertDoesNotExist()
        compose.onNodeWithContentDescription("Close Function List").performClick()
        assertTrue(onMain { Panel.FUNCTION_LIST !in panels.visible })
    }

    @Test fun theWorkspaceOpensAFileAndHasItsMenu() {
        show(400)
        onMain { panels.openFolder() }
        compose.waitUntil(5000) { panels.workspace.rows.size == 2 }
        compose.onNodeWithText("readme.txt").performClick()
        assertEquals(listOf("content://app.inkpad.test/top/readme.txt"), onMain { fixture.bench.opened.map { it.toString() } })
        compose.onNodeWithText("readme.txt").performTouchInput { longClick() }
        compose.onNodeWithText("Copy File Name").performClick()
        assertEquals(listOf("readme.txt"), fixture.copied)
        compose.onNodeWithText("Project").performTouchInput { longClick() }
        compose.onNodeWithText("Remove All").performClick()
        compose.onNodeWithText("No folder yet. Add one to see its files here.").assertIsDisplayed()
    }

    @Test fun aWideWindowDocksAtBothSides() {
        onMain {
            fixture.narrow = false
            fixture.bench.add("long.txt", (1..300).joinToString("\n") { "line $it" })
            panels.openFolder()
            panels.show(Panel.DOCUMENT_MAP)
            panels.show(Panel.FUNCTION_LIST)
        }
        show(1000)
        compose.onNodeWithText("Folder as Workspace").assertIsDisplayed()
        compose.onNodeWithContentDescription("Close Document Map").assertExists()
        compose.onNodeWithContentDescription("Close Function List").assertExists()
    }

    @Test fun theNarrowMapScrollsTheEditorOnTouch() {
        val document = onMain { fixture.bench.add("long.txt", (1..900).joinToString("\n") { "line $it" }) }
        onMain { panels.show(Panel.DOCUMENT_MAP) }
        show(400)
        compose.waitForIdle()
        compose.onNodeWithContentDescription("Document Map").performTouchInput { click(bottomCenter.copy(y = bottom - 20f)) }
        compose.waitForIdle()
        assertTrue(onMain { document.view.send(Sci.SCI_GETFIRSTVISIBLELINE) > 0 })
    }
}
