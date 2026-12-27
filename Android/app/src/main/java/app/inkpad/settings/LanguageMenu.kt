package app.inkpad.settings

import app.inkpad.commands.ActionEntry
import app.inkpad.commands.MenuDivider
import app.inkpad.commands.MenuEntry
import app.inkpad.commands.SubmenuEntry
import app.inkpad.generated.LanguageMenuItem
import app.inkpad.generated.languageMenuItems

/** upstream's compact Language menu (None, then letter submenus) and the language lists of the Settings page. */
object LanguageMenu {
    /** [current] gets the check mark; [choose] gets a langs.model.xml name. */
    fun entries(current: String, choose: (String) -> Unit): List<MenuEntry> {
        fun item(it: LanguageMenuItem.Item) = ActionEntry(it.title, isOn = it.language == current) { choose(it.language) }
        return languageMenuItems.map { entry ->
            when (entry) {
                is LanguageMenuItem.Item -> item(entry)
                is LanguageMenuItem.Submenu -> SubmenuEntry(entry.title) { entry.items.map(::item) }
                LanguageMenuItem.Separator -> MenuDivider
            }
        }
    }

    /** Normal Text first, then by title, as the desktop's Settings. */
    val sorted: List<LanguageMenuItem.Item> by lazy {
        val all = languageMenuItems.flatMap {
            when (it) {
                is LanguageMenuItem.Item -> listOf(it)
                is LanguageMenuItem.Submenu -> it.items
                LanguageMenuItem.Separator -> emptyList()
            }
        }
        listOf(all.first()) + all.drop(1).sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.title })
    }

    fun title(language: String): String = sorted.firstOrNull { it.language == language }?.title ?: language
}
