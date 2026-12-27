package app.inkpad.engine

import app.inkpad.R
import app.inkpad.core.LanguageCatalog
import app.inkpad.core.LexerRecipe
import app.inkpad.core.StyleEntry
import app.inkpad.core.StyleTheme
import app.inkpad.core.keywordClassIndex
import app.inkpad.core.scintillaColour
import app.inkpad.generated.LanguageInfo
import app.inkpad.generated.Sci
import app.inkpad.settings.CurrentLineIndicator
import app.inkpad.settings.FoldMarkStyle
import app.inkpad.settings.GlobalOverride
import app.inkpad.settings.LineWrap
import app.inkpad.settings.Preferences
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Margins, in upstream's order: line numbers, bookmarks/symbols, folding. */
object Margin {
    const val LINE_NUMBER = 0
    const val SYMBOL = 1
    const val FOLD = 2
}

/** What the line-number margin of an editor shows; kept on the view for [EditorStyler.updateLineNumberWidth]. */
private enum class LineNumbers { HIDDEN, DYNAMIC, CONSTANT }

/** Indicators and the marker of Mark All, the token styles and bookmarks, numbered as in upstream. */
object MarkIndicator {
    const val FIND_MARK = 31
    const val INCREMENTAL = 28
    const val BOOKMARK = 20

    class ThemeEntry(val indicator: Int, val name: String, val fallback: String)

    /** The stylers entry for each indicator, and upstream's fallback colour (RRGGBB). */
    val themeEntries = listOf(
        ThemeEntry(FIND_MARK, "Find Mark Style", "FF0000"),
        ThemeEntry(INCREMENTAL, "Incremental highlight all", "0080FF"),
        ThemeEntry(25, "Mark Style 1", "00FFFF"),
        ThemeEntry(24, "Mark Style 2", "FF8000"),
        ThemeEntry(23, "Mark Style 3", "FFFF00"),
        ThemeEntry(22, "Mark Style 4", "8000FF"),
        ThemeEntry(21, "Mark Style 5", "008000"),
    )
}

/**
 * Applies upstream's editor defaults, lexers, styler themes and the user's Preferences to a
 * ScintillaView: the Android counterpart of EditorStyler.swift.
 */
class EditorStyler(
    private val catalog: LanguageCatalog,
    private val preferences: () -> Preferences = { Preferences() },
    private val globalOverride: () -> GlobalOverride = { GlobalOverride() },
) {
    private fun ScintillaView.set(message: Int, wParam: Int = 0, lParam: Int = 0) {
        send(message, wParam, lParam)
    }

    /** One-time setup that does not depend on the language. */
    fun configure(v: ScintillaView) {
        v.set(Sci.SCI_SETCODEPAGE, Sci.SC_CP_UTF8)
        v.set(Sci.SCI_SETTABWIDTH, 4)
        v.set(Sci.SCI_SETUSETABS, 1)
        v.set(Sci.SCI_SETCARETLINEVISIBLE, 1)
        v.set(Sci.SCI_SETCARETLINEVISIBLEALWAYS, 1)
        v.set(Sci.SCI_SETINDENTATIONGUIDES, Sci.SC_IV_LOOKBOTH)
        v.set(Sci.SCI_SETSCROLLWIDTH, 1)
        v.set(Sci.SCI_SETSCROLLWIDTHTRACKING, 1)

        v.set(Sci.SCI_SETADDITIONALSELECTIONTYPING, 1)
        v.set(Sci.SCI_SETMULTIPASTE, Sci.SC_MULTIPASTE_EACH)
        // Text is dragged with the desktop's drag and drop only; a finger on the selection scrolls.
        v.set(Sci.SCI_SETDRAGDROPENABLED, 0)

        v.set(Sci.SCI_SETMARGINTYPEN, Margin.LINE_NUMBER, Sci.SC_MARGIN_NUMBER)
        v.set(Sci.SCI_SETMARGINTYPEN, Margin.SYMBOL, Sci.SC_MARGIN_COLOUR)
        v.set(Sci.SCI_SETMARGINWIDTHN, Margin.SYMBOL, SYMBOL_WIDTH)
        v.set(Sci.SCI_SETMARGINSENSITIVEN, Margin.SYMBOL, 1)
        v.set(Sci.SCI_SETMARGINMASKN, Margin.SYMBOL, (1 shl MarkIndicator.BOOKMARK) or (1 shl 19) or (1 shl 18))
        v.defineMarkerImage(MarkIndicator.BOOKMARK, MarkerImages.BOOKMARK_POINTS * MarkerImages.SCALE, MarkerImages.bookmark())
        for (entry in MarkIndicator.themeEntries) {
            v.set(Sci.SCI_INDICSETSTYLE, entry.indicator, Sci.INDIC_ROUNDBOX)
            v.set(Sci.SCI_INDICSETALPHA, entry.indicator, 100)
            v.set(Sci.SCI_INDICSETUNDER, entry.indicator, 1)
        }
        v.set(Sci.SCI_SETMARGINTYPEN, Margin.FOLD, Sci.SC_MARGIN_SYMBOL)
        v.send(Sci.SCI_SETMARGINMASKN, Margin.FOLD.toLong(), Sci.SC_MASK_FOLDERS)
        v.set(Sci.SCI_SETMARGINSENSITIVEN, Margin.FOLD, 1)
        v.set(Sci.SCI_SETAUTOMATICFOLD, Sci.SC_AUTOMATICFOLD_SHOW or Sci.SC_AUTOMATICFOLD_CLICK or Sci.SC_AUTOMATICFOLD_CHANGE)
        v.set(Sci.SCI_SETFOLDFLAGS, Sci.SC_FOLDFLAG_LINEAFTER_CONTRACTED)
        v.set(Sci.SCI_MARKERENABLEHIGHLIGHT, 1)

        // What the app listens to: text and style changes, not every container notification.
        v.set(Sci.SCI_SETMODEVENTMASK, Sci.SC_MOD_INSERTTEXT or Sci.SC_MOD_DELETETEXT)
    }

    /** The Lexilla lexer a language uses; null for none. */
    fun lexerName(language: LanguageInfo): String? {
        val name = LexerRecipe.recipe(language.name).lexer ?: language.lexer
        // "user" needs upstream's user-defined languages, which are not ported (MAC-64).
        return name.takeUnless { it == "null" || it == "user" }
    }

    /** Selects the lexer for [language], loads its keywords, and paints [theme]. */
    fun apply(language: LanguageInfo, theme: StyleTheme, v: ScintillaView) {
        val recipe = LexerRecipe.recipe(language.name)

        // 1. Lexer (substyles belong to the previous lexer and go with it).
        v.set(Sci.SCI_FREESUBSTYLES)
        if (!v.setLexer(lexerName(language))) v.setLexer(null)

        // 2. Keywords: the stylers' user words first, then langs.model.xml's.
        fun words(source: LexerRecipe.Words): String {
            val name = source.language ?: language.name
            val user = theme.lexerStyles[name].orEmpty()
                .filter { it.userWords.isNotEmpty() && it.keywordClass?.let(::keywordClassIndex) == source.keywordClass }
                .map(StyleEntry::userWords)
            return (user + listOfNotNull(catalog.languages[name]?.keywords?.get(source.keywordClass))).joinToString(" ")
        }
        val sets = recipe.keywordSets ?: (0..8).associateWith { LexerRecipe.Words(null, it) }
        for (set in 0..8) v.send(Sci.SCI_SETKEYWORDS, set.toLong(), sets[set]?.let(::words).orEmpty())

        // 3. Lexer properties, then substyles.
        for ((key, value) in recipe.allProperties) v.send(Sci.SCI_SETPROPERTY, key, value)
        for (sub in recipe.substyles) {
            val first = v.send(Sci.SCI_ALLOCATESUBSTYLES, sub.base, sub.count)
            if (first < 0) continue
            for (i in 0 until sub.count) {
                v.send(Sci.SCI_SETIDENTIFIERS, (first + i).toLong(), words(LexerRecipe.Words(sub.language, sub.firstClass + i)))
            }
        }

        // Tabs (Settings › Indentation, else langs.model.xml's, else the default), indent guides, the SQL option, the fold margin.
        val prefs = preferences()
        val tabs = prefs.tabs(language.name, catalog)
        v.set(Sci.SCI_SETTABWIDTH, max(tabs.size, 1))
        v.set(Sci.SCI_SETUSETABS, if (tabs.useSpaces) 0 else 1)
        v.set(Sci.SCI_SETBACKSPACEUNINDENTS, if (tabs.backspaceUnindent) 1 else 0)
        val lookForward = language.name in LexerRecipe.lookForwardIndentGuides
        v.set(Sci.SCI_SETINDENTATIONGUIDES, if (lookForward) Sci.SC_IV_LOOKFORWARD else Sci.SC_IV_LOOKBOTH)
        if (language.name == "sql" || language.name == "mssql") {
            v.send(Sci.SCI_SETPROPERTY, "sql.backslash.escapes", if (prefs.sqlBackslashEscapes) "1" else "0")
        }
        val foldMargin = language.name !in LexerRecipe.noFoldMargin && prefs.foldMarkStyle != FoldMarkStyle.NONE
        v.set(Sci.SCI_SETMARGINWIDTHN, Margin.FOLD, if (foldMargin) FOLD_WIDTH else 0)

        // 4. Styles: default, clear all, globals, then the lexer's, each through the Global override.
        val override = globalOverride()
        val overrideStyle = theme.global("Global override")
        fun paint(id: Int, style: StyleEntry) = paint(id, override.apply(style, id, overrideStyle), v, prefs.scaleWindowsFontSizes)
        val default = theme.global("Default Style")
        if (default != null) {
            paint(Sci.STYLE_DEFAULT, default)
        } else {
            v.send(Sci.SCI_STYLESETFONT, Sci.STYLE_DEFAULT.toLong(), EditorFonts.MONOSPACE)
            v.set(Sci.SCI_STYLESETSIZE, Sci.STYLE_DEFAULT, 14)
        }
        v.set(Sci.SCI_STYLECLEARALL)
        // 33 line numbers, 34/35 braces, 37 indent guides; 21 to 31 are indicator colours.
        for (g in theme.globalStyles) if (g.styleID > Sci.STYLE_DEFAULT) paint(g.styleID, g)
        for (name in recipe.embeddedStyles.ifEmpty { listOf(language.name) }) {
            for (style in theme.lexerStyles[name].orEmpty()) paint(style.styleID, style)
        }
        for (style in recipe.eolFilled) v.set(Sci.SCI_STYLESETEOLFILLED, style, 1)

        applyColours(theme, v)
        applyViewPreferences(prefs, theme, v)
        v.send(Sci.SCI_COLOURISE, 0, -1)
    }

    private fun paint(id: Int, s: StyleEntry, v: ScintillaView, scaleSizes: Boolean) {
        s.foreground?.let { v.set(Sci.SCI_STYLESETFORE, id, it) }
        s.background?.let { v.set(Sci.SCI_STYLESETBACK, id, it) }
        s.fontName?.let { v.send(Sci.SCI_STYLESETFONT, id.toLong(), it) }
        s.fontSize?.let { v.set(Sci.SCI_STYLESETSIZE, id, viewSize(it, scaleSizes)) }
        if (s.fontStyle != null) {
            v.set(Sci.SCI_STYLESETBOLD, id, if (s.isBold) 1 else 0)
            v.set(Sci.SCI_STYLESETITALIC, id, if (s.isItalic) 1 else 0)
            v.set(Sci.SCI_STYLESETUNDERLINE, id, if (s.isUnderline) 1 else 0)
        }
    }

    /** The global entries that are colours, not text styles. */
    private fun applyColours(theme: StyleTheme, v: ScintillaView) {
        fun element(element: Int, colour: Int?) {
            // Scintilla's element colours are ABGR, here opaque. One the theme lacks must not keep the last theme's.
            if (colour != null) {
                v.send(Sci.SCI_SETELEMENTCOLOUR, element.toLong(), colour.toLong() or 0xFF000000L)
            } else {
                v.set(Sci.SCI_RESETELEMENTCOLOUR, element)
            }
        }
        element(Sci.SC_ELEMENT_CARET_LINE_BACK, theme.global("Current line background colour")?.background)
        val selection = theme.global("Selected text colour")?.background
        element(Sci.SC_ELEMENT_SELECTION_BACK, selection)
        element(Sci.SC_ELEMENT_SELECTION_INACTIVE_BACK, selection)
        element(Sci.SC_ELEMENT_SELECTION_ADDITIONAL_BACK, theme.global("Multi-selected text color")?.background)
        element(Sci.SC_ELEMENT_CARET, theme.global("Caret colour")?.foreground)
        element(Sci.SC_ELEMENT_CARET_ADDITIONAL, theme.global("Multi-edit carets color")?.foreground)
        theme.global("Edge colour")?.foreground?.let { v.set(Sci.SCI_SETEDGECOLOUR, it) }
        theme.global("Bookmark margin")?.background?.let { v.set(Sci.SCI_SETMARGINBACKN, Margin.SYMBOL, it) }
        for (entry in MarkIndicator.themeEntries) {
            (theme.global(entry.name)?.background ?: scintillaColour(entry.fallback))?.let { v.set(Sci.SCI_INDICSETFORE, entry.indicator, it) }
        }
        val fold = theme.global("Fold")
        val active = theme.global("Fold active")?.foreground
        for (marker in Sci.SC_MARKNUM_FOLDEREND..Sci.SC_MARKNUM_FOLDEROPEN) {
            // ScintillaEditView::defineMarker: fore = fgColor, back = bgColor.
            fold?.foreground?.let { v.set(Sci.SCI_MARKERSETFORE, marker, it) }
            fold?.background?.let { v.set(Sci.SCI_MARKERSETBACK, marker, it) }
            if (fold != null && active != null) v.set(Sci.SCI_MARKERSETBACKSELECTED, marker, active)
        }
        val margin = theme.global("Fold margin")
        val back = margin?.background
        val fore = margin?.foreground
        v.set(Sci.SCI_SETFOLDMARGINCOLOUR, if (back != null) 1 else 0, back ?: 0)
        v.set(Sci.SCI_SETFOLDMARGINHICOLOUR, if (fore != null) 1 else 0, fore ?: 0)
    }

    /** The Preferences that are view settings in upstream (Editing, Margins/Border/Edge). */
    fun applyViewPreferences(p: Preferences, theme: StyleTheme, v: ScintillaView) {
        // MAC-80: extra space between lines, the odd unit above.
        v.set(Sci.SCI_SETEXTRAASCENT, (p.lineSpacing + 1) / 2)
        v.set(Sci.SCI_SETEXTRADESCENT, p.lineSpacing / 2)
        // Current line: none, a highlighted background (the theme's colour), or a frame.
        v.set(Sci.SCI_SETCARETLINEVISIBLE, if (p.currentLineIndicator == CurrentLineIndicator.NONE) 0 else 1)
        v.set(Sci.SCI_SETCARETLINEFRAME, if (p.currentLineIndicator == CurrentLineIndicator.FRAME) max(p.currentLineFrameWidth, 1) else 0)
        // Caret: 0 to 3 wide, Block, Block After; blink period (0 = steady).
        when (p.caretWidth) {
            4 -> v.set(Sci.SCI_SETCARETSTYLE, Sci.CARETSTYLE_BLOCK)
            5 -> v.set(Sci.SCI_SETCARETSTYLE, Sci.CARETSTYLE_BLOCK or Sci.CARETSTYLE_BLOCK_AFTER)
            else -> {
                v.set(Sci.SCI_SETCARETSTYLE, Sci.CARETSTYLE_LINE)
                v.set(Sci.SCI_SETCARETWIDTH, p.caretWidth.coerceIn(0, 3))
            }
        }
        v.set(Sci.SCI_SETCARETPERIOD, p.caretBlinkRate)
        val wrapIndent = when (p.lineWrap) {
            LineWrap.DEFAULT -> Sci.SC_WRAPINDENT_FIXED
            LineWrap.ALIGNED -> Sci.SC_WRAPINDENT_SAME
            LineWrap.INDENT -> Sci.SC_WRAPINDENT_INDENT
        }
        v.set(Sci.SCI_SETWRAPINDENTMODE, wrapIndent)
        val virtual = if (p.virtualSpace) Sci.SCVS_USERACCESSIBLE or Sci.SCVS_NOWRAPLINESTART else 0
        v.set(Sci.SCI_SETVIRTUALSPACEOPTIONS, Sci.SCVS_RECTANGULARSELECTION or virtual)
        v.set(Sci.SCI_SETENDATLASTLINE, if (p.scrollBeyondLastLine) 0 else 1)
        v.set(Sci.SCI_SETMULTIPLESELECTION, if (p.multiEditing) 1 else 0)
        val representation = if (p.eolRounded) Sci.SC_REPRESENTATION_BLOB else Sci.SC_REPRESENTATION_PLAIN
        for (eol in listOf("\r", "\n", "\r\n")) v.send(Sci.SCI_SETREPRESENTATIONAPPEARANCE, eol, representation.toLong())

        defineFoldMarkers(p.foldMarkStyle, theme, v)

        // Margins, edge, padding.
        v.set(Sci.SCI_SETMARGINWIDTHN, Margin.SYMBOL, if (p.showBookmarkMargin) SYMBOL_WIDTH else 0)
        v.setTag(
            R.id.settings_line_numbers,
            when {
                !p.showLineNumbers -> LineNumbers.HIDDEN
                p.lineNumberDynamicWidth -> LineNumbers.DYNAMIC
                else -> LineNumbers.CONSTANT
            },
        )
        updateLineNumberWidth(v)
        v.set(Sci.SCI_MULTIEDGECLEARALL)
        val edgeColour = theme.global("Edge colour")?.foreground ?: DEFAULT_EDGE_COLOUR
        val columns = p.edgeColumns.filter { it in Preferences.EDGE_COLUMNS }
        when {
            columns.isEmpty() -> v.set(Sci.SCI_SETEDGEMODE, Sci.EDGE_NONE)
            columns.size == 1 && p.edgeBackgroundMode -> {
                v.set(Sci.SCI_SETEDGEMODE, Sci.EDGE_BACKGROUND)
                v.set(Sci.SCI_SETEDGECOLUMN, columns[0])
                v.set(Sci.SCI_SETEDGECOLOUR, edgeColour)
            }
            else -> {
                v.set(Sci.SCI_SETEDGEMODE, Sci.EDGE_MULTILINE)
                for (column in columns) v.set(Sci.SCI_MULTIEDGEADDLINE, column, edgeColour)
            }
        }
        v.set(Sci.SCI_SETMARGINLEFT, 0, max(p.paddingLeft, 0))
        v.set(Sci.SCI_SETMARGINRIGHT, 0, max(p.paddingRight, 0))
    }

    /** Fold markers: Simple, Arrow, Circle tree, Box tree (None hides the margin, in apply). */
    private fun defineFoldMarkers(style: FoldMarkStyle, theme: StyleTheme, v: ScintillaView) {
        val markers = intArrayOf(
            Sci.SC_MARKNUM_FOLDEROPEN, Sci.SC_MARKNUM_FOLDER, Sci.SC_MARKNUM_FOLDERSUB, Sci.SC_MARKNUM_FOLDERTAIL,
            Sci.SC_MARKNUM_FOLDEREND, Sci.SC_MARKNUM_FOLDEROPENMID, Sci.SC_MARKNUM_FOLDERMIDTAIL,
        )
        fun define(vararg symbols: Int) = symbols.forEachIndexed { index, symbol -> v.set(Sci.SCI_MARKERDEFINE, markers[index], symbol) }
        when (style) {
            FoldMarkStyle.SIMPLE -> define(
                Sci.SC_MARK_MINUS, Sci.SC_MARK_PLUS, Sci.SC_MARK_EMPTY, Sci.SC_MARK_EMPTY, Sci.SC_MARK_EMPTY, Sci.SC_MARK_EMPTY,
                Sci.SC_MARK_EMPTY,
            )
            FoldMarkStyle.ARROW -> {
                // MAC-82: BBEdit's small triangles, and a corner on the line that closes each block.
                val colour = theme.global("Fold")?.foreground ?: DEFAULT_FOLD_COLOUR
                for ((marker, shape) in foldMarks) {
                    v.defineMarkerImage(marker, MarkerImages.FOLD_POINTS * MarkerImages.SCALE, MarkerImages.fold(shape, colour))
                }
                v.set(Sci.SCI_MARKERDEFINE, Sci.SC_MARKNUM_FOLDERSUB, Sci.SC_MARK_EMPTY)
            }
            FoldMarkStyle.CIRCLE -> define(
                Sci.SC_MARK_CIRCLEMINUS, Sci.SC_MARK_CIRCLEPLUS, Sci.SC_MARK_VLINE, Sci.SC_MARK_LCORNERCURVE,
                Sci.SC_MARK_CIRCLEPLUSCONNECTED, Sci.SC_MARK_CIRCLEMINUSCONNECTED, Sci.SC_MARK_TCORNERCURVE,
            )
            FoldMarkStyle.BOX, FoldMarkStyle.NONE -> define(
                Sci.SC_MARK_BOXMINUS, Sci.SC_MARK_BOXPLUS, Sci.SC_MARK_VLINE, Sci.SC_MARK_LCORNER,
                Sci.SC_MARK_BOXPLUSCONNECTED, Sci.SC_MARK_BOXMINUSCONNECTED, Sci.SC_MARK_TCORNER,
            )
        }
    }

    companion object {
        private const val SYMBOL_WIDTH = 16
        private const val FOLD_WIDTH = 14
        private const val DEFAULT_FOLD_COLOUR = 0x8E8E8E
        private const val DEFAULT_EDGE_COLOUR = 0xC0C0C0

        private val foldMarks = listOf(
            Sci.SC_MARKNUM_FOLDEROPEN to FoldMark.OPEN, Sci.SC_MARKNUM_FOLDEROPENMID to FoldMark.OPEN,
            Sci.SC_MARKNUM_FOLDER to FoldMark.CLOSED, Sci.SC_MARKNUM_FOLDEREND to FoldMark.CLOSED,
            Sci.SC_MARKNUM_FOLDERTAIL to FoldMark.END, Sci.SC_MARKNUM_FOLDERMIDTAIL to FoldMark.END,
        )

        /** Themes give Windows points (96 dpi); the view's unit is a density-independent pixel, as a point is on the Mac. */
        fun viewSize(windowsPoints: Int, scaled: Boolean = true): Int = if (scaled) (windowsPoints * 4 / 3.0).roundToInt() else windowsPoints

        /**
         * The line-number margin as Settings has it: hidden, or wide enough for the line count (Constant,
         * at least 4 digits) or for the last line on the screen (Dynamic, at least 3), as upstream does.
         */
        fun updateLineNumberWidth(v: ScintillaView) {
            val mode = v.getTag(R.id.settings_line_numbers) as? LineNumbers ?: LineNumbers.DYNAMIC
            val width = if (mode == LineNumbers.HIDDEN) {
                0
            } else {
                var lastLine = v.send(Sci.SCI_GETLINECOUNT)
                if (mode == LineNumbers.DYNAMIC) {
                    val lastVisible = v.send(Sci.SCI_GETFIRSTVISIBLELINE) + v.send(Sci.SCI_LINESONSCREEN)
                    lastLine = min(v.send(Sci.SCI_DOCLINEFROMVISIBLE, lastVisible) + 1, lastLine)
                }
                val digits = max(if (mode == LineNumbers.DYNAMIC) 3 else 4, lastLine.toString().length)
                v.send(Sci.SCI_TEXTWIDTH, Sci.STYLE_LINENUMBER.toLong(), "8".repeat(digits)).toInt() + 8
            }
            if (v.send(Sci.SCI_GETMARGINWIDTHN, Margin.LINE_NUMBER) != width) v.send(Sci.SCI_SETMARGINWIDTHN, Margin.LINE_NUMBER, width)
        }

        /** Highlights the pair of braces around the caret, or marks an unmatched one. */
        fun updateBraceMatch(v: ScintillaView) {
            val caret = v.send(Sci.SCI_GETCURRENTPOS)
            fun isBrace(position: Long): Boolean =
                position >= 0 && position < v.length && v.send(Sci.SCI_GETCHARAT, position).toInt().toChar() in "()[]{}"
            val position = when {
                isBrace(caret - 1) -> caret - 1
                isBrace(caret) -> caret
                else -> {
                    v.send(Sci.SCI_BRACEHIGHLIGHT, -1, -1)
                    return
                }
            }
            val match = v.send(Sci.SCI_BRACEMATCH, position)
            if (match < 0) v.send(Sci.SCI_BRACEBADLIGHT, position) else v.send(Sci.SCI_BRACEHIGHLIGHT, position, match)
        }
    }
}
