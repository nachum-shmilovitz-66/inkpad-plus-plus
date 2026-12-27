package app.inkpad.commands

import android.view.KeyEvent
import app.inkpad.app.MemoryValues
import app.inkpad.macro.Macro
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private fun command(id: String, title: String, shortcut: Shortcut?) = AppCommand(id, title, "Menu", shortcut) {}

class ShortcutKeysTest {
    @Test fun keysBecomeTheStoredForm() {
        assertEquals(Shortcut.ctrl("c"), ShortcutKeys.shortcut(KeyEvent.KEYCODE_C, ctrl = true, alt = false, shift = false))
        assertEquals(Shortcut.ctrl(Shortcut.UP, shift = true), ShortcutKeys.shortcut(KeyEvent.KEYCODE_DPAD_UP, true, false, true))
        assertEquals(Shortcut.plain(Shortcut.f(2)), ShortcutKeys.shortcut(KeyEvent.KEYCODE_F2, false, false, false))
        assertEquals(Shortcut.alt("7"), ShortcutKeys.shortcut(KeyEvent.KEYCODE_NUMPAD_7, false, true, false))
        assertEquals(ShortcutKeys.ENTER, ShortcutKeys.key(KeyEvent.KEYCODE_NUMPAD_ENTER))
        assertEquals(ShortcutKeys.BACKSPACE, ShortcutKeys.key(KeyEvent.KEYCODE_DEL))
        assertEquals("/", ShortcutKeys.key(KeyEvent.KEYCODE_SLASH))
        assertNull(ShortcutKeys.key(KeyEvent.KEYCODE_CTRL_LEFT))
        assertNull(ShortcutKeys.key(KeyEvent.KEYCODE_SHIFT_RIGHT))
    }

    @Test fun descriptions() {
        assertEquals("Ctrl+Shift+K", ShortcutKeys.describe(Shortcut.ctrl("k", shift = true)))
        assertEquals("Ctrl+Alt+Shift+Up", ShortcutKeys.describe(Shortcut.ctrl(Shortcut.UP, shift = true, alt = true)))
        assertEquals("F12", ShortcutKeys.describe(Shortcut.plain(Shortcut.f(12))))
        assertEquals("Ctrl+Enter", ShortcutKeys.describe(Shortcut.ctrl("\r")))
        assertEquals("Ctrl+Shift+Q", ShortcutKeys.describe(Shortcut("Q", Shortcut.CONTROL)))
        assertEquals("", ShortcutKeys.describe(Shortcut.NONE))
        assertEquals("", ShortcutKeys.describe(null))
    }

    @Test fun upstreamsValidityRule() {
        assertFalse(ShortcutKeys.isValid(Shortcut.plain("a", shift = true)))
        assertFalse(ShortcutKeys.isValid(Shortcut.plain(" ")))
        assertFalse(ShortcutKeys.isValid(Shortcut.plain("\r")))
        assertTrue(ShortcutKeys.isValid(Shortcut.ctrl("a")))
        assertTrue(ShortcutKeys.isValid(Shortcut.alt("1")))
        assertTrue(ShortcutKeys.isValid(Shortcut.plain(Shortcut.f(3))))
        assertTrue(ShortcutKeys.isValid(Shortcut.NONE))
    }

    @Test fun everyChoiceHasAName() {
        assertEquals(ShortcutKeys.choices.size, ShortcutKeys.choices.map(ShortcutKeys::keyName).toSet().size)
    }

    @Test fun lookupUsesDefaultsOverridesAndMacros() {
        val commands = listOf(
            command("a#0", "A", Shortcut.ctrl("j")), command("b#0", "B", Shortcut.ctrl("j")), command("c#0", "C", null),
            command("zoom#0", "Zoom", Shortcut.ctrl("+")),
        )
        val macros = listOf(Macro("none", emptyList()), Macro("m", emptyList(), "m", Shortcut.COMMAND))
        val index = ShortcutIndex()
        fun find(shortcut: Shortcut, overrides: Map<String, Shortcut> = emptyMap()) = index.find(shortcut, commands, overrides, macros)
        assertEquals(ShortcutTarget.Command("a#0"), find(Shortcut.ctrl("j")))
        assertEquals(ShortcutTarget.SavedMacro(1), find(Shortcut.ctrl("m")))
        assertNull(find(Shortcut.ctrl("x")))
        assertEquals(ShortcutTarget.Command("zoom#0"), find(Shortcut.ctrl("=", shift = true)))
        val overrides = mapOf("a#0" to Shortcut.NONE, "c#0" to Shortcut.ctrl("x"))
        assertEquals(ShortcutTarget.Command("b#0"), find(Shortcut.ctrl("j"), overrides))
        assertEquals(ShortcutTarget.Command("c#0"), find(Shortcut.ctrl("x"), overrides))
    }

    @Test fun theStoreKeepsOverridesInTheMacsForm() {
        val values = MemoryValues()
        val store = ShortcutStore(values)
        store["lineOperation:#5"] = Shortcut.ctrl("k")
        store["undo:#0"] = Shortcut.NONE
        assertEquals("""{"lineOperation:#5":{"key":"k","modifiers":1048576},"undo:#0":{"key":"","modifiers":0}}""", values["ShortcutOverrides"])
        assertEquals(Shortcut.ctrl("k"), ShortcutStore(values)["lineOperation:#5"])
        store.reset("lineOperation:#5")
        store.reset("undo:#0")
        assertNull(values["ShortcutOverrides"])
        values["ShortcutOverrides"] = "{"
        assertTrue(ShortcutStore(values).overrides.isEmpty())
    }

    @Test fun theMappersRowsFilterAndConflicts() {
        val commands = listOf(command("join#0", "Join Lines", Shortcut.ctrl("j")), command("go#0", "Go To…", Shortcut.ctrl("l")))
        val macros = listOf(Macro("Mine", emptyList(), "j", Shortcut.COMMAND))
        val rows = ShortcutMapperModel.commandRows(commands, emptyMap())
        assertEquals(listOf("Ctrl+J", "Ctrl+L"), rows.map { it.shortcutText })
        assertEquals(listOf("Go To…"), ShortcutMapperModel.filter(rows, "go").map { it.name })
        assertEquals(listOf("Join Lines"), ShortcutMapperModel.filter(rows, "ctrl+j").map { it.name })
        assertEquals("Mine", ShortcutMapperModel.conflict(Shortcut.ctrl("j"), rows[0], commands, emptyMap(), macros))
        assertEquals("Join Lines", ShortcutMapperModel.conflict(Shortcut.ctrl("j"), rows[1], commands, emptyMap(), macros))
        assertNull(ShortcutMapperModel.conflict(Shortcut.ctrl("l"), rows[1], commands, emptyMap(), macros))
        val macro = ShortcutMapperModel.macroRows(macros, "Macro")[0]
        assertNull(ShortcutMapperModel.conflict(Shortcut.ctrl("y"), macro, commands, emptyMap(), macros))
    }
}
