package app.inkpad.search

import android.annotation.SuppressLint
import android.view.GestureDetector
import android.view.KeyEvent
import android.view.MotionEvent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.inkpad.app.Workbench
import app.inkpad.app.bool
import app.inkpad.app.int
import app.inkpad.core.StyleTheme
import app.inkpad.engine.EditorFonts
import app.inkpad.engine.EditorStyler
import app.inkpad.engine.Margin
import app.inkpad.engine.ScintillaView
import app.inkpad.generated.Sci

/**
 * upstream's Search results window: a read-only editor showing the [SearchResultsModel], styled and
 * folded as upstream's searchResult lexer does, with opening, stepping through and removing hits.
 * Main thread only; [release] frees the editor.
 */
class SearchResultsPane(
    private val bench: Workbench,
    private val texts: ResultsTexts,
    private val clipboard: SearchClipboard,
    /** Opens the document of a hit and selects that one of its ranges. */
    private val open: (SearchResultHit, Int) -> Unit,
    private val openDocument: (path: String, address: String?) -> Unit,
) {
    val model = SearchResultsModel()
    var lines: List<PaneLine> = listOf(PaneLine.End)
        private set

    var isShown by mutableStateOf(false)

    /** Counts the searches shown. */
    var searches by mutableIntStateOf(0)
        private set
    var title by mutableStateOf(texts.title(null))
        private set

    /** The panel's height in dp, as the user last dragged it. */
    var height by mutableStateOf(bench.values.int(HEIGHT_KEY, DEFAULT_HEIGHT))
        private set

    var purgeForEverySearch: Boolean
        get() = bench.values.bool(PURGE_KEY, false)
        set(value) {
            bench.values[PURGE_KEY] = value.toString()
        }

    var wrapLongLines: Boolean
        get() = bench.values.bool(WRAP_KEY, false)
        set(value) {
            bench.values[WRAP_KEY] = value.toString()
            applyWrap()
        }

    private var created: ScintillaView? = null

    val view: ScintillaView get() = created ?: create().also { created = it }

    fun resizeBy(dp: Int, maximum: Int) {
        height = (height + dp).coerceIn(MINIMUM_HEIGHT, maxOf(maximum, MINIMUM_HEIGHT))
        bench.values[HEIGHT_KEY] = height.toString()
    }

    fun release() {
        created?.release()
        created = null
    }

    // region Results

    fun show(block: SearchResultsBlock) {
        model.add(block, purgeForEverySearch)
        reload()
        title = texts.title(block.hitCount)
        lines.forEachIndexed { index, line ->
            if (line is PaneLine.SearchHeader && line.block > 0) view.ask(Sci.SCI_FOLDLINE, index.toLong(), Sci.SC_FOLDACTION_CONTRACT.toLong())
        }
        view.ask(Sci.SCI_GOTOPOS, 0)
        isShown = true
        searches++
    }

    fun clearAll() {
        model.clear()
        reload()
        title = texts.title(null)
    }

    private fun reload() {
        val (text, newLines) = model.render()
        lines = newLines
        view.ask(Sci.SCI_SETREADONLY, 0)
        view.setUtf8(text.toByteArray())
        view.ask(Sci.SCI_SETREADONLY, 1)
        restyle()
    }

    /** The whole pane is styled in one message: a long list of hits must not take a call per run. */
    private fun restyle() {
        val v = view
        val styles = ByteArray(v.length.toInt())
        val bytes = v.utf8()
        lines.forEachIndexed { index, line ->
            val start = v.ask(Sci.SCI_POSITIONFROMLINE, index.toLong()).toInt()
            val length = v.ask(Sci.SCI_LINELENGTH, index.toLong()).toInt()
            if (length <= 0) return@forEachIndexed
            val level = when (line) {
                is PaneLine.SearchHeader -> {
                    styles.fill(SEARCH_HEADER_STYLE.toByte(), start, start + length)
                    Sci.SC_FOLDLEVELBASE or Sci.SC_FOLDLEVELHEADERFLAG
                }
                is PaneLine.FileHeader -> {
                    styles.fill(FILE_HEADER_STYLE.toByte(), start, start + length)
                    (Sci.SC_FOLDLEVELBASE + 1) or Sci.SC_FOLDLEVELHEADERFLAG
                }
                is PaneLine.Hit -> {
                    styleHit(styles, bytes, start, length, model.hit(line)?.segments.orEmpty())
                    Sci.SC_FOLDLEVELBASE + 2
                }
                PaneLine.End -> Sci.SC_FOLDLEVELBASE
            }
            v.ask(Sci.SCI_SETFOLDLEVEL, index.toLong(), level.toLong())
        }
        v.ask(Sci.SCI_STARTSTYLING, 0)
        v.send(Sci.SCI_SETSTYLINGEX, styles.size.toLong(), styles)
    }

    private fun styleHit(styles: ByteArray, bytes: ByteArray, start: Int, length: Int, segments: List<Span>) {
        var digit = start
        while (digit < start + length && bytes[digit].toInt().toChar() !in '0'..'9') digit++
        var colon = digit
        while (colon < start + length && bytes[colon].toInt().toChar() != ':') colon++
        if (colon < start + length) styles.fill(LINE_NUMBER_STYLE.toByte(), digit, colon)
        for (segment in segments) {
            val from = minOf(segment.start.toInt(), length)
            styles.fill(HIT_STYLE.toByte(), start + from, start + maxOf(from, minOf(segment.end.toInt(), length)))
        }
    }

    // endregion
    // region Navigation

    fun activate(index: Int, position: Long? = null) {
        val line = lines.getOrNull(index) ?: return
        when (line) {
            is PaneLine.SearchHeader, is PaneLine.FileHeader -> view.ask(Sci.SCI_TOGGLEFOLD, index.toLong())
            is PaneLine.Hit -> {
                val hit = model.hit(line) ?: return
                val column = position?.let { it - lineStart(index) }
                val which = column?.let { c -> hit.segments.indexOfFirst { c in it.start until it.end || (it.start == it.end && it.start == c) } }
                select(maxOf(which ?: 0, 0), hit, index)
            }
            PaneLine.End -> {}
        }
    }

    /** Next / Previous Search Result (F4 / Shift+F4): through the hits of the search the caret is in. */
    fun step(forward: Boolean) {
        val block = blockOf(caretLine) ?: 0
        val stops = ArrayList<Triple<Int, Int, Long>>()
        lines.forEachIndexed { index, line ->
            if (line !is PaneLine.Hit || line.block != block) return@forEachIndexed
            val start = lineStart(index)
            model.hit(line)?.segments?.forEachIndexed { segment, span -> stops += Triple(index, segment, start + span.start) }
        }
        if (stops.isEmpty()) return bench.beep()
        val current = view.selectionStart
        val (index, segment, _) = if (forward) stops.firstOrNull { it.third > current } ?: stops.first()
        else stops.lastOrNull { it.third < current } ?: stops.last()
        val hit = model.hit(lines[index]) ?: return
        select(segment, hit, index)
    }

    private fun select(segment: Int, hit: SearchResultHit, index: Int) {
        val piece = hit.segments.getOrNull(segment) ?: Span(0, 0)
        val start = lineStart(index)
        view.ask(Sci.SCI_ENSUREVISIBLE, index.toLong())
        view.ask(Sci.SCI_SETSEL, start + piece.start, start + piece.end)
        view.ask(Sci.SCI_SCROLLRANGE, start + piece.start, start + piece.end)
        open(hit, minOf(segment, hit.ranges.size - 1))
    }

    private fun lineStart(index: Int) = view.ask(Sci.SCI_POSITIONFROMLINE, index.toLong())
    private val caretLine: Int get() = lineOf(view.ask(Sci.SCI_GETCURRENTPOS))
    private fun lineOf(position: Long) = view.ask(Sci.SCI_LINEFROMPOSITION, position).toInt()

    private fun blockOf(index: Int): Int? = when (val line = lines.getOrNull(index)) {
        is PaneLine.SearchHeader -> line.block
        is PaneLine.FileHeader -> line.block
        is PaneLine.Hit -> line.block
        else -> null
    }

    private val selectedLines: List<PaneLine>
        get() = (lineOf(view.selectionStart)..lineOf(view.selectionEnd)).mapNotNull(lines::getOrNull)

    fun removeCurrent() {
        val index = caretLine
        val line = lines.getOrNull(index)
        if (line == null || line == PaneLine.End) return
        model.remove(line)
        reload()
        view.ask(Sci.SCI_GOTOLINE, minOf(index, maxOf(lines.size - 1, 0)).toLong())
    }

    // endregion
    // region Menu

    fun foldAll() = view.ask(Sci.SCI_FOLDALL, Sci.SC_FOLDACTION_CONTRACT.toLong())
    fun unfoldAll() = view.ask(Sci.SCI_FOLDALL, Sci.SC_FOLDACTION_EXPAND.toLong())
    fun selectAll() = view.ask(Sci.SCI_SELECTALL)

    /** Copy Selected Line(s): the caret's line when nothing is selected. */
    fun copyLines() = clipboard.copy(model.copiedLines(selectedLines))

    fun copyPathnames() = clipboard.copy(model.documents(selectedLines).joinToString("\r\n") { it.first })

    fun openPathnames() = model.documents(selectedLines).forEach { openDocument(it.first, it.second) }

    // endregion
    // region Setup

    private fun create(): ScintillaView {
        val v = ScintillaView(bench.context)
        v.ask(Sci.SCI_SETCODEPAGE, Sci.SC_CP_UTF8.toLong())
        v.ask(Sci.SCI_SETEOLMODE, Sci.SC_EOL_CRLF.toLong())
        v.ask(Sci.SCI_SETUNDOCOLLECTION, 0)
        v.ask(Sci.SCI_SETTABWIDTH, 4)
        v.ask(Sci.SCI_USEPOPUP, Sci.SC_POPUP_NEVER.toLong())
        v.ask(Sci.SCI_SETMARGINWIDTHN, Margin.LINE_NUMBER.toLong(), 0)
        v.ask(Sci.SCI_SETMARGINWIDTHN, Margin.SYMBOL.toLong(), 0)
        v.ask(Sci.SCI_SETMARGINTYPEN, Margin.FOLD.toLong(), Sci.SC_MARGIN_SYMBOL.toLong())
        v.ask(Sci.SCI_SETMARGINMASKN, Margin.FOLD.toLong(), Sci.SC_MASK_FOLDERS)
        v.ask(Sci.SCI_SETMARGINWIDTHN, Margin.FOLD.toLong(), FOLD_WIDTH.toLong())
        v.ask(Sci.SCI_SETMARGINSENSITIVEN, Margin.FOLD.toLong(), 1)
        val automatic = Sci.SC_AUTOMATICFOLD_SHOW or Sci.SC_AUTOMATICFOLD_CLICK or Sci.SC_AUTOMATICFOLD_CHANGE
        v.ask(Sci.SCI_SETAUTOMATICFOLD, automatic.toLong())
        val markers = listOf(
            Sci.SC_MARKNUM_FOLDEROPEN to Sci.SC_MARK_BOXMINUS, Sci.SC_MARKNUM_FOLDER to Sci.SC_MARK_BOXPLUS,
            Sci.SC_MARKNUM_FOLDERSUB to Sci.SC_MARK_VLINE, Sci.SC_MARKNUM_FOLDERTAIL to Sci.SC_MARK_LCORNER,
            Sci.SC_MARKNUM_FOLDEREND to Sci.SC_MARK_BOXPLUSCONNECTED, Sci.SC_MARKNUM_FOLDEROPENMID to Sci.SC_MARK_BOXMINUSCONNECTED,
            Sci.SC_MARKNUM_FOLDERMIDTAIL to Sci.SC_MARK_TCORNER,
        )
        for ((number, symbol) in markers) v.ask(Sci.SCI_MARKERDEFINE, number.toLong(), symbol.toLong())
        applyTheme(v, bench.theme)
        v.onShortcut = ::handleKey
        watchTaps(v)
        created = v
        applyWrap()
        return v
    }

    fun applyTheme(theme: StyleTheme) {
        val v = created ?: return
        applyTheme(v, theme)
        restyle()
    }

    private fun applyTheme(v: ScintillaView, theme: StyleTheme) {
        fun set(message: Int, style: Int, value: Int) {
            v.ask(message, style.toLong(), value.toLong())
        }
        val base = theme.global("Default Style")
        v.send(Sci.SCI_STYLESETFONT, Sci.STYLE_DEFAULT.toLong(), base?.fontName ?: EditorFonts.MONOSPACE)
        base?.fontSize?.let { set(Sci.SCI_STYLESETSIZE, Sci.STYLE_DEFAULT, EditorStyler.viewSize(it)) }
        base?.foreground?.let { set(Sci.SCI_STYLESETFORE, Sci.STYLE_DEFAULT, it) }
        base?.background?.let { set(Sci.SCI_STYLESETBACK, Sci.STYLE_DEFAULT, it) }
        v.ask(Sci.SCI_STYLECLEARALL)
        for (entry in theme.lexerStyles["searchResult"].orEmpty()) {
            if (entry.styleID == CURRENT_LINE_STYLE) {
                entry.background?.let { v.ask(Sci.SCI_SETELEMENTCOLOUR, Sci.SC_ELEMENT_CARET_LINE_BACK.toLong(), it.toLong() or 0xFF000000L) }
                continue
            }
            entry.foreground?.let { set(Sci.SCI_STYLESETFORE, entry.styleID, it) }
            entry.background?.let { set(Sci.SCI_STYLESETBACK, entry.styleID, it) }
            set(Sci.SCI_STYLESETBOLD, entry.styleID, if (entry.isBold) 1 else 0)
        }
        set(Sci.SCI_STYLESETEOLFILLED, SEARCH_HEADER_STYLE, 1)
        set(Sci.SCI_STYLESETEOLFILLED, FILE_HEADER_STYLE, 1)
        v.ask(Sci.SCI_SETCARETLINEVISIBLE, 1)
        v.ask(Sci.SCI_SETCARETLINEVISIBLEALWAYS, 1)
    }

    private fun applyWrap() {
        val v = created ?: return
        v.ask(Sci.SCI_SETWRAPMODE, (if (wrapLongLines) Sci.SC_WRAP_WORD else Sci.SC_WRAP_NONE).toLong())
        v.ask(Sci.SCI_SETWRAPINDENTMODE, Sci.SC_WRAPINDENT_INDENT.toLong())
        v.ask(Sci.SCI_SETWRAPVISUALFLAGS, Sci.SC_WRAPVISUALFLAG_END.toLong())
    }

    /** A tap opens the hit or folds the header under it; the editor itself moves the caret there first. */
    @SuppressLint("ClickableViewAccessibility")
    private fun watchTaps(v: ScintillaView) {
        val gestures = GestureDetector(
            v.context,
            object : GestureDetector.SimpleOnGestureListener() {
                override fun onSingleTapUp(e: MotionEvent): Boolean {
                    // The fold margin folds by itself.
                    if (e.x < FOLD_WIDTH * v.resources.displayMetrics.density) return false
                    v.post {
                        if (v.isReleased || v.selectionStart != v.selectionEnd) return@post
                        val position = v.ask(Sci.SCI_GETCURRENTPOS)
                        activate(lineOf(position), position)
                    }
                    return false
                }
            },
        )
        v.setOnTouchListener { _, event ->
            gestures.onTouchEvent(event)
            false
        }
    }

    /** Return opens, Delete removes a line, Escape closes. */
    fun handleKey(event: KeyEvent): Boolean {
        if (event.action != KeyEvent.ACTION_DOWN || !event.hasNoModifiers()) return false
        when (event.keyCode) {
            KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                val position = view.ask(Sci.SCI_GETCURRENTPOS)
                activate(lineOf(position), position)
            }
            KeyEvent.KEYCODE_DEL, KeyEvent.KEYCODE_FORWARD_DEL -> removeCurrent()
            KeyEvent.KEYCODE_ESCAPE -> isShown = false
            else -> return false
        }
        return true
    }

    // endregion

    companion object {
        const val DEFAULT_STYLE = 0
        const val SEARCH_HEADER_STYLE = 1
        const val FILE_HEADER_STYLE = 2
        const val LINE_NUMBER_STYLE = 3
        const val HIT_STYLE = 4
        private const val CURRENT_LINE_STYLE = 6

        const val MINIMUM_HEIGHT = 96
        const val DEFAULT_HEIGHT = 200
        private const val FOLD_WIDTH = 14

        private const val WRAP_KEY = "SearchResultsWordWrap"
        private const val PURGE_KEY = "SearchResultsPurge"
        private const val HEIGHT_KEY = "SearchResultsHeight"
    }
}
