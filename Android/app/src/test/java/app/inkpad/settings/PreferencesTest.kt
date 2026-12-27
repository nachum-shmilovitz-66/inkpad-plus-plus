package app.inkpad.settings

import app.inkpad.app.MemoryValues
import app.inkpad.core.LanguageCatalog
import app.inkpad.core.LineEnding
import app.inkpad.core.TestData
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PreferencesTest {
    private val values = MemoryValues()
    private val catalog = LanguageCatalog(TestData.langs.readBytes())

    @Test
    fun theDefaultsAreTheMacs() {
        val p = PreferenceStore(values).current
        assertEquals(LineEnding.LF, p.newDocLineEnding.lineEnding)
        assertEquals(NewDocEncoding.UTF8, p.newDocEncoding)
        assertEquals(CurrentLineIndicator.HIGHLIGHT, p.currentLineIndicator)
        assertEquals(1, p.caretWidth)
        assertEquals(600, p.caretBlinkRate)
        assertEquals(LineWrap.ALIGNED, p.lineWrap)
        assertEquals(FoldMarkStyle.ARROW, p.foldMarkStyle)
        assertEquals(2, p.lineSpacing)
        assertTrue(p.scrollBeyondLastLine && p.confirmReplaceInAllOpened && p.scaleWindowsFontSizes && p.fileStatusDetection)
        assertEquals(TabSetting(4, false, false), p.defaultTabs)
        assertEquals(1024, p.inSelectionThreshold)
        assertEquals(10, p.maxRecentFiles)
    }

    @Test
    fun aChangeIsStoredUnderTheMacsNameAndAnnounced() {
        val store = PreferenceStore(values)
        var changes = 0
        store.addListener { changes++ }
        store.update { it.copy(showLineNumbers = false, caretWidth = 3, edgeColumns = listOf(80, 120)) }
        assertEquals(1, changes)
        assertEquals("false", values["showLineNumbers"])
        assertEquals("3", values["caretWidth"])
        assertNull("untouched settings follow the app's defaults", values["lineSpacing"])
        assertEquals(store.current, PreferenceStore(values).current)
        assertEquals(listOf(80, 120), PreferenceStore(values).current.edgeColumns)
        store.update { it }
        assertEquals("nothing changed, nothing announced", 1, changes)
    }

    @Test
    fun everySettingComesBackAsItWasSaved() {
        val changed = Preferences(
            appTheme = AppTheme.DARK, newDocLineEnding = NewDocLineEnding.CRLF, newDocEncoding = NewDocEncoding.UTF16_LE, newDocLanguage = "python",
            currentLineIndicator = CurrentLineIndicator.FRAME, currentLineFrameWidth = 4, caretWidth = 5, caretBlinkRate = 0,
            lineWrap = LineWrap.INDENT, virtualSpace = true, scrollBeyondLastLine = false, multiEditing = false, eolRounded = false,
            lineSpacing = 6, foldMarkStyle = FoldMarkStyle.CIRCLE, showLineNumbers = false, lineNumberDynamicWidth = false,
            showBookmarkMargin = false, edgeColumns = listOf(72), edgeBackgroundMode = true, paddingLeft = 3, paddingRight = 4,
            defaultTabs = TabSetting(8, true, true), languageTabs = mapOf("sql" to TabSetting(2, true, false)), sqlBackslashEscapes = false,
            inSelectionThreshold = 0, fillFindWithSelection = false, fillFindMaxCharacters = 5, selectWordUnderCaret = false,
            findDialogStaysOpen = true, confirmReplaceInAllOpened = false, replaceStopsWithoutFindingNext = true, fileStatusDetection = false,
            fileStatusUpdateSilently = true, maxRecentFiles = 0, scaleWindowsFontSizes = false,
        )
        PreferenceStore(values).update { changed }
        assertEquals(changed, PreferenceStore(values).current)
        PreferenceStore(values).reset()
        assertEquals(Preferences(), PreferenceStore(values).current)
        PreferenceStore.KEYS.forEach { assertNull(it, values[it]) }
    }

    @Test
    fun brokenStoredValuesGiveTheDefaults() {
        values["caretWidth"] = "99"
        values["lineSpacing"] = "x"
        values["foldMarkStyle"] = "stars"
        values["edgeColumns"] = "[80, 0, 9000"
        values["languageTabs"] = "not json"
        val p = PreferenceStore(values).current
        assertEquals("kept in range", 5, p.caretWidth)
        assertEquals(2, p.lineSpacing)
        assertEquals(FoldMarkStyle.ARROW, p.foldMarkStyle)
        assertEquals(emptyList<Int>(), p.edgeColumns)
        assertEquals(emptyMap<String, TabSetting>(), p.languageTabs)
    }

    @Test
    fun edgeColumnParsing() {
        assertEquals(listOf(80, 120), Preferences.parseColumns("80 120  9999 x 0"))
        assertEquals(listOf(5), Preferences.parseColumns("0, 8193 ,5, 99999999999999"))
        assertEquals(emptyList<Int>(), Preferences.parseColumns(""))
    }

    @Test
    fun tabSettingsByLanguage() {
        var p = Preferences()
        assertEquals("langs.model.xml tabSettings=132", TabSetting(4, true, false), p.tabs("python", catalog))
        assertEquals(p.defaultTabs, p.tabs("sql", catalog))
        p = p.copy(languageTabs = mapOf("sql" to TabSetting(2, true, true)), defaultTabs = TabSetting(8))
        assertEquals(2, p.tabs("sql", catalog).size)
        assertEquals(8, p.tabs("c", catalog).size)
    }
}
