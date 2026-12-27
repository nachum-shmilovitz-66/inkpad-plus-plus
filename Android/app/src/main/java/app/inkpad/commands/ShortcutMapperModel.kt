package app.inkpad.commands

import app.inkpad.macro.Macro

/** A line of the Shortcut Mapper: a command or a saved macro. */
data class ShortcutRow(val name: String, val category: String, val commandId: String?, val macroIndex: Int?, val shortcut: Shortcut?) {
    val shortcutText: String get() = ShortcutKeys.describe(shortcut)
}

/** The Shortcut Mapper's rows, filter and conflicts. */
object ShortcutMapperModel {
    fun commandRows(commands: Collection<AppCommand>, overrides: Map<String, Shortcut>): List<ShortcutRow> = commands.map {
        ShortcutRow(it.title, it.category, it.id, null, (overrides[it.id] ?: it.defaultShortcut)?.takeUnless(Shortcut::isNone))
    }

    fun macroRows(macros: List<Macro>, category: String): List<ShortcutRow> = macros.mapIndexed { index, macro ->
        ShortcutRow(macro.name, category, null, index, Shortcut(macro.key, macro.modifiers).takeUnless(Shortcut::isNone))
    }

    fun filter(rows: List<ShortcutRow>, text: String): List<ShortcutRow> =
        if (text.isEmpty()) rows else rows.filter {
            it.name.contains(text, true) || it.category.contains(text, true) || it.shortcutText.contains(text, true)
        }

    /** The name of the other command or macro with these keys, or null. [row] is the one being changed. */
    fun conflict(
        shortcut: Shortcut, row: ShortcutRow, commands: Collection<AppCommand>, overrides: Map<String, Shortcut>, macros: List<Macro>,
    ): String? {
        val keys = ShortcutKeys.normalized(shortcut)
        fun same(other: ShortcutRow) = other.shortcut != null && ShortcutKeys.normalized(other.shortcut) == keys
        commandRows(commands, overrides).firstOrNull { it.commandId != row.commandId && same(it) }?.let { return it.name }
        return macroRows(macros, "").firstOrNull { it.macroIndex != row.macroIndex && same(it) }?.name
    }
}
