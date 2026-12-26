package app.inkpad.engine

import android.view.KeyEvent
import app.inkpad.generated.Sci

/** A hardware key as Scintilla numbers it. */
internal object KeyMap {
    /** The key's Scintilla code when it is a command with these modifiers; null when it is text, or not for the editor. */
    fun command(keyCode: Int, ctrl: Boolean, alt: Boolean): Int? = when (keyCode) {
        KeyEvent.KEYCODE_DPAD_DOWN -> Sci.SCK_DOWN
        KeyEvent.KEYCODE_DPAD_UP -> Sci.SCK_UP
        KeyEvent.KEYCODE_DPAD_LEFT -> Sci.SCK_LEFT
        KeyEvent.KEYCODE_DPAD_RIGHT -> Sci.SCK_RIGHT
        KeyEvent.KEYCODE_MOVE_HOME -> Sci.SCK_HOME
        KeyEvent.KEYCODE_MOVE_END -> Sci.SCK_END
        KeyEvent.KEYCODE_PAGE_UP -> Sci.SCK_PRIOR
        KeyEvent.KEYCODE_PAGE_DOWN -> Sci.SCK_NEXT
        KeyEvent.KEYCODE_FORWARD_DEL -> Sci.SCK_DELETE
        KeyEvent.KEYCODE_INSERT -> Sci.SCK_INSERT
        KeyEvent.KEYCODE_ESCAPE -> Sci.SCK_ESCAPE
        KeyEvent.KEYCODE_DEL -> Sci.SCK_BACK
        KeyEvent.KEYCODE_TAB -> Sci.SCK_TAB
        KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> Sci.SCK_RETURN
        // Ctrl+letter by the key's place, whatever the keyboard's language (Ctrl+C on a Hebrew layout).
        // Ctrl+Alt is AltGr on many layouts: that types a character.
        in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z -> if (ctrl && !alt) 'A'.code + (keyCode - KeyEvent.KEYCODE_A) else null
        else -> null
    }

    fun modifiers(shift: Boolean, ctrl: Boolean, alt: Boolean): Int =
        (if (shift) Sci.SCMOD_SHIFT else 0) or (if (ctrl) Sci.SCMOD_CTRL else 0) or (if (alt) Sci.SCMOD_ALT else 0)
}
