package app.inkpad.commands

import android.view.KeyEvent

/**
 * Between Android's keys and the stored form every platform shares (a key equivalent and NSEvent modifier bits):
 * Ctrl is Command (and Control), Alt is Option. Keys are taken by their key code, so by their place: Ctrl+C works on a
 * Hebrew layout.
 */
object ShortcutKeys {
    const val HOME = "\uF729"
    const val END = "\uF72B"
    const val PAGE_UP = "\uF72C"
    const val PAGE_DOWN = "\uF72D"
    const val ENTER = "\r"
    const val TAB = "\t"
    const val ESCAPE = "\u001B"
    const val SPACE = " "
    const val BACKSPACE = "\b"
    const val DELETE = "\u007F"

    private val named: Map<Int, String> = mapOf(
        KeyEvent.KEYCODE_DPAD_UP to Shortcut.UP, KeyEvent.KEYCODE_DPAD_DOWN to Shortcut.DOWN,
        KeyEvent.KEYCODE_DPAD_LEFT to Shortcut.LEFT, KeyEvent.KEYCODE_DPAD_RIGHT to Shortcut.RIGHT,
        KeyEvent.KEYCODE_MOVE_HOME to HOME, KeyEvent.KEYCODE_MOVE_END to END,
        KeyEvent.KEYCODE_PAGE_UP to PAGE_UP, KeyEvent.KEYCODE_PAGE_DOWN to PAGE_DOWN,
        KeyEvent.KEYCODE_ENTER to ENTER, KeyEvent.KEYCODE_TAB to TAB, KeyEvent.KEYCODE_ESCAPE to ESCAPE,
        KeyEvent.KEYCODE_SPACE to SPACE, KeyEvent.KEYCODE_DEL to BACKSPACE, KeyEvent.KEYCODE_FORWARD_DEL to DELETE,
    )

    private val punctuation: Map<Int, String> = mapOf(
        KeyEvent.KEYCODE_MINUS to "-", KeyEvent.KEYCODE_EQUALS to "=", KeyEvent.KEYCODE_PLUS to "+",
        KeyEvent.KEYCODE_SLASH to "/", KeyEvent.KEYCODE_BACKSLASH to "\\", KeyEvent.KEYCODE_LEFT_BRACKET to "[",
        KeyEvent.KEYCODE_RIGHT_BRACKET to "]", KeyEvent.KEYCODE_SEMICOLON to ";", KeyEvent.KEYCODE_APOSTROPHE to "'",
        KeyEvent.KEYCODE_COMMA to ",", KeyEvent.KEYCODE_PERIOD to ".", KeyEvent.KEYCODE_GRAVE to "`",
    )

    /** The same keys on the number pad. */
    private val numberPad: Map<Int, String> = mapOf(
        KeyEvent.KEYCODE_NUMPAD_ENTER to ENTER, KeyEvent.KEYCODE_NUMPAD_ADD to "+", KeyEvent.KEYCODE_NUMPAD_SUBTRACT to "-",
        KeyEvent.KEYCODE_NUMPAD_DIVIDE to "/", KeyEvent.KEYCODE_NUMPAD_DOT to ".",
    )

    private val names: Map<String, String> = mapOf(
        Shortcut.UP to "Up", Shortcut.DOWN to "Down", Shortcut.LEFT to "Left", Shortcut.RIGHT to "Right",
        HOME to "Home", END to "End", PAGE_UP to "Page Up", PAGE_DOWN to "Page Down", ENTER to "Enter", TAB to "Tab",
        ESCAPE to "Esc", SPACE to "Space", BACKSPACE to "Backspace", DELETE to "Delete",
    )

    /** The stored key of a key code; null for a key no shortcut can have (a modifier, a media key). */
    fun key(keyCode: Int): String? = when (keyCode) {
        in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z -> ('a' + (keyCode - KeyEvent.KEYCODE_A)).toString()
        in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 -> ('0' + (keyCode - KeyEvent.KEYCODE_0)).toString()
        in KeyEvent.KEYCODE_NUMPAD_0..KeyEvent.KEYCODE_NUMPAD_9 -> ('0' + (keyCode - KeyEvent.KEYCODE_NUMPAD_0)).toString()
        in KeyEvent.KEYCODE_F1..KeyEvent.KEYCODE_F12 -> Shortcut.f(keyCode - KeyEvent.KEYCODE_F1 + 1)
        else -> named[keyCode] ?: punctuation[keyCode] ?: numberPad[keyCode]
    }

    fun shortcut(keyCode: Int, ctrl: Boolean, alt: Boolean, shift: Boolean): Shortcut? {
        val key = key(keyCode) ?: return null
        var modifiers = 0L
        if (ctrl) modifiers = modifiers or Shortcut.COMMAND
        if (alt) modifiers = modifiers or Shortcut.OPTION
        if (shift) modifiers = modifiers or Shortcut.SHIFT
        return Shortcut(key, modifiers)
    }

    /** The keys a shortcut can be chosen from without a hardware keyboard: stored key to its name. */
    val choices: List<String> =
        ('a'..'z').map(Char::toString) + ('0'..'9').map(Char::toString) + (1..12).map(Shortcut::f) + names.keys + punctuation.values

    fun hasCtrl(shortcut: Shortcut) = shortcut.modifiers and (Shortcut.COMMAND or Shortcut.CONTROL) != 0L
    fun hasAlt(shortcut: Shortcut) = shortcut.modifiers and Shortcut.OPTION != 0L

    /** An upper-case key implies Shift, as on the Mac. */
    fun hasShift(shortcut: Shortcut) = shortcut.modifiers and Shortcut.SHIFT != 0L || shortcut.key.singleOrNull()?.isUpperCase() == true

    /** The same text for every way of storing the same keys. */
    fun normalized(shortcut: Shortcut): String =
        (if (hasCtrl(shortcut)) "c" else "") + (if (hasAlt(shortcut)) "a" else "") + (if (hasShift(shortcut)) "s" else "") + " " +
            shortcut.key.lowercase()

    fun keyName(key: String): String {
        names[key]?.let { return it }
        val code = key.singleOrNull()?.code ?: return key.uppercase()
        return if (code in 0xF704..0xF704 + 34) "F${code - 0xF704 + 1}" else key.uppercase()
    }

    /** "Ctrl+Shift+K"; empty for no shortcut. */
    fun describe(shortcut: Shortcut?): String {
        if (shortcut == null || shortcut.isNone) return ""
        return buildString {
            if (hasCtrl(shortcut)) append("Ctrl+")
            if (hasAlt(shortcut)) append("Alt+")
            if (hasShift(shortcut)) append("Shift+")
            append(keyName(shortcut.key))
        }
    }

    /** upstream's isValid: a letter, digit, space or Enter needs Ctrl or Alt, or typing it would run the command. */
    fun isValid(shortcut: Shortcut?): Boolean {
        if (shortcut == null || shortcut.isNone) return true
        val character = shortcut.key.first()
        val typed = character.isLetterOrDigit() || character == ' ' || character == '\r'
        return !typed || hasCtrl(shortcut) || hasAlt(shortcut)
    }
}
