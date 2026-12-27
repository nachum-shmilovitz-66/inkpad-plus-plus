package app.inkpad.panels

import android.content.Context
import android.view.View
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.inkpad.core.StyleTheme
import app.inkpad.engine.MarkIndicator
import app.inkpad.engine.ScintillaView
import app.inkpad.generated.Sci

/**
 * upstream's Document Map: the document in a second, tiny editor that shares its text, with the
 * editor's visible part marked as a band. A tap or a drag on it scrolls the editor there.
 *
 * The map's styles are copied from the editor's: the lexer, the tabs and the text belong to the
 * shared document, which the map never changes.
 */
class DocumentMap(context: Context) {
    /** The band over the map, in the map's units (dp). */
    data class Band(val top: Float, val height: Float)

    val view = ScintillaView(context)

    /** The editor whose document is shown. */
    var editor: ScintillaView? = null
        private set
    private var attached = 0L

    var band: Band? by mutableStateOf(null)
        private set

    private val resized = View.OnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
        if (right - left != oldRight - oldLeft || bottom - top != oldBottom - oldTop) sync()
    }

    init {
        // Looked at and tapped through the band over it, never typed in: no focus, no keyboard, no handles.
        view.isFocusable = false
        view.isFocusableInTouchMode = false
        view.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        view.addOnLayoutChangeListener(resized)
    }

    /** Shows [next]'s document, painted like it; null lets the document go. */
    fun attach(next: ScintillaView?, theme: StyleTheme) {
        if (view.isReleased) return
        if (editor !== next) {
            editor?.removeOnLayoutChangeListener(resized)
            next?.addOnLayoutChangeListener(resized)
            editor = next
        }
        if (next == null || next.isReleased) {
            detach()
            return
        }
        val document = next.send(Sci.SCI_GETDOCPOINTER)
        if (document != attached) {
            view.send(Sci.SCI_SETDOCPOINTER, 0L, document)
            attached = document
        }
        copyLook(next, theme)
        sync()
    }

    private fun detach() {
        band = null
        if (attached == 0L) return
        view.send(Sci.SCI_SETDOCPOINTER, 0L, 0L)   // a fresh empty document: the shared one keeps no extra reference
        attached = 0L
    }

    private fun copyLook(from: ScintillaView, theme: StyleTheme) {
        fun copy(style: Int) {
            view.send(Sci.SCI_STYLESETFONT, style.toLong(), from.bytes(Sci.SCI_STYLEGETFONT, style.toLong()))
            for ((get, set) in styleProperties) view.send(set, style.toLong(), from.send(get, style.toLong()))
        }
        copy(Sci.STYLE_DEFAULT)
        view.send(Sci.SCI_STYLECLEARALL)
        for (style in 0..Sci.STYLE_MAX) if (style != Sci.STYLE_DEFAULT) copy(style)
        for (entry in MarkIndicator.themeEntries) {
            val indicator = entry.indicator.toLong()
            view.send(Sci.SCI_INDICSETSTYLE, indicator, from.send(Sci.SCI_INDICGETSTYLE, indicator))
            view.send(Sci.SCI_INDICSETFORE, indicator, from.send(Sci.SCI_INDICGETFORE, indicator))
            view.send(Sci.SCI_INDICSETALPHA, indicator, from.send(Sci.SCI_INDICGETALPHA, indicator))
            view.send(Sci.SCI_INDICSETUNDER, indicator, from.send(Sci.SCI_INDICGETUNDER, indicator))
        }
        view.send(Sci.SCI_SETZOOM, ZOOM)
        for (margin in 0 until MARGINS) view.send(Sci.SCI_SETMARGINWIDTHN, margin, 0)
        // A marker without a margin would paint its whole line: only bookmarked lines stand out.
        for (marker in 0 until MARKERS) view.send(Sci.SCI_MARKERDEFINE, marker, Sci.SC_MARK_EMPTY)
        view.send(Sci.SCI_MARKERDEFINE, MarkIndicator.BOOKMARK, Sci.SC_MARK_BACKGROUND)
        theme.global("Bookmark margin")?.foreground?.let { view.send(Sci.SCI_MARKERSETBACK, MarkIndicator.BOOKMARK, it) }
        view.send(Sci.SCI_SETCARETSTYLE, Sci.CARETSTYLE_INVISIBLE, 0)
        view.send(Sci.SCI_SETCARETLINEVISIBLE, 0, 0)
        view.send(Sci.SCI_SETHSCROLLBAR, 0, 0)
        view.send(Sci.SCI_SETVSCROLLBAR, 0, 0)
        view.send(Sci.SCI_SETENDATLASTLINE, from.send(Sci.SCI_GETENDATLASTLINE, 0, 0), 0)
    }

    /** upstream's scrollMap: the map scrolls to show the editor's visible text, and the band marks it. */
    fun sync() {
        val editor = editor?.takeUnless { it.isReleased } ?: return
        if (view.isReleased || attached == 0L) return
        val wrap = editor.send(Sci.SCI_GETWRAPMODE, 0, 0)
        if (view.send(Sci.SCI_GETWRAPMODE, 0, 0) != wrap) view.send(Sci.SCI_SETWRAPMODE, wrap, 0)
        val density = editor.resources.displayMetrics.density
        val width = (editor.width / density).toLong()
        val height = (editor.height / density).toLong()
        val higher = editor.send(Sci.SCI_POSITIONFROMPOINT, 0L, 0L)
        val lower = editor.send(Sci.SCI_POSITIONFROMPOINT, width, height)
        view.send(Sci.SCI_GOTOPOS, higher)
        view.send(Sci.SCI_GOTOPOS, lower)
        val lineHeight = view.send(Sci.SCI_TEXTHEIGHT, 0, 0)
        val top = view.send(Sci.SCI_POINTYFROMPOSITION, 0L, higher).toFloat()
        val bottom = if (wrap == Sci.SC_WRAP_NONE) {
            // Not wrapped: the editor's height, in map lines.
            top + lineHeight * height.toFloat() / editor.send(Sci.SCI_TEXTHEIGHT, 0, 0).coerceAtLeast(1)
        } else {
            view.send(Sci.SCI_POINTYFROMPOSITION, 0L, lower).toFloat() + lineHeight
        }
        band = Band(top, (bottom - top).coerceAtLeast(2f))
    }

    /** A tap or drag at [y] (dp) puts that map line in the middle of the editor. */
    fun moveEditor(y: Float) {
        val editor = editor?.takeUnless { it.isReleased } ?: return
        if (view.isReleased) return
        val position = view.send(Sci.SCI_POSITIONFROMPOINT, 0L, y.toLong())
        val line = view.send(Sci.SCI_VISIBLEFROMDOCLINE, view.send(Sci.SCI_LINEFROMPOSITION, position))
        editor.send(Sci.SCI_SETFIRSTVISIBLELINE, (line - editor.send(Sci.SCI_LINESONSCREEN) / 2).coerceAtLeast(0))
        sync()
    }

    /** The mouse wheel over the map scrolls the editor. */
    fun scrollEditor(down: Boolean) {
        editor?.send(Sci.SCI_LINESCROLL, 0, if (down) 3 else -3)
        sync()
    }

    fun release() {
        editor?.removeOnLayoutChangeListener(resized)
        editor = null
        band = null
        view.removeOnLayoutChangeListener(resized)
        view.release()   // drops its reference to the shared document
    }

    private companion object {
        const val ZOOM = -10   // upstream's map zoom
        const val MARGINS = 5
        const val MARKERS = 32

        val styleProperties = listOf(
            Sci.SCI_STYLEGETFORE to Sci.SCI_STYLESETFORE,
            Sci.SCI_STYLEGETBACK to Sci.SCI_STYLESETBACK,
            Sci.SCI_STYLEGETSIZEFRACTIONAL to Sci.SCI_STYLESETSIZEFRACTIONAL,
            Sci.SCI_STYLEGETWEIGHT to Sci.SCI_STYLESETWEIGHT,
            Sci.SCI_STYLEGETITALIC to Sci.SCI_STYLESETITALIC,
            Sci.SCI_STYLEGETUNDERLINE to Sci.SCI_STYLESETUNDERLINE,
            Sci.SCI_STYLEGETEOLFILLED to Sci.SCI_STYLESETEOLFILLED,
            Sci.SCI_STYLEGETVISIBLE to Sci.SCI_STYLESETVISIBLE,
        )
    }
}
