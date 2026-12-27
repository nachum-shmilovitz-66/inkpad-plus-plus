package app.inkpad.macro

import app.inkpad.generated.Sci
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MacroRecorderTest {
    private val recorder = MacroRecorder()

    private fun typed(text: String, eol: Int = Sci.SC_EOL_LF) = recorder.scintillaMessage(Sci.SCI_REPLACESEL, 0, 1, text.toByteArray(), eol)

    @Test fun lineBreaksBecomeNewLineOnceForCrLf() {
        recorder.start()
        typed("\r", Sci.SC_EOL_CRLF)
        typed("\n", Sci.SC_EOL_CRLF)
        typed("a", Sci.SC_EOL_CRLF)
        recorder.stop()
        assertEquals(listOf(MacroStep.scintilla(Sci.SCI_NEWLINE), MacroStep.text(Sci.SCI_REPLACESEL, "a")), recorder.steps)
    }

    @Test fun recordableCommandsAreRecordedAsThemselves() {
        recorder.start()
        recorder.commandWillRun("lineOperation:")
        recorder.scintillaMessage(Sci.SCI_LINEDUPLICATE, 0, 0, null, 0)
        recorder.commandDidRun("lineOperation:", 1)
        recorder.commandWillRun("showGoTo:")
        recorder.commandDidRun("showGoTo:", 0)
        recorder.scintillaMessage(Sci.SCI_LINEDOWN, 0, 0, null, 0)
        recorder.stop()
        assertEquals(listOf(MacroStep.command("lineOperation:", 1), MacroStep.scintilla(Sci.SCI_LINEDOWN)), recorder.steps)
    }

    @Test fun nothingIsRecordedWhenStoppedAndWhatOnlyLoadingSendsNever() {
        typed("x")
        recorder.start()
        recorder.scintillaMessage(Sci.SCI_CLEARALL, 0, 0, null, 0)
        recorder.scintillaMessage(Sci.SCI_APPENDTEXT, 4, 1, "file".toByteArray(), 0)
        recorder.stop()
        typed("y")
        assertTrue(recorder.steps.isEmpty())
    }

    @Test fun searchStepsAndSaved() {
        val search = JsonObject(mapOf("operation" to JsonPrimitive("findNext")))
        recorder.start()
        recorder.record(search)
        recorder.stop()
        assertEquals(search, recorder.steps.single().search)
        recorder.markSaved()
        assertTrue(recorder.recordingSaved)
        recorder.start()
        assertFalse(recorder.recordingSaved)
    }

    private class Sent : MacroTarget {
        val messages = mutableListOf<String>()
        override fun send(message: Int, wParam: Long, lParam: Long) {
            messages += "$message $wParam $lParam"
        }

        override fun send(message: Int, wParam: Long, bytes: ByteArray) {
            messages += "$message $wParam ${String(bytes)}"
        }
    }

    @Test fun aSearchsOwnMessagesAreNotRecorded() {
        val search = JsonObject(mapOf("operation" to JsonPrimitive("findNext")))
        recorder.start()
        recorder.record(search) { recorder.scintillaMessage(Sci.SCI_GOTOPOS, 40, 0, null, 0) }
        recorder.scintillaMessage(Sci.SCI_LINEDOWN, 0, 0, null, 0)
        recorder.stop()
        assertEquals(listOf(StepKind.SEARCH, StepKind.SCINTILLA), recorder.steps.map { it.kind })
        assertEquals(Sci.SCI_LINEDOWN, recorder.steps[1].message)
    }

    @Test fun aCancelledStepEndsThePlayback() = runBlocking {
        val target = Sent()
        val steps = listOf(MacroStep.command("saveDocument:"), MacroStep.scintilla(Sci.SCI_LINEDOWN))
        assertFalse(recorder.play(steps, { target }, { _, _ -> false }, { true }))
        assertEquals(emptyList<String>(), target.messages)
        val search = listOf(MacroStep(StepKind.SEARCH, search = JsonObject(emptyMap())), MacroStep.command("saveDocument:"))
        var saves = 0
        assertFalse(recorder.play(search, { target }, { _, _ -> true.also { saves++ } }, { false }))
        assertEquals(0, saves)
        assertFalse("no editor", recorder.play(steps, { null }, { _, _ -> true }, { true }))
        var plays = 0
        assertFalse(MacroRecorder.runUntilEndOfFile({ 9 }, { 0 }, { false.also { plays++ } }))
        assertEquals(1, plays)
    }

    @Test fun playbackSkipsWhatCannotBeRecorded() = runBlocking {
        val target = Sent()
        val commands = mutableListOf<String>()
        val searches = mutableListOf<JsonObject>()
        val isDone = recorder.play(
            listOf(
                MacroStep.scintilla(Sci.SCI_SETREADONLY, 1), MacroStep.text(Sci.SCI_SETTEXT, "zzz"),
                MacroStep.scintilla(Sci.SCI_DOCUMENTEND), MacroStep.text(Sci.SCI_ADDTEXT, "é"),
                MacroStep.command("orderFrontStandardAboutPanel:"), MacroStep.command("undo:"),
                MacroStep(StepKind.SEARCH, search = JsonObject(emptyMap())),
            ),
            { target }, { action, tag -> commands.add("$action$tag") }, { searches.add(it) },
        )
        assertEquals(listOf("${Sci.SCI_DOCUMENTEND} 0 0", "${Sci.SCI_ADDTEXT} 2 é"), target.messages)
        assertEquals(listOf("undo:0"), commands)
        assertEquals(1, searches.size)
        assertTrue(isDone)
    }

    @Test fun runUntilTheEndVisitsEveryLineOnce() = runBlocking {
        var line = 0L
        var plays = 0
        MacroRecorder.runUntilEndOfFile({ 3 }, { line }, {
            plays++
            if (line < 2) line++
            true
        })
        assertEquals(3, plays)
    }
}

class MacroStoreTest {
    private val folder: File = Files.createTempDirectory("macros").toFile()
    private val file = File(folder, "macros.json")
    private val defaults = listOf(Macro("Default", listOf(MacroStep.command("saveDocument:")), "s", 7))

    @After fun tearDown() {
        folder.deleteRecursively()
    }

    @Test fun startsWithTheDefaultsAndKeepsChanges() {
        val store = MacroStore(file, defaults)
        assertEquals(defaults, store.macros)
        assertTrue(store.add(Macro("Mine", listOf(MacroStep.text(Sci.SCI_REPLACESEL, "z")), "9", 1)))
        assertEquals(listOf("Default", "Mine"), MacroStore(file, defaults).macros.map { it.name })
        store.replace(1, store.macros[1].copy(name = "Renamed"))
        store.remove(0)
        assertEquals(listOf("Renamed"), MacroStore(file, defaults).macros.map { it.name })
        store.remove(0)
        assertTrue(MacroStore(file, defaults).macros.isEmpty())
    }

    @Test fun readsAndWritesTheMacsFile() {
        file.writeText(
            """[{"name":"Mac","key":"d","modifiers":1048576,"steps":[{"kind":2,"message":0,"wParam":0,"lParam":0,"tag":1,""" +
                """"action":"lineOperation:"},{"kind":1,"message":2170,"wParam":0,"lParam":0,"tag":0,"string":"x"}]}]""",
        )
        val store = MacroStore(file, defaults)
        assertEquals(listOf(MacroStep.command("lineOperation:", 1), MacroStep.text(2170, "x")), store.macros.single().steps)
        assertNull(store.setAside)
        store.add(Macro("B", listOf(MacroStep.scintilla(Sci.SCI_NEWLINE))))
        val written = file.readText()
        for (part in listOf(""""kind":0""", """"message":${Sci.SCI_NEWLINE}""", """"wParam":0""", """"lParam":0""", """"tag":0""", """"key":""""")) {
            assertTrue(part, part in written)
        }
        assertFalse("null" in written)
    }

    @Test fun anUnreadableFileIsSetAsideNotOverwritten() {
        file.writeText("[{broken")
        val store = MacroStore(file, defaults)
        assertEquals(defaults, store.macros)
        assertNotNull(store.setAside)
        val kept = File(folder, store.setAside!!)
        assertEquals("[{broken", kept.readText())
        assertTrue(store.add(Macro("New", emptyList())))
        assertEquals("[{broken", kept.readText())
    }

    @Test fun aFailedSaveIsReported() {
        val blocked = File(folder, "file").apply { writeText("x") }
        assertFalse(MacroStore(File(blocked, "macros.json"), defaults).add(Macro("A", emptyList())))
    }
}
