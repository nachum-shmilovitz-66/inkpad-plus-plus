package app.inkpad.macro

import app.inkpad.TestDocument
import app.inkpad.TestWorkbench
import app.inkpad.edit.EditFeature
import app.inkpad.generated.Sci
import app.inkpad.workbenchTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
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
