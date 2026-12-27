package app.inkpad.macro

import android.net.Uri
import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import app.inkpad.R
import app.inkpad.TestDocument
import app.inkpad.TestWorkbench
import app.inkpad.app.MemoryValues
import app.inkpad.app.WindowHost
import app.inkpad.edit.EditFeature
import app.inkpad.generated.Sci
import app.inkpad.instrumentation
import app.inkpad.onMain
import app.inkpad.search.SearchFeature
import app.inkpad.search.SearchMacroStep
import app.inkpad.search.SearchOptions
import app.inkpad.ui.InkpadApp
import app.inkpad.workbenchTest
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

private fun TestWorkbench.feature(): EditFeature = EditFeature(this).also {
    it.register(commands)
    feature = it
}

private val TestWorkbench.document get() = active as TestDocument

/** What is typed with the on-screen keyboard must play back as the same text. */
class MacroKeyboardDeviceTest {
    private fun roundTrip(before: String = "", caret: Int = before.length, type: TestDocument.() -> Unit) = workbenchTest {
        val edit = feature()
        val recorded = document
        recorded.text = before
        recorded.view.send(Sci.SCI_SETEMPTYSELECTION, caret, 0)
        edit.macros.startRecording()
        recorded.type()
        edit.macros.stopRecording()
        val expected = recorded.text

        val played = add("new 2", before)
        played.view.send(Sci.SCI_SETEMPTYSELECTION, caret, 0)
        edit.macros.play(edit.macros.recorder.steps, 1)
        assertEquals(edit.macros.recorder.steps.toString(), expected, played.text)
    }

    @Test fun composedWords() = roundTrip {
        view.compose("h")
        view.compose("hel")
        view.commit("hello ")
        view.compose("wor")
        view.compose("world")
        view.finishComposing()
        assertEquals("hello world", text)
    }

    @Test fun enterTabAndSeveralLines() = roundTrip {
        view.commit("a")
        view.commit("\n")
        view.commit("b\t")
        view.commit("c\nd")
        assertTrue(text, text.startsWith("a\nb"))
    }

    @Test fun backspaceAndComposingNothing() = roundTrip("abc") {
        view.deleteAround(1, 0)
        view.compose("zz")
        view.compose("")
        view.commit("")
        assertEquals("ab", text)
    }

    @Test fun correctingAWordThatIsAlreadyTyped() = roundTrip("teh cat", caret = 7) {
        view.markForReplacement(0, 3)
        view.compose("the")
        view.commit("the")
        assertEquals("the cat", text)
    }

    @Test fun correctingAWordAheadOfTheCaret() = roundTrip("teh cat", caret = 0) {
        view.markForReplacement(4, 7)
        view.commit("cow")
        view.markForReplacement(0, 3)
        view.commit("the")
        assertEquals("the cow", text)
    }

    @Test fun aKeyboardThatDeletesAWord() = roundTrip("one שתיים", caret = 14) {
        view.deleteAround(5, 0)
        view.commit("two")
        assertEquals("one two", text)
    }

    @Test fun typingOverASelection() = roundTrip("abcdef") {
        view.select(1, 3)
        view.send(Sci.SCI_SETEMPTYSELECTION, 6, 0)
        view.send(Sci.SCI_HOME)
        view.send(Sci.SCI_CHARRIGHT)
        view.send(Sci.SCI_CHARRIGHTEXTEND)
        view.send(Sci.SCI_CHARRIGHTEXTEND)
        view.compose("X")
        view.commit("XY")
        assertEquals("aXYdef", text)
    }
}

class MacroPlaybackDeviceTest {
    @Test fun commandsAreRecordedOnceAndPlayedAsOneUndoStep() = workbenchTest {
        val edit = feature()
        document.text = "a\nb\nc"
        edit.macros.startRecording()
        commands.perform("lineOperation:#1")
        document.view.send(Sci.SCI_LINEDOWN)
        edit.macros.stopRecording()
        assertEquals(listOf(MacroStep.command("lineOperation:", 1), MacroStep.scintilla(Sci.SCI_LINEDOWN)), edit.macros.recorder.steps)
        document.text = "x\ny"
        edit.macros.play(edit.macros.recorder.steps, 2)
        assertEquals("x\nx\nx\ny", document.text)
        document.view.send(Sci.SCI_UNDO)
        assertEquals("x\ny", document.text)
    }

    @Test fun runUntilTheEndOfTheFile() = workbenchTest {
        val edit = feature()
        document.text = "a\nb\nc"
        val steps = listOf(MacroStep.scintilla(Sci.SCI_HOME), MacroStep.text(Sci.SCI_REPLACESEL, "- "), MacroStep.scintilla(Sci.SCI_LINEDOWN))
        edit.macros.play(steps, null)
        assertEquals("- a\n- b\n- c", document.text)
    }

    @Test fun aTabOpenedWhileRecordingRecordsAndReadOnlyStaysUnchanged() = workbenchTest {
        val edit = feature()
        edit.macros.startRecording()
        val second = add("new 2")
        edit.onActiveDocument()
        second.view.commit("z")
        edit.macros.stopRecording()
        assertEquals(listOf(MacroStep.text(Sci.SCI_REPLACESEL, "z")), edit.macros.recorder.steps)
        second.view.commit("q")
        assertEquals(1, edit.macros.recorder.steps.size)
        second.isReadOnly = true
        edit.macros.play(edit.macros.recorder.steps, 1)
        assertEquals("zq", second.text)
    }

    @Test fun nothingPlaysWhileRecording() = workbenchTest {
        val edit = feature()
        edit.macros.play(emptyList(), 1)
        edit.macros.startRecording()
        edit.macros.play(listOf(MacroStep.text(Sci.SCI_REPLACESEL, "z")), 1)
        assertEquals(2, beeps)
        assertEquals("", document.text)
    }
}

/** Macros in the whole app: files are written and questions asked while one plays. */
class MacroInTheAppDeviceTest {
    @get:Rule val compose = createComposeRule()
    private val folder = File(instrumentation.targetContext.cacheDir, "macro-test")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var picking = 0
    private lateinit var app: InkpadApp
    private val window get() = app.window
    private val macros get() = window.features.filterIsInstance<EditFeature>().single().macros
    private val find get() = window.features.filterIsInstance<SearchFeature>().single().find

    @Before fun setUp() = onMain {
        folder.deleteRecursively()
        folder.mkdirs()
        val host = object : WindowHost {
            override fun pickFiles() = Unit
            override fun pickPlace(name: String) {
                picking++
            }
            override fun share(file: File) = Unit
            override fun pickFolder(onPicked: (Uri) -> Unit) = Unit
            override fun pickFile(onPicked: (Uri) -> Unit) = Unit
        }
        app = InkpadApp(instrumentation.targetContext, scope, File(folder, "state"), MemoryValues(), host)
    }

    @After fun tearDown() {
        onMain {
            window.release()
            scope.cancel()
        }
        folder.deleteRecursively()
    }

    private fun file(name: String) = File(folder, name)

    private fun open(vararg texts: Pair<String, String>) = runBlocking(Dispatchers.Main) {
        for ((name, text) in texts) window.openFile(Uri.fromFile(file(name).apply { writeText(text) }))
    }

    private fun until(what: String, condition: () -> Boolean) {
        val end = System.currentTimeMillis() + 10_000
        while (!onMain(condition)) {
            assertTrue(what, System.currentTimeMillis() < end)
            Thread.sleep(5)
        }
    }

    private fun play(vararg steps: MacroStep, times: Int = 1) = onMain { macros.play(steps.toList(), times) }
    private fun finished() = until("the macro ends") { !macros.isPlaying }
    private val text get() = onMain { String(window.active.view.utf8()) }
    private fun undo() = onMain { window.active.view.send(Sci.SCI_UNDO) }
    private fun undoDepth() = onMain { window.allDocuments.map { it.view.send(Sci.SCI_GETUNDOSEQUENCE) }.toSet() }

    private val type = MacroStep.text(Sci.SCI_REPLACESEL, "x")
    private val save = MacroStep.command("saveDocument:")
    private val close = MacroStep.command("closeTab:")

    private fun search(operation: SearchMacroStep.Operation, find: String, replace: String = "", directory: String = "") = MacroStep(
        StepKind.SEARCH,
        search = Json.encodeToJsonElement(SearchMacroStep(operation, find, replace, SearchOptions(), directory)).jsonObject,
    )

    @Test fun editSaveAndCloseWorksThroughTheTabs() {
        val names = (1..5).map { "$it.txt" }
        open(*names.map { it to it }.toTypedArray())
        play(type, save, close, times = 5)
        finished()
        assertEquals(names.map { "x$it" }, names.map { file(it).readText() })
        onMain {
            assertEquals("only an empty new document is left", listOf(true), window.allDocuments.map { it.isPristine })
            assertTrue(window.questions.isEmpty())
        }
    }

    @Test fun aSaveWithinAMacroLeavesOneUndoStep() {
        open("a.txt" to "a")
        play(type, save, type, times = 2)
        finished()
        assertEquals("xxxxa", text)
        assertEquals("xxxa", file("a.txt").readText())
        undo()
        assertEquals("a", text)
        onMain { assertTrue(window.active.isModified) }
        onMain { window.active.view.send(Sci.SCI_REDO) }
        assertEquals("xxxxa", text)
    }

    @Test fun aSaveThatIsCancelledEndsTheMacro() {
        play(type, save, close)
        until("the place is asked for") { picking == 1 }
        onMain {
            assertTrue(macros.isPlaying)
            macros.play(listOf(type), 1)
            macros.startRecording()
            window.commands.perform("closeTab:#0")
            window.commands.perform("startRecording:#0")
            assertFalse(macros.recorder.isRecording)
            assertTrue(window.questions.isEmpty())
            window.onPlaceChosen(null)
        }
        finished()
        assertEquals("the document stays, with one letter", "x", text)
        assertEquals(setOf(0L), undoDepth())
        onMain { assertEquals(instrumentation.targetContext.getString(R.string.edit_macro_cut_short), window.statusLine) }
    }

    @Test fun backEscapeAndTheEndOfTheWindowStopAMacro() {
        val escape = KeyEvent(0, 0, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ESCAPE, 0, 0)
        for (stop in listOf({ app.onBack() }, { app.onKey(escape) })) {
            play(type, save, close)
            onMain {
                assertTrue(app.takesBack)
                assertTrue(stop())
            }
            finished()
            onMain { assertFalse(app.takesBack) }
            assertEquals(setOf(0L), undoDepth())
        }
        // Endless work stays stoppable: the main thread is not kept.
        play(type, MacroStep.scintilla(Sci.SCI_DELETEBACK), times = 1_000_000_000)
        onMain {
            assertTrue(macros.isPlaying)
            assertTrue(app.onBack())
        }
        finished()
        play(type, save, close)
        onMain { window.release() }
        finished()
        onMain { window.onPlaceChosen(Uri.fromFile(file("late.txt"))) }
        assertFalse(file("late.txt").exists())
    }

    @Test fun nothingGetsBetweenTheStepsOfAWaitingMacro() {
        open("a.txt" to "a")
        play(MacroStep.command("newDocument:"), type, save, type)
        until("the place is asked for") { picking == 1 }
        onMain {
            val view = window.active.view
            assertFalse(checkNotNull(view.onCreateInputConnection(EditorInfo())).commitText("z", 1))
            view.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_Z))
            find.findText = "x"
            find.replaceText = "z"
            find.run(SearchMacroStep.Operation.REPLACE_ALL)
            assertEquals("x", String(view.utf8()))
            // A tab that comes to the front all the same, for example a file from another app.
            window.select(0, 0)
        }
        finished()
        assertEquals("a", text)
        assertEquals("a", file("a.txt").readText())
        assertEquals(setOf(0L), undoDepth())
        onMain {
            assertEquals(instrumentation.targetContext.getString(R.string.edit_macro_cut_short), window.statusLine)
            assertEquals(listOf("a", "x"), window.allDocuments.map { String(it.view.utf8()) })
            assertTrue(window.allDocuments.all { it.view.takesInput })
        }
    }

    @Test fun anotherDocumentInFrontWhileOneIsWrittenEndsTheMacro() {
        open("a.txt" to "a", "b.txt" to "b")
        onMain {
            macros.play(listOf(type, save, type, save), 1)
            window.select(0, 0)   // the file is being written now
        }
        finished()
        assertEquals("a", text)
        assertEquals("a", file("a.txt").readText())
        until("a save that has begun is finished") { !window.isBusy }
        assertEquals("xb", file("b.txt").readText())
    }

    /** On its name: the middle of so short a tab is next to its close button. */
    private fun tapTab() {
        compose.onNodeWithText("a.txt").performTouchInput { click(Offset(20f, centerY)) }
    }

    @Test fun theShieldKeepsTapsAwayAndItsButtonStopsTheMacro() {
        open("a.txt" to "a")
        compose.setContent { app.Content() }
        onMain { window.newDocument() }
        play(type, save, close)
        compose.waitForIdle()
        tapTab()
        assertEquals("x", text)
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("stopMacro").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("stopMacro").performClick()
        finished()
        compose.onNodeWithTag("playback").assertDoesNotExist()
        tapTab()
        compose.waitForIdle()
        assertEquals("a", text)
    }

    @Test fun aReplaceIsConfirmedAndDoneBeforeTheSave() {
        val replace = search(SearchMacroStep.Operation.REPLACE_ALL_IN_OPENED, "one", "two")
        open("a.txt" to "one")
        play(replace, save)
        until("it asks") { window.questions.isNotEmpty() }
        assertEquals("one", file("a.txt").readText())
        onMain { window.answer(window.questions.single(), 1) }
        finished()
        assertEquals("cancelled", "one", text)
        play(replace, save)
        onMain { window.answer(window.questions.single(), 0) }
        finished()
        assertEquals("two", file("a.txt").readText())
        onMain { assertFalse(window.active.isModified) }
    }

    @Test fun aSearchThatCannotRunEndsTheMacro() {
        open("a.txt" to "one")
        play(search(SearchMacroStep.Operation.FIND_IN_FILES, "one"), type)
        finished()
        assertEquals("no folder was chosen", "one", text)
    }

    @Test fun aRecordedFindIsTheSearchAndNothingElse() {
        open("a.txt" to "one two one two")
        onMain {
            macros.startRecording()
            find.findText = "two"
            find.run(SearchMacroStep.Operation.FIND_NEXT)
            find.run(SearchMacroStep.Operation.COUNT)
            find.run(SearchMacroStep.Operation.MARK_ALL)
            window.active.view.send(Sci.SCI_REPLACESEL, 0L, "2")
            find.replaceText = "2"
            find.run(SearchMacroStep.Operation.REPLACE)
            macros.stopRecording()
            val kinds = macros.recorder.steps.map { it.kind }
            assertEquals(List(3) { StepKind.SEARCH } + StepKind.SCINTILLA_STRING + StepKind.SEARCH, kinds)
        }
        open("b.txt" to "a longer text with two and two")
        onMain { macros.play(macros.recorder.steps.take(1) + macros.recorder.steps[3], 2) }
        finished()
        assertEquals("a longer text with 2 and 2", text)
    }

    @Test fun closingATabOfAClonedDocumentEndsItsUndoStep() {
        for (closesOriginal in listOf(true, false)) {
            open("a.txt" to "a")
            onMain {
                window.cloneToOtherView()
                if (closesOriginal) window.switchToOtherView()
                assertEquals(!closesOriginal, window.active.isClone)
            }
            play(type, close)
            finished()
            assertEquals("xa", text)
            assertEquals(setOf(0L), undoDepth())
            // Edits after the macro are steps of their own.
            onMain {
                window.active.view.send(Sci.SCI_INSERTTEXT, 0, "1")
                window.active.view.send(Sci.SCI_INSERTTEXT, 3, "2")
            }
            undo()
            undo()
            assertEquals("xa", text)
            undo()
            assertEquals("a", text)
            runBlocking(Dispatchers.Main) { window.close(window.active, asks = false) }
        }
    }

    @Test fun aNewDocumentAfterAClosedOneIsAStepOfItsOwn() {
        open("a.txt" to "a")
        play(type, save, close, MacroStep.command("newDocument:"), type, type)
        finished()
        assertEquals(setOf(0L), undoDepth())
        assertEquals("xx", text)
        undo()
        assertEquals("", text)
    }
}
