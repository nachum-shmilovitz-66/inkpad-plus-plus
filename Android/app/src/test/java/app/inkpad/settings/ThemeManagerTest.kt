package app.inkpad.settings

import app.inkpad.app.MemoryValues
import app.inkpad.core.SafeXml
import app.inkpad.core.scintillaColour
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ThemeManagerTest {
    @get:Rule
    val temporary = TemporaryFolder()

    private val values = MemoryValues()
    private val folder: File by lazy { temporary.root }
    private fun manager(preferred: String = ThemeManager.PREFERRED_NAME) = ThemeManager(values, folder, FileThemes, preferred)
    private val names get() = manager().available.map { it.name }

    @Test
    fun defaultFirstThenByNameAndUserThemesWin() {
        folder.theme("aaa")
        folder.theme("Zenburn", "333333")
        File(folder, "themes/readme.txt").writeText("x")
        File(folder, "themes/.hidden.xml").writeText("x")
        assertEquals(ThemeManager.DEFAULT_NAME, names.first())
        assertEquals("aaa", names[1])
        assertEquals(names.drop(1).sortedWith(String.CASE_INSENSITIVE_ORDER), names.drop(1))
        assertEquals(1, names.count { it == "Zenburn" })
        assertFalse("readme" in names || ".hidden" in names)
        assertTrue(manager().available.first { it.name == "Zenburn" }.isUser)
        assertEquals(scintillaColour("333333"), manager().theme("Zenburn").global("Default Style")?.background)
        for (name in listOf("Monokai", "Obsidian", "DarkModeDefault", "Inkpad Light")) assertTrue(name, name in names)
    }

    @Test
    fun inkpadLightUntilAnotherIsPickedAndAVanishedPickIsTheDefault() {
        assertEquals(ThemeManager.PREFERRED_NAME, manager().selectedName)
        assertFalse(manager().hasPicked)
        manager().select(ThemeManager.DEFAULT_NAME)
        assertEquals("a picked theme stays picked", ThemeManager.DEFAULT_NAME, manager().selectedName)
        values["SelectedTheme"] = "A Deleted Theme"
        assertEquals(ThemeManager.DEFAULT_NAME, manager().selectedName)
    }

    @Test
    fun selectionIsRememberedAnnouncedAndPreviewed() {
        val themes = manager()
        var changes = 0
        themes.addListener { changes++ }
        themes.select("Monokai")
        assertEquals(1, changes)
        assertEquals("Monokai", manager().selectedName)
        assertEquals(manager().theme("Monokai").global("Default Style")?.background, themes.current.global("Default Style")?.background)
        themes.preview(themes.theme("Obsidian"))
        assertEquals(themes.theme("Obsidian"), themes.current)
        themes.preview(null)
        assertEquals("Monokai", themes.selectedName)
        assertEquals(3, changes)
    }

    @Test
    fun aBrokenThemeIsNeverChosenAndABrokenStylersIsPassedOver() {
        File(folder, "themes").mkdirs()
        File(folder, "themes/Broken.xml").writeText("<NotepadPlus>")
        File(folder, "stylers.xml").writeText("<!DOCTYPE x><NotepadPlus/>")
        val themes = manager()
        themes.select("Broken")
        assertFalse(themes.hasPicked)
        assertTrue(themes.theme(ThemeManager.DEFAULT_NAME).isLoaded)
    }

    @Test
    fun savingPlaces() {
        assertEquals(File(folder, "stylers.xml"), manager().savePath(ThemeManager.DEFAULT_NAME))
        assertEquals("a bundled theme is copied, never edited in place", File(folder, "themes/Monokai.xml"), manager().savePath("Monokai"))
    }

    @Test
    fun aThemeForUpstreamImportsAsItIs() {
        val themes = manager()
        val original = FileThemes.themeData("Monokai")!!
        assertEquals(ImportResult.Imported("Mine"), themes.importTheme("Mine.xml", original))
        assertTrue(original.contentEquals(File(folder, "themes/Mine.xml").readBytes()))
        themes.reload()
        assertTrue("Mine" in themes.available.map { it.name })
    }

    @Test
    fun whatIsNoThemeIsRefused() {
        val themes = manager()
        for (bad in listOf("hello", "<a/>", "<NotepadPlus/>", "<!DOCTYPE x [<!ENTITY a \"b\">]><NotepadPlus/>", "")) {
            assertEquals(bad, ImportResult.NotATheme, themes.importTheme("x.xml", bad.toByteArray()))
        }
        assertEquals(ImportResult.TooLarge, themes.importTheme("x.xml", ByteArray(SafeXml.MAXIMUM_SIZE + 1)))
        assertNull(File(folder, "themes").list()?.firstOrNull())
    }

    @Test
    fun aNameCannotLeaveTheFolderAndAnEarlierThemeIsKept() {
        assertEquals("evil", ThemeManager.safeName("../../evil.xml"))
        assertEquals("evil", ThemeManager.safeName("..\\..\\evil.XML"))
        assertEquals("hidden", ThemeManager.safeName(".hidden.xml"))
        assertEquals("Theme", ThemeManager.safeName("..xml"))
        assertEquals("Theme", ThemeManager.safeName(""))
        assertEquals("Theme", ThemeManager.safeName(ThemeManager.DEFAULT_NAME))
        assertEquals("ab", ThemeManager.safeName("a\u0000:b"))
        assertEquals(60, ThemeManager.safeName("x".repeat(500)).length)

        val themes = manager()
        assertEquals(ImportResult.Imported("Night"), themes.importTheme("Night.xml", themeXml("111111")))
        assertEquals("the same file again is the same theme", ImportResult.Imported("Night"), themes.importTheme("Night.xml", themeXml("111111")))
        assertEquals(ImportResult.Imported("night 2"), themes.importTheme("night.xml", themeXml("222222")))
        assertTrue(themeXml("111111").contentEquals(File(folder, "themes/Night.xml").readBytes()))
    }

    @Test
    fun aFolderThatCannotBeWrittenIsReported() {
        File(folder, "themes").writeText("a file where the folder should be")
        assertEquals(ImportResult.NotWritten, manager().importTheme("x.xml", themeXml()))
    }

    @Test
    fun onlyUserThemesAreDeleted() {
        folder.theme("Mine")
        folder.theme("Monokai", "010101")
        val themes = manager()
        themes.select("Mine")
        assertFalse(themes.delete("Obsidian"))
        assertTrue(themes.delete("Mine"))
        assertEquals(ThemeManager.DEFAULT_NAME, themes.selectedName)
        themes.select("Monokai")
        assertTrue(themes.delete("Monokai"))
        assertEquals("the bundled theme of the name comes back", "Monokai", themes.selectedName)
        assertFalse(themes.available.first { it.name == "Monokai" }.isUser)
    }
}
