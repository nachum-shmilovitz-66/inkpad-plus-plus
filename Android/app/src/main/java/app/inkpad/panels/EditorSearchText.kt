package app.inkpad.panels

import app.inkpad.engine.ScintillaView
import app.inkpad.generated.Sci

/** BoostRegexSearch.h: the dot matches line ends too. */
private const val SCFIND_REGEXP_DOTMATCHESNL = 0x10000000

/** SCI_SEARCHINTARGET's answer to a search that took too long or too much memory (scripts/deps/RegexDeadline.h). */
private const val GAVE_UP = -3

/** An editor's document, searched with upstream's Boost engine; the editor's own target and flags stay. */
class EditorSearchText(private val view: ScintillaView) : SearchText {
    override val length: Int get() = view.length.toInt()

    override fun search(pattern: String, from: Int, to: Int): Span? {
        val start = view.send(Sci.SCI_GETTARGETSTART)
        val end = view.send(Sci.SCI_GETTARGETEND)
        val flags = view.send(Sci.SCI_GETSEARCHFLAGS)
        view.send(Sci.SCI_SETSEARCHFLAGS, (Sci.SCFIND_REGEXP or Sci.SCFIND_POSIX or SCFIND_REGEXP_DOTMATCHESNL).toLong())
        view.send(Sci.SCI_SETTARGETRANGE, from.toLong(), to.toLong())
        val found = view.searchInTarget(pattern.toByteArray()).toInt()
        val foundEnd = view.send(Sci.SCI_GETTARGETEND).toInt()
        view.send(Sci.SCI_SETTARGETRANGE, start, end)
        view.send(Sci.SCI_SETSEARCHFLAGS, flags)
        if (found == GAVE_UP) throw SearchGaveUpException()
        return if (found >= 0) Span(found, foundEnd) else null
    }

    override fun text(from: Int, to: Int): String = view.text(from.toLong(), to.toLong())
}
