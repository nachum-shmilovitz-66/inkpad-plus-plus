package app.inkpad.edit

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.view.KeyEvent
import app.inkpad.R
import app.inkpad.TestDocument
import app.inkpad.TestWorkbench
import app.inkpad.commands.ActionEntry
import app.inkpad.commands.CommandEntry
import app.inkpad.commands.MenuEntry
import app.inkpad.commands.Shortcut
import app.inkpad.commands.SubmenuEntry
import app.inkpad.engine.plainText
import app.inkpad.generated.Sci
import app.inkpad.search.undoStep
import app.inkpad.instrumentation
import app.inkpad.macro.Macro
import app.inkpad.macro.MacroStep
import app.inkpad.workbenchTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private fun TestWorkbench.feature(): EditFeature = EditFeature(this).also {
    it.register(commands)
    feature = it
}

private val TestWorkbench.document get() = active as TestDocument

private fun key(code: Int, meta: Int) = KeyEvent(0, 0, KeyEvent.ACTION_DOWN, code, 0, meta)
private val ctrl = KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON

class EditFeatureDeviceTest {
    private fun ids(entries: List<MenuEntry>): List<String> = entries.flatMap {
        when (it) {
            is CommandEntry -> listOf(it.id)
            is SubmenuEntry -> ids(it.entries())
            else -> emptyList()
        }
    }

    @Test fun everyMenuCommandIsRegisteredAndNamed() = workbenchTest {
        val edit = feature()
        edit.macros.store.add(Macro("Mine", listOf(MacroStep.command("undo:")), "m", Shortcut.COMMAND))
        val all = ids(edit.editMenu()) + ids(edit.macroMenu())
        for (id in all) assertNotNull(id, commands[id])
        assertEquals(all.size, all.toSet().size)
        assertTrue(edit.macroMenu().filterIsInstance<ActionEntry>().any { it.title == "Mine" && it.detail == "Ctrl+M" })
        assertEquals("Read-Only in Inkpad++", (edit.editMenu().last() as SubmenuEntry).title)
    }

    @Test fun everyTextCommandBeepsOnAReadOnlyDocument() = workbenchTest {
        val edit = feature()
        document.text = "  b\n  a"
        document.view.send(Sci.SCI_SELECTALL)
        document.isReadOnly = true
        val changing = commands.all.filter {
            it.action in setOf("undo:", "redo:", "cut:", "paste:", "clear:", "showColumnEditor:", "changeIndent:", "convertCase:", "lineOperation:",
                "commentCommand:", "blankOperation:")
        }
        changing.forEach { commands.perform(it.id) }
        assertEquals(changing.size, beeps)
        assertEquals("  b\n  a", document.text)
        assertFalse(edit.isColumnEditorShown)
        assertFalse(edit.editMenu().filterIsInstance<CommandEntry>().single { it.id == "showColumnEditor:#0" }.isEnabled)
    }

    @Test fun keysRunCommandsOverridesAndMacros() = workbenchTest {
        val edit = feature()
        document.text = "a"
        assertTrue(edit.handleKey(key(KeyEvent.KEYCODE_D, ctrl)))
        assertEquals("a\na", document.text)
        assertFalse(edit.handleKey(key(KeyEvent.KEYCODE_D, 0)))
        edit.shortcuts["lineOperation:#1"] = Shortcut.NONE
        assertFalse(edit.handleKey(key(KeyEvent.KEYCODE_D, ctrl)))
        edit.macros.store.add(Macro("Z", listOf(MacroStep.text(Sci.SCI_REPLACESEL, "z")), "d", Shortcut.COMMAND))
        assertTrue(edit.handleKey(key(KeyEvent.KEYCODE_D, ctrl)))
        assertEquals("za\na", document.text)
    }

    @Test fun sortErrorsAreSaid() = workbenchTest {
        feature()
        document.text = "1\n-\n2"
        commands.perform("lineOperation:#35")
        assertEquals("Sort Error" to "Unable to perform numeric sorting due to line 2.", messages.single())
    }

    @Test fun aTrimThatIsGivenUpSaysSoAndEndsTheMacro() = workbenchTest {
        val edit = feature()
        // For each blank of the second line the search tries the rest of the line.
        val original = "a  \ny" + " ".repeat(300_000) + "x"
        document.text = original
        edit.macros.play(listOf(MacroStep.command("blankOperation:", 3), MacroStep.text(Sci.SCI_REPLACESEL, "z")), 1)
        assertEquals("Nothing Was Changed" to context.getString(R.string.edit_given_up), messages.single())
        assertEquals(original, document.text)
        commands.perform("blankOperation:#3")
        assertEquals(2, messages.size)
        assertEquals(original, document.text)
    }

    @Test fun tooLittleMemoryIsSaidAndTakesTheChangeBack() = workbenchTest {
        val edit = feature()
        document.text = "a"
        document.view.send(Sci.SCI_REPLACESEL, 0L, "user")
        fun failing() = document.view.undoStep<Unit> {
            document.view.send(Sci.SCI_REPLACESEL, 0L, "half")
            throw OutOfMemoryError()
        }
        // In place of a command that a macro may play.
        commands.register("selectAll:", R.string.edit_select_all, R.string.edit_menu) { failing() }
        commands.perform("selectAll:#0")
        assertEquals("usera", document.text)
        edit.macros.play(listOf(MacroStep.command("selectAll:"), MacroStep.text(Sci.SCI_REPLACESEL, "z")), 3)
        assertFalse(edit.macros.isPlaying)
        assertEquals(List(2) { context.getString(R.string.edit_memory_title) to context.getString(R.string.error_memory_edit) }, messages)
        assertEquals("the macro ends, and takes back what it did", "usera", document.text)
        assertEquals(0L, document.view.send(Sci.SCI_GETUNDOSEQUENCE))
        document.view.send(Sci.SCI_UNDO)
        assertEquals("a", document.text)
    }

    @Test fun commentsUseTheLanguage() = workbenchTest {
        feature()
        add("a.py", "x", "python")
        commands.perform("commentCommand:#0")
        assertEquals("# x", document.text)
    }

    @Test fun copyNamesAndReadOnlyCommands() = workbenchTest {
        val edit = feature()
        add("b.txt")
        commands.perform("copyPathToClipboard:#3")
        val clipboard = instrumentation.targetContext.getSystemService(ClipboardManager::class.java)
        clipboard.primaryClip?.let { assertEquals("new 1\nb.txt\n", it.getItemAt(0).text.toString()) }
        commands.perform("readOnlyCommand:#1")
        assertTrue(allDocuments.all { it.isReadOnly })
        commands.perform("readOnlyCommand:#0")
        assertFalse(active.isReadOnly)
        commands.perform("readOnlyCommand:#2")
        assertTrue(allDocuments.none { it.isReadOnly })
        assertFalse(edit.onBack())
    }

    @Test fun beginEndSelectShowsItsCheckMark() = workbenchTest {
        val edit = feature()
        document.text = "abc"
        fun isOn() = edit.editMenu().filterIsInstance<CommandEntry>().single { it.id == "beginEndSelect:#0" }.isOn
        commands.perform("beginEndSelect:#0")
        assertEquals(true, isOn())
        document.view.send(Sci.SCI_SETEMPTYSELECTION, 2, 0)
        commands.perform("beginEndSelect:#0")
        assertEquals(false, isOn())
        assertEquals(2L, document.view.selectionEnd - document.view.selectionStart)
    }

    @Test fun cutKeepsWhatTheClipboardRefuses() = workbenchTest {
        feature()
        var refused = 0
        val view = document.view
        view.onClipboardRefused = { refused++ }
        val long = "0123456789".repeat(300_000)
        document.text = "$long\nb"
        commands.perform("selectAll:#0")
        commands.perform("cut:#0")
        assertEquals(1, refused)
        assertEquals(long.length + 2L, view.length)
        view.send(Sci.SCI_SETEMPTYSELECTION, 5, 0)
        view.send(Sci.SCI_LINECUT)
        assertTrue(view.onKeyDown(KeyEvent.KEYCODE_L, key(KeyEvent.KEYCODE_L, ctrl)))
        assertEquals(3, refused)
        assertEquals(long.length + 2L, view.length)
        // What fits is cut, and recorded as the one command it is.
        document.text = "a\nb"
        view.send(Sci.SCI_LINECUT)
        assertEquals("b", document.text)
        view.send(Sci.SCI_SELECTALL)
        assertTrue(view.onKeyDown(KeyEvent.KEYCODE_X, key(KeyEvent.KEYCODE_X, ctrl)))
        assertEquals("", document.text)
        assertEquals(3, refused)
    }

    @Test fun pastingNeverReadsWhatAClipPointsTo() {
        val address = ClipData.Item(Uri.parse("content://another.app/endless"))
        assertNull(ClipData("", arrayOf("text/plain"), address).plainText())
        assertNull(ClipData("", arrayOf("text/plain"), ClipData.Item(Intent("x"))).plainText())
        assertEquals("a < b", plainText(null, "a &lt; <b>b</b>"))
        assertEquals("plain", ClipData("", arrayOf("text/plain"), ClipData.Item("plain", "<i>plain</i>", null, address.uri)).plainText())
    }
}
