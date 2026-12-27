package app.inkpad.settings

import app.inkpad.EditorHost
import app.inkpad.editorTest
import app.inkpad.engine.EditorStyler
import app.inkpad.engine.Margin
import app.inkpad.generated.Sci
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The Preferences and the Global override in a real editor. */
class StylerPreferencesTest {
    private fun EditorHost.apply(preferences: Preferences, language: String = "cpp", override: GlobalOverride = GlobalOverride()) {
        EditorStyler(data.catalog, { preferences }, { override }).apply(data.catalog.language(language)!!, data.theme, view)
    }

    private fun EditorHost.get(message: Int, wParam: Int = 0): Int = view.send(message, wParam)

    @Test
    fun theDefaults() = editorTest {
        apply(Preferences())
        assertEquals(1, get(Sci.SCI_GETEXTRAASCENT))
        assertEquals(1, get(Sci.SCI_GETEXTRADESCENT))
        assertEquals(600, get(Sci.SCI_GETCARETPERIOD))
        assertEquals(0, get(Sci.SCI_GETENDATLASTLINE))
        assertEquals(1, get(Sci.SCI_GETMULTIPLESELECTION))
        assertEquals(Sci.EDGE_NONE, get(Sci.SCI_GETEDGEMODE))
        assertTrue(get(Sci.SCI_GETMARGINWIDTHN, Margin.LINE_NUMBER) > 0)
        assertEquals(Sci.SC_MARK_RGBAIMAGE, get(Sci.SCI_MARKERSYMBOLDEFINED, Sci.SC_MARKNUM_FOLDEROPEN))
    }

    @Test
    fun editingAndMarginSettingsReachTheEditor() = editorTest {
        apply(
            Preferences(
                caretWidth = 4, caretBlinkRate = 0, currentLineIndicator = CurrentLineIndicator.FRAME, currentLineFrameWidth = 3,
                scrollBeyondLastLine = false, lineWrap = LineWrap.INDENT, showLineNumbers = false, showBookmarkMargin = false,
                edgeColumns = listOf(80, 120), paddingLeft = 7, paddingRight = 5, lineSpacing = 3, multiEditing = false, virtualSpace = true,
            ),
        )
        assertEquals(Sci.CARETSTYLE_BLOCK, get(Sci.SCI_GETCARETSTYLE) and Sci.CARETSTYLE_BLOCK)
        assertEquals(0, get(Sci.SCI_GETCARETPERIOD))
        assertEquals(3, get(Sci.SCI_GETCARETLINEFRAME))
        assertEquals(1, get(Sci.SCI_GETENDATLASTLINE))
        assertEquals(Sci.SC_WRAPINDENT_INDENT, get(Sci.SCI_GETWRAPINDENTMODE))
        assertEquals(0, get(Sci.SCI_GETMARGINWIDTHN, Margin.LINE_NUMBER))
        assertEquals(0, get(Sci.SCI_GETMARGINWIDTHN, Margin.SYMBOL))
        assertEquals(Sci.EDGE_MULTILINE, get(Sci.SCI_GETEDGEMODE))
        assertEquals(7, get(Sci.SCI_GETMARGINLEFT))
        assertEquals(5, get(Sci.SCI_GETMARGINRIGHT))
        assertEquals(2, get(Sci.SCI_GETEXTRAASCENT))
        assertEquals(1, get(Sci.SCI_GETEXTRADESCENT))
        assertEquals(0, get(Sci.SCI_GETMULTIPLESELECTION))
        assertTrue(get(Sci.SCI_GETVIRTUALSPACEOPTIONS) and Sci.SCVS_USERACCESSIBLE != 0)
        // What the window calls while typing must not bring hidden line numbers back.
        EditorStyler.updateLineNumberWidth(view)
        assertEquals(0, get(Sci.SCI_GETMARGINWIDTHN, Margin.LINE_NUMBER))
    }

    @Test
    fun lineNumbersOfConstantWidthHoldTheWholeDocument() = editorTest {
        text = "x\n".repeat(20000)
        apply(Preferences())
        val dynamic = get(Sci.SCI_GETMARGINWIDTHN, Margin.LINE_NUMBER)
        apply(Preferences(lineNumberDynamicWidth = false))
        EditorStyler.updateLineNumberWidth(view)
        assertTrue(get(Sci.SCI_GETMARGINWIDTHN, Margin.LINE_NUMBER) > dynamic)
    }

    @Test
    fun foldStylesAndNone() = editorTest {
        apply(Preferences(foldMarkStyle = FoldMarkStyle.BOX))
        assertEquals(Sci.SC_MARK_LCORNER, get(Sci.SCI_MARKERSYMBOLDEFINED, Sci.SC_MARKNUM_FOLDERTAIL))
        apply(Preferences(foldMarkStyle = FoldMarkStyle.CIRCLE))
        assertEquals(Sci.SC_MARK_CIRCLEPLUS, get(Sci.SCI_MARKERSYMBOLDEFINED, Sci.SC_MARKNUM_FOLDER))
        apply(Preferences(foldMarkStyle = FoldMarkStyle.SIMPLE))
        assertEquals(Sci.SC_MARK_MINUS, get(Sci.SCI_MARKERSYMBOLDEFINED, Sci.SC_MARKNUM_FOLDEROPEN))
        apply(Preferences(foldMarkStyle = FoldMarkStyle.NONE))
        assertEquals(0, get(Sci.SCI_GETMARGINWIDTHN, Margin.FOLD))
    }

    @Test
    fun oneEdgeColumnInBackgroundMode() = editorTest {
        apply(Preferences(edgeColumns = listOf(100), edgeBackgroundMode = true))
        assertEquals(Sci.EDGE_BACKGROUND, get(Sci.SCI_GETEDGEMODE))
        assertEquals(100, get(Sci.SCI_GETEDGECOLUMN))
    }

    @Test
    fun indentationAndSqlSettings() = editorTest {
        apply(Preferences(languageTabs = mapOf("sql" to TabSetting(2, true, true)), sqlBackslashEscapes = false), "sql")
        assertEquals(2, get(Sci.SCI_GETTABWIDTH))
        assertEquals(0, get(Sci.SCI_GETUSETABS))
        assertEquals(1, get(Sci.SCI_GETBACKSPACEUNINDENTS))
        assertEquals(0, view.send(Sci.SCI_GETPROPERTYINT, "sql.backslash.escapes", 7L).toInt())
        apply(Preferences(), "python")
        assertEquals("langs.model.xml: spaces", 0, get(Sci.SCI_GETUSETABS))
    }

    @Test
    fun fontSizesAreScaledUnlessTurnedOff() = editorTest {
        val size = data.theme.global("Default Style")!!.fontSize!!
        apply(Preferences())
        assertEquals(EditorStyler.viewSize(size), get(Sci.SCI_STYLEGETSIZE, Sci.STYLE_DEFAULT))
        apply(Preferences(scaleWindowsFontSizes = false))
        assertEquals(size, get(Sci.SCI_STYLEGETSIZE, Sci.STYLE_DEFAULT))
    }

    @Test
    fun theGlobalOverrideForcesItsStyle() = editorTest {
        apply(Preferences())
        val own = get(Sci.SCI_STYLEGETFORE, Sci.SCE_C_WORD)
        apply(Preferences(), override = GlobalOverride(foreground = true))
        val forced = data.theme.global("Global override")!!.foreground!!
        assertNotEquals(own, forced)
        assertEquals(forced, get(Sci.SCI_STYLEGETFORE, Sci.SCE_C_WORD))
    }
}
