package app.inkpad.edit

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import app.inkpad.TestWorkbench
import app.inkpad.app.MemoryValues
import app.inkpad.instrumentation
import app.inkpad.macro.RunMacroDialog
import app.inkpad.onMain
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class EditScreensTest {
    @get:Rule val compose = createComposeRule()

    @Test fun columnEditorRejectsWhatIsNotANumber() {
        var applied: ColumnEditorSettings? = null
        compose.setContent { MaterialTheme { ColumnEditorDialog(MemoryValues(), onClose = {}) { applied = it } } }
        compose.onNodeWithText("Initial number").performScrollTo().performTextReplacement("x")
        compose.onNodeWithText("OK").assertIsNotEnabled()
        compose.onNodeWithText("Initial number").performTextReplacement("5")
        compose.onNodeWithText("OK").assertIsEnabled().performClick()
        compose.waitForIdle()
        assertEquals(5L, applied?.initial)
    }

    @Test fun runAMacroANumberOfTimes() {
        var run: Pair<Int?, Int?>? = null
        compose.setContent { MaterialTheme { RunMacroDialog(true, listOf("Saved"), onDismiss = {}) { choice, times -> run = choice to times } } }
        compose.onNodeWithText("Times (1 to 9999)").performTextReplacement("0")
        compose.onNodeWithText("Run").assertIsNotEnabled()
        compose.onNodeWithText("Times (1 to 9999)").performTextReplacement("12")
        compose.onNodeWithText("Run").performClick()
        compose.waitForIdle()
        assertEquals(null to 12, run)
    }

    @Test fun shortcutMapperFiltersAndClearsAKey() {
        val bench = onMain { TestWorkbench() }
        val edit = onMain { EditFeature(bench).also { it.register(bench.commands) } }
        try {
            compose.setContent { MaterialTheme { edit.Overlays() } }
            onMain { edit.mapper.show(macrosPage = false) }
            compose.onNodeWithText("Filter").performTextInput("Duplicate Current")
            compose.onNodeWithText("Ctrl+D").assertIsDisplayed()
            compose.onNodeWithText("Duplicate Current Line").performClick()
            compose.onNodeWithText("Clear").performScrollTo().performClick()
            compose.onNodeWithText("OK").performClick()
            compose.waitForIdle()
            assertEquals(true, edit.shortcuts["lineOperation:#1"]?.isNone)
        } finally {
            onMain { bench.close() }
        }
        instrumentation.waitForIdleSync()
    }
}
