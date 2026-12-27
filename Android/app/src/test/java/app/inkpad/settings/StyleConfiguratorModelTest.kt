package app.inkpad.settings

import app.inkpad.app.MemoryValues
import app.inkpad.core.LanguageCatalog
import app.inkpad.core.TestData
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class StyleConfiguratorModelTest {
    @get:Rule
    val temporary = TemporaryFolder()

    private val values = MemoryValues()
    private val folder: File by lazy { temporary.root }
    private val themes by lazy { ThemeManager(values, folder, FileThemes, ThemeManager.DEFAULT_NAME) }
    private val model by lazy { StyleConfiguratorModel(themes, values, LanguageCatalog(TestData.langs.readBytes())) }

    private fun current(language: String, style: String) = themes.current.lexerStyles.getValue(language).first { it.name == style }
    private val default get() = themes.current.global("Default Style")!!

    @Test
    fun openingLoadsTheSelectedThemeAndItsGlobalStyles() {
        var changes = 0
        model.onChange = { changes++ }
        assertTrue(model.open())
        assertTrue(model.isOpen)
        assertEquals(ThemeManager.DEFAULT_NAME, model.themeName)
        assertNull(model.language)
        assertEquals(model.styles.first(), model.styleName)
        assertFalse("Global Styles have no extensions", model.controls.showsExtensions)
        assertTrue(changes > 0)
        assertFalse(model.isDirty)
    }

    @Test
    fun controlsFollowTheStylesAttributes() {
        model.open()
        model.selectStyle("Caret colour")
        assertNotNull(model.controls.foreground)
        assertNull(model.controls.background)
        assertFalse(model.controls.fontEnabled)
        model.selectStyle("Global override")
        assertTrue(model.controls.showsOverride)
        model.selectLanguage("cpp")
        assertTrue(model.controls.showsExtensions && "cpp" in model.controls.defaultExtensions)
        model.selectStyle("INSTRUCTION WORD")
        assertTrue(model.controls.showsKeywords && model.controls.fontEnabled)
        assertTrue("int" in model.controls.defaultKeywords)
    }

    @Test
    fun editsPreviewAtOnceAndCancelRestores() {
        model.open()
        model.selectLanguage("cpp")
        model.selectStyle("INSTRUCTION WORD")
        model.setForeground(0x0000FF)
        model.setFontStyle(1, true)
        assertEquals(0x0000FF, current("cpp", "INSTRUCTION WORD").foreground)
        assertEquals(0x0000FF, model.controls.foreground)
        assertTrue(model.controls.bold && model.isDirty)
        model.cancel()
        assertFalse(model.isOpen)
        assertNull(themes.previewTheme)
        assertNotEquals(0x0000FF, current("cpp", "INSTRUCTION WORD").foreground)
        assertFalse(File(folder, "stylers.xml").exists())
    }

    @Test
    fun savingDefaultWritesStylersAndABundledThemeIsCopied() {
        model.open()
        model.selectStyle("Default Style")
        model.setForeground(0x00AA00)
        model.setFontSize("14")
        assertTrue(model.saveAndClose())
        assertTrue(File(folder, "stylers.xml").isFile)
        assertEquals(0x00AA00, default.foreground)
        assertEquals(14, default.fontSize)

        model.open()
        assertTrue(model.switchTheme("Monokai", saveCurrent = false))
        assertEquals("a theme switch previews at once", themes.theme("Monokai").global("Default Style")?.background, default.background)
        assertNull("a new theme starts at Global Styles", model.language)
        model.selectStyle("Default Style")
        model.setForeground(0x0000AA)
        assertTrue(model.saveAndClose())
        assertEquals("Monokai", themes.selectedName)
        assertTrue(File(folder, "themes/Monokai.xml").isFile)
        assertEquals(0x0000AA, default.foreground)
    }

    @Test
    fun anUntouchedThemeIsNotCopied() {
        model.open()
        model.switchTheme("Obsidian", saveCurrent = false)
        assertTrue(model.saveAndClose())
        assertEquals("Obsidian", themes.selectedName)
        assertFalse(File(folder, "themes/Obsidian.xml").exists())
    }

    @Test
    fun switchingWithEditsSavesOrDrops() {
        model.open()
        model.selectStyle("Default Style")
        assertFalse(model.needsSaveQuestion("Zenburn"))
        model.setForeground(0x0000AA)
        assertTrue(model.needsSaveQuestion("Zenburn"))
        assertTrue(model.switchTheme("Zenburn", saveCurrent = false))
        assertFalse(File(folder, "stylers.xml").exists())
        model.selectStyle("Default Style")
        model.setForeground(0x0000BB)
        assertTrue(model.switchTheme("Monokai", saveCurrent = true))
        assertTrue(File(folder, "themes/Zenburn.xml").isFile)
        model.cancel()
        assertEquals("Cancel reverts the theme switch", ThemeManager.DEFAULT_NAME, themes.selectedName)
    }

    @Test
    fun aThemeThatCannotBeWrittenKeepsTheEdits() {
        File(folder, "stylers.xml").mkdirs()
        File(folder, "stylers.xml/in-the-way").writeText("x")
        model.open()
        model.selectStyle("Default Style")
        model.setForeground(0x0000AA)
        assertFalse(model.saveAndClose())
        assertTrue(model.isOpen && model.isDirty)
        assertFalse(model.switchTheme("Monokai", saveCurrent = true))
        assertEquals(ThemeManager.DEFAULT_NAME, model.themeName)
        assertEquals(0x0000AA, default.foreground)
    }

    @Test
    fun userKeywordsAndExtensions() {
        model.open()
        model.selectLanguage("cpp")
        model.selectStyle("INSTRUCTION WORD")
        model.setUserKeywords("alpha beta")
        model.setUserExtensions("cxx2")
        assertEquals("alpha beta", model.controls.userKeywords)
        assertEquals("cxx2", model.controls.userExtensions)
        assertEquals(listOf("cxx2"), themes.current.userExtensions["cpp"])
        model.cancel()
    }

    @Test
    fun globalOverrideAndCancel() {
        model.open()
        model.selectStyle("Global override")
        model.setOverride(4, true)
        assertTrue(GlobalOverride.load(values).bold && model.controls.override.bold)
        model.cancel()
        assertFalse("Cancel puts the override back", GlobalOverride.load(values).bold)
        model.open()
        model.selectStyle("Global override")
        model.setOverride(0, true)
        assertTrue(model.saveAndClose())
        assertTrue(GlobalOverride.load(values).foreground)
    }
}
