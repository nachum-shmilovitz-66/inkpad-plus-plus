package app.inkpad

import android.app.UiAutomation
import android.content.Intent
import android.net.Uri
import android.view.KeyEvent
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import app.inkpad.app.StoredValues
import app.inkpad.commands.CommandEntry
import app.inkpad.commands.MenuEntry
import app.inkpad.commands.SubmenuEntry
import app.inkpad.generated.Sci
import app.inkpad.ui.MainActivity
import app.inkpad.ui.WIDE
import app.inkpad.update.UpdateCenter
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/** The whole app, as its parts are put together. */
class AppTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val context get() = instrumentation.targetContext
    private lateinit var scenario: ActivityScenario<MainActivity>

    @Before fun setUp() {
        forget()
        StoredValues(context)[UpdateCenter.LOOK_KEY] = "false"
    }

    @After fun tearDown() {
        if (::scenario.isInitialized) scenario.close()
        forget()
    }

    private fun forget() {
        File(context.filesDir, "state").deleteRecursively()
        context.getSharedPreferences("settings", 0).edit().clear().commit()
    }

    private fun launch(intent: Intent = Intent(Intent.ACTION_MAIN)) {
        scenario = ActivityScenario.launch(intent.setClass(context, MainActivity::class.java))
        compose.waitForIdle()
    }

    private fun <T> activity(work: (MainActivity) -> T): T {
        var result: Result<T>? = null
        scenario.onActivity { result = runCatching { work(it) } }
        compose.waitForIdle()
        return result!!.getOrThrow()
    }

    private val text: String get() = activity { String(it.editor.active.view.utf8()) }
    private fun type(text: String) = activity { it.editor.active.view.send(Sci.SCI_REPLACESEL, 0L, text) }
    private fun perform(id: String) = activity { it.editor.commands.perform(id) }
    private fun back() {
        instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        compose.waitForIdle()
    }

    private fun string(id: Int) = context.getString(id)

    @Test fun everyMenuItemIsACommandAndNoShortcutIsTakenTwice() {
        launch()
        activity { activity ->
            val commands = activity.editor.commands
            val seen = mutableSetOf<String>()
            fun walk(entries: List<MenuEntry>) {
                for (entry in entries) when (entry) {
                    is CommandEntry -> {
                        assertTrue("${entry.id} is not registered", commands[entry.id] != null)
                        assertTrue(entry.title ?: commands[entry.id]!!.title, (entry.title ?: commands[entry.id]!!.title).isNotBlank())
                        seen += entry.id
                    }
                    is SubmenuEntry -> walk(entry.entries())
                    else -> Unit
                }
            }
            walk(activity.app.menus())
            assertTrue("only ${seen.size} commands in the menus", seen.size > 150)
            val taken = commands.all.mapNotNull { command -> commands.shortcut(command.id)?.let { it to command.id } }.groupBy({ it.first }, { it.second })
            assertEquals(emptyList<List<String>>(), taken.values.filter { it.size > 1 })
        }
    }

    @Test fun aRecordedReplacePlaysAgain() {
        launch()
        type("one one one one")
        perform("startRecording:#0")
        activity {
            it.editor.active.view.send(Sci.SCI_DOCUMENTSTART)
            it.editor.commands.perform("showReplacePanel:#0")
        }
        compose.onNodeWithTag("find").performTextInput("one")
        compose.onNodeWithTag("replace").performTextInput("two")
        compose.onNodeWithTag("replaceAll").performClick()
        assertEquals("two two two two", text)
        perform("startRecording:#0")
        type(" one")
        perform("playbackMacro:#0")
        assertEquals(0, Regex("one").findAll(text).count())
    }

    private fun waitForKeyboard(isShown: Boolean) = compose.waitUntil(10_000) {
        activity { ViewCompat.getRootWindowInsets(it.window.decorView)!!.isVisible(WindowInsetsCompat.Type.ime()) == isShown }
    }

    @Test fun theKeyboardGoesWhenSearchResultsAppear() {
        launch()
        type("one two one")
        repeat(2) {   // the second finds as much as the first
            perform("showFindPanel:#0")
            compose.onNodeWithTag("find").performTextReplacement("one")
            waitForKeyboard(true)
            compose.onNodeWithTag("options").performClick()
            compose.onNodeWithText(string(R.string.search_find_all_current)).performClick()
            compose.onNodeWithTag("resultsPanel").assertIsDisplayed()
            waitForKeyboard(false)
            Thread.sleep(500)
            waitForKeyboard(false)
        }
    }

    @Test fun backClosesPanelsBeforeTheApp() {
        launch()
        perform("showFindPanel:#0")
        compose.onNodeWithTag("findPanel").assertIsDisplayed()
        // The first Back may only put the keyboard away. On a slow device it is still on its way in, or out again.
        waitForKeyboard(true)
        back()
        if (activity { it.app.takesBack }) {
            waitForKeyboard(false)
            back()
        }
        compose.onNodeWithTag("findPanel").assertDoesNotExist()
        assertEquals(Lifecycle.State.RESUMED, scenario.state)
        assertFalse(activity { it.app.takesBack })
    }

    @Test fun theKeyboardTakesTheRoomOfAPanelNotOfTheText() {
        assumeTrue("a wide window has its panels at the sides", context.resources.configuration.screenWidthDp < WIDE)
        launch()
        perform("toggleFunctionList:#0")
        val panel = compose.onNodeWithContentDescription("Close Function List")
        panel.assertIsDisplayed()
        fun keyboard(show: Boolean) {
            activity {
                val view = it.editor.active.view
                view.requestFocus()
                val controller = WindowCompat.getInsetsController(it.window, view)
                if (show) controller.show(WindowInsetsCompat.Type.ime()) else controller.hide(WindowInsetsCompat.Type.ime())
            }
            waitForKeyboard(show)
        }
        keyboard(true)
        panel.assertDoesNotExist()
        fun height() = activity { it.editor.active.view.height / it.resources.displayMetrics.density }
        try {
            compose.waitUntil(5_000) { height() > 200 }
        } catch (e: ComposeTimeoutException) {
            throw AssertionError("only ${height()} dp for the text", e)
        }
        keyboard(false)
        panel.assertIsDisplayed()
        // Typing in the panel itself keeps it.
        compose.onNode(hasContentDescription("Search") and hasSetTextAction()).performClick()
        waitForKeyboard(true)
        panel.assertIsDisplayed()
    }

    /** The app laid itself out while Android measured the window; the editor with the focus left it then, and the app ended. */
    @Test fun turningTheDeviceKeepsBothViewsAndTheFocus() {
        launch()
        type("some text")
        for (command in listOf("cloneToOtherView:#0", "toggleFunctionList:#0", "toggleDocumentMap:#0")) perform(command)
        assertTrue(activity { it.editor.isSplit })
        compose.waitUntil(5_000) { activity { it.editor.activeView == 1 && it.editor.active.view.isFocused } }   // typing goes to the clone
        try {
            for (view in 0..1) for (rotation in listOf(UiAutomation.ROTATION_FREEZE_90, UiAutomation.ROTATION_FREEZE_0)) {
                activity { it.editor.panes[view].tabs.active!!.view.requestFocus() }
                val before = activity { it.window.decorView.width }
                instrumentation.uiAutomation.setRotation(rotation)
                compose.waitUntil(10_000) { activity { it.window.decorView.width } != before }
                compose.waitForIdle()
                activity {
                    val views = it.editor.panes.map { pane -> pane.tabs.active!!.view }
                    assertTrue("view $view lost the focus", views[view].isFocused)
                    assertEquals(view, it.editor.activeView)
                    for (each in views) assertTrue("a view is gone", each.isAttachedToWindow && each.width > 0 && each.height > 0)
                }
            }
        } finally {
            instrumentation.uiAutomation.setRotation(UiAutomation.ROTATION_UNFREEZE)
        }
    }

    @Test fun theGearOpensSettingsWithHelpAndUpdates() {
        launch()
        compose.onNodeWithContentDescription(string(R.string.help_gear)).performClick()
        val isWide = context.resources.configuration.screenWidthDp >= WIDE
        for (card in listOf(R.string.help_updates, R.string.help_feedback_command, R.string.help_about_command)) {
            // A wide window has two plain columns, and its last lazy list is the tabs behind the page.
            if (isWide) compose.onNodeWithText(string(card)).performScrollTo()
            else compose.onAllNodes(hasScrollToNodeAction()).onLast().performScrollToNode(hasText(string(card)))
        }
        back()
        assertEquals(Lifecycle.State.RESUMED, scenario.state)
        perform("orderFrontStandardAboutPanel:#0")
        compose.onNodeWithText("Shmilovitz", substring = true).assertExists()
    }

    @Test fun textSurvivesANewWindowAndANewStart() {
        launch()
        type("not saved")
        scenario.recreate()
        compose.waitUntil(10_000) { text == "not saved" }
        scenario.close()
        launch()
        compose.waitUntil(10_000) { text == "not saved" }
        assertTrue(activity { it.editor.active.isModified })
    }

    @Test fun textAndFilesSharedByOtherAppsOpenInTabs() {
        launch(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, "shared words"))
        compose.waitUntil(10_000) { text == "shared words" }
        fun share(uri: Uri) = activity {
            it.startActivity(Intent(Intent.ACTION_SEND).setClass(context, MainActivity::class.java).setType("text/plain").putExtra(Intent.EXTRA_STREAM, uri))
        }
        share(Uri.parse("content://app.inkpad.test.lent/file"))
        compose.waitUntil(10_000) { text == "def lent(): pass\n" }
        assertEquals("python", activity { it.editor.active.language.name })
        // Neither a file: address nor Inkpad's own provider: both could name the app's own files.
        val before = activity { it.editor.allDocuments.size }
        val own = File(File(context.cacheDir, "feedback").apply { mkdirs() }, "own.txt").apply { writeText("own") }
        share(Uri.fromFile(own))
        share(androidx.core.content.FileProvider.getUriForFile(context, "${context.packageName}.help.files", own))
        Thread.sleep(500)
        assertEquals(before, activity { it.editor.allDocuments.size })
        own.delete()
    }

    @Test fun aHardwareKeyboardTypesIntoTheDocumentButNotBehindAPage() {
        launch()
        compose.waitUntil(5_000) { activity { it.editor.active.view.isFocused } }
        instrumentation.sendStringSync("ab")
        compose.waitUntil(5_000) { text == "ab" }
        perform("showHelp:#0")
        instrumentation.sendStringSync("cd")
        back()
        compose.waitUntil(5_000) { activity { it.editor.active.view.isFocused } }
        instrumentation.sendStringSync("e")
        compose.waitUntil(5_000) { text == "abe" }
    }

    @Test fun theStatusBarGoesToALineAndTurnsOvertypeOn() {
        launch()
        compose.onNodeWithTag("status.TYPING").performScrollTo().performClick()
        assertEquals(1L, activity { it.editor.active.view.send(Sci.SCI_GETOVERTYPE) })
        compose.onNodeWithText(string(R.string.status_overtype)).assertExists()
        compose.onNodeWithTag("status.POSITION").performScrollTo().performClick()
        compose.onNodeWithTag("goTo").assertIsDisplayed()
    }
}
