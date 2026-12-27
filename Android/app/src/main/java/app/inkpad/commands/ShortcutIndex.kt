package app.inkpad.commands

import app.inkpad.macro.Macro

/** What a pressed key runs. */
sealed interface ShortcutTarget {
    data class Command(val id: String) : ShortcutTarget
    data class SavedMacro(val index: Int) : ShortcutTarget
}

/**
 * The keys of every command and saved macro, looked up on every key press: built once, and again only when the
 * commands, the user's shortcuts or the macros changed. The first command of two with the same keys wins.
 */
class ShortcutIndex {
    private var index: Map<String, ShortcutTarget> = emptyMap()
    private var builtFor: List<Any?> = emptyList()

    fun find(
        pressed: Shortcut, commands: Collection<AppCommand>, overrides: Map<String, Shortcut>, macros: List<Macro>,
    ): ShortcutTarget? {
        val now = listOf(commands.size, overrides, macros)
        if (now != builtFor) {
            builtFor = now
            val built = HashMap<String, ShortcutTarget>()
            for (command in commands) {
                val shortcut = (overrides[command.id] ?: command.defaultShortcut)?.takeUnless { it.isNone } ?: continue
                built.putIfAbsent(ShortcutKeys.normalized(shortcut), ShortcutTarget.Command(command.id))
            }
            for ((number, macro) in macros.withIndex()) {
                if (macro.key.isEmpty()) continue
                built.putIfAbsent(ShortcutKeys.normalized(Shortcut(macro.key, macro.modifiers)), ShortcutTarget.SavedMacro(number))
            }
            index = built
        }
        index[ShortcutKeys.normalized(pressed)]?.let { return it }
        // Shift and the "=" key type "+", which is how "Ctrl++" is stored.
        if (pressed.key == "=" && ShortcutKeys.hasShift(pressed)) {
            return index[ShortcutKeys.normalized(Shortcut("+", pressed.modifiers and Shortcut.SHIFT.inv()))]
        }
        return null
    }
}
