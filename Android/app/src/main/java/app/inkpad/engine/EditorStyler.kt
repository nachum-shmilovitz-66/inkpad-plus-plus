package app.inkpad.engine

import app.inkpad.core.LanguageCatalog
import app.inkpad.core.LexerRecipe
import app.inkpad.core.StyleEntry
import app.inkpad.core.StyleTheme
import app.inkpad.core.keywordClassIndex
import app.inkpad.core.scintillaColour
import app.inkpad.generated.LanguageInfo
import app.inkpad.generated.Sci
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Margins, in upstream's order: line numbers, bookmarks/symbols, folding. */
object Margin {
    const val LINE_NUMBER = 0
    const val SYMBOL = 1
    const val FOLD = 2
}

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
 * Applies upstream's editor defaults, lexers and styler themes to a ScintillaView: the Android
 * counterpart of EditorStyler.swift, with the defaults of its Preferences (the settings are A4).
 */
class EditorStyler(private val catalog: LanguageCatalog) {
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
        v.set(Sci.SCI_SETENDATLASTLINE, 0)

        v.set(Sci.SCI_SETMULTIPLESELECTION, 1)
        v.set(Sci.SCI_SETADDITIONALSELECTIONTYPING, 1)
        v.set(Sci.SCI_SETMULTIPASTE, Sci.SC_MULTIPASTE_EACH)
        v.set(Sci.SCI_SETVIRTUALSPACEOPTIONS, Sci.SCVS_RECTANGULARSELECTION)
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

        // The desktop's view defaults: a little air between the lines, a caret that blinks.
        v.set(Sci.SCI_SETEXTRAASCENT, 1)
        v.set(Sci.SCI_SETEXTRADESCENT, 1)
        v.set(Sci.SCI_SETCARETSTYLE, Sci.CARETSTYLE_LINE)
        v.set(Sci.SCI_SETCARETWIDTH, 2)
        v.set(Sci.SCI_SETCARETPERIOD, 600)
        v.set(Sci.SCI_SETWRAPINDENTMODE, Sci.SC_WRAPINDENT_SAME)
        for (eol in listOf("\r", "\n", "\r\n")) v.send(Sci.SCI_SETREPRESENTATIONAPPEARANCE, eol, Sci.SC_REPRESENTATION_BLOB.toLong())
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

        // Tabs from langs.model.xml: the size, and 128 for spaces instead of tabs.
        val definition = catalog.languages[language.name]
        val tabs = definition?.tabSettings?.takeIf { it and 0x7F != 0 }
        v.set(Sci.SCI_SETTABWIDTH, tabs?.and(0x7F) ?: 4)
        v.set(Sci.SCI_SETUSETABS, if (tabs != null && tabs and 0x80 != 0) 0 else 1)
        v.set(Sci.SCI_SETBACKSPACEUNINDENTS, if (tabs != null && definition.backspaceUnindent) 1 else 0)
        val lookForward = language.name in LexerRecipe.lookForwardIndentGuides
        v.set(Sci.SCI_SETINDENTATIONGUIDES, if (lookForward) Sci.SC_IV_LOOKFORWARD else Sci.SC_IV_LOOKBOTH)
        v.set(Sci.SCI_SETMARGINWIDTHN, Margin.FOLD, if (language.name in LexerRecipe.noFoldMargin) 0 else FOLD_WIDTH)

        // 4. Styles: default, clear all, globals, then the lexer's.
        val default = theme.global("Default Style")
        if (default != null) {
            paint(Sci.STYLE_DEFAULT, default, v)
        } else {
            v.send(Sci.SCI_STYLESETFONT, Sci.STYLE_DEFAULT.toLong(), EditorFonts.MONOSPACE)
            v.set(Sci.SCI_STYLESETSIZE, Sci.STYLE_DEFAULT, 14)
        }
        v.set(Sci.SCI_STYLECLEARALL)
        // 33 line numbers, 34/35 braces, 37 indent guides; 21 to 31 are indicator colours.
        for (g in theme.globalStyles) if (g.styleID > Sci.STYLE_DEFAULT) paint(g.styleID, g, v)
        for (name in recipe.embeddedStyles.ifEmpty { listOf(language.name) }) {
            for (style in theme.lexerStyles[name].orEmpty()) paint(style.styleID, style, v)
        }
        for (style in recipe.eolFilled) v.set(Sci.SCI_STYLESETEOLFILLED, style, 1)

        applyColours(theme, v)
        v.send(Sci.SCI_COLOURISE, 0, -1)
        updateLineNumberWidth(v)
    }

    private fun paint(id: Int, s: StyleEntry, v: ScintillaView) {
        s.foreground?.let { v.set(Sci.SCI_STYLESETFORE, id, it) }
        s.background?.let { v.set(Sci.SCI_STYLESETBACK, id, it) }
        s.fontName?.let { v.send(Sci.SCI_STYLESETFONT, id.toLong(), it) }
        s.fontSize?.let { v.set(Sci.SCI_STYLESETSIZE, id, viewSize(it)) }
        if (s.fontStyle != null) {
            v.set(Sci.SCI_STYLESETBOLD, id, if (s.isBold) 1 else 0)
            v.set(Sci.SCI_STYLESETITALIC, id, if (s.isItalic) 1 else 0)
            v.set(Sci.SCI_STYLESETUNDERLINE, id, if (s.isUnderline) 1 else 0)
        }
    }

    /** The global entries that are colours, not text styles. */
    private fun applyColours(theme: StyleTheme, v: ScintillaView) {
        fun element(element: Int, colour: Int?) {
            // Scintilla's element colours are ABGR, here opaque.
            if (colour != null) v.send(Sci.SCI_SETELEMENTCOLOUR, element.toLong(), colour.toLong() or 0xFF000000L)
        }
        element(Sci.SC_ELEMENT_CARET_LINE_BACK, theme.global("Current line background colour")?.background)
        val selection = theme.global("Selected text colour")?.background
        element(Sci.SC_ELEMENT_SELECTION_BACK, selection)
        element(Sci.SC_ELEMENT_SELECTION_INACTIVE_BACK, selection)
        element(Sci.SC_ELEMENT_SELECTION_ADDITIONAL_BACK, theme.global("Multi-selected text color")?.background)
        element(Sci.SC_ELEMENT_CARET, theme.global("Caret colour")?.foreground)
        element(Sci.SC_ELEMENT_CARET_ADDITIONAL, theme.global("Multi-edit carets color")?.foreground)
        theme.global("Bookmark margin")?.background?.let { v.set(Sci.SCI_SETMARGINBACKN, Margin.SYMBOL, it) }
        for (entry in MarkIndicator.themeEntries) {
            (theme.global(entry.name)?.background ?: scintillaColour(entry.fallback))?.let { v.set(Sci.SCI_INDICSETFORE, entry.indicator, it) }
        }
        theme.global("Fold margin")?.let { margin ->
            margin.background?.let { v.set(Sci.SCI_SETFOLDMARGINCOLOUR, 1, it) }
            margin.foreground?.let { v.set(Sci.SCI_SETFOLDMARGINHICOLOUR, 1, it) }
        }
        val fold = theme.global("Fold")?.foreground ?: DEFAULT_FOLD_COLOUR
        for ((marker, shape) in foldMarks) {
            v.defineMarkerImage(marker, MarkerImages.FOLD_POINTS * MarkerImages.SCALE, MarkerImages.fold(shape, fold))
        }
        v.set(Sci.SCI_MARKERDEFINE, Sci.SC_MARKNUM_FOLDERSUB, Sci.SC_MARK_EMPTY)
    }

    companion object {
        private const val SYMBOL_WIDTH = 16
        private const val FOLD_WIDTH = 14
        private const val DEFAULT_FOLD_COLOUR = 0x8E8E8E

        private val foldMarks = listOf(
            Sci.SC_MARKNUM_FOLDEROPEN to FoldMark.OPEN, Sci.SC_MARKNUM_FOLDEROPENMID to FoldMark.OPEN,
            Sci.SC_MARKNUM_FOLDER to FoldMark.CLOSED, Sci.SC_MARKNUM_FOLDEREND to FoldMark.CLOSED,
            Sci.SC_MARKNUM_FOLDERTAIL to FoldMark.END, Sci.SC_MARKNUM_FOLDERMIDTAIL to FoldMark.END,
        )

        /** Themes give Windows points (96 dpi); the view's unit is a density-independent pixel, as a point is on the Mac. */
        fun viewSize(windowsPoints: Int): Int = (windowsPoints * 4 / 3.0).roundToInt()

        /** Wide enough for the last line on the screen, and never for fewer than three digits. */
        fun updateLineNumberWidth(v: ScintillaView) {
            val lastVisible = v.send(Sci.SCI_GETFIRSTVISIBLELINE) + v.send(Sci.SCI_LINESONSCREEN)
            val lastLine = min(v.send(Sci.SCI_DOCLINEFROMVISIBLE, lastVisible) + 1, v.send(Sci.SCI_GETLINECOUNT))
            val digits = max(3, lastLine.toString().length)
            val width = v.send(Sci.SCI_TEXTWIDTH, Sci.STYLE_LINENUMBER.toLong(), "8".repeat(digits)).toInt() + 8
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
