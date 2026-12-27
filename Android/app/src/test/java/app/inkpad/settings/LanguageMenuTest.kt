package app.inkpad.settings

import app.inkpad.commands.ActionEntry
import app.inkpad.commands.MenuDivider
import app.inkpad.commands.MenuEntry
import app.inkpad.commands.SubmenuEntry
import app.inkpad.core.LanguageCatalog
import app.inkpad.core.TestData
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LanguageMenuTest {
    private var chosen: String? = null
    private val menu = LanguageMenu.entries("cpp") { chosen = it }

    private fun all(entries: List<MenuEntry>): List<ActionEntry> = entries.flatMap {
        when (it) {
            is ActionEntry -> listOf(it)
            is SubmenuEntry -> all(it.entries())
            else -> emptyList()
        }
    }

    @Test
    fun theMenuIsUpstreamsCompactMenu() {
        assertEquals("None (Normal Text)", (menu[0] as ActionEntry).title)
        assertEquals(MenuDivider, menu[1])
        val a = menu[2] as SubmenuEntry
        assertEquals("A", a.title)
        assertEquals(listOf("ActionScript", "Ada", "ASN.1", "ASP", "Assembly", "AutoIt", "AviSynth"), all(a.entries()).map { it.title })
        assertTrue("a letter with one language is a plain item", menu.any { it is ActionEntry && it.title == "KIXtart" })
        assertEquals("YAML", (menu.last() as ActionEntry).title)
    }

    @Test
    fun theCurrentLanguageIsCheckedAndEveryItemNamesAKnownOne() {
        val items = all(menu)
        assertEquals(93, items.size)
        assertEquals(listOf("C++"), items.filter { it.isOn == true }.map { it.title })
        val catalog = LanguageCatalog(TestData.langs.readBytes())
        val names = items.map {
            it.run()
            chosen!!
        }
        assertEquals(names.size, names.toSet().size)
        names.forEach { assertTrue(it, catalog.language(it) != null) }
    }

    @Test
    fun theSettingsListStartsWithNormalTextThenSorts() {
        assertEquals("normal", LanguageMenu.sorted.first().language)
        val rest = LanguageMenu.sorted.drop(1).map { it.title }
        assertEquals(rest.sortedWith(String.CASE_INSENSITIVE_ORDER), rest)
        assertEquals("C++", LanguageMenu.title("cpp"))
    }
}
