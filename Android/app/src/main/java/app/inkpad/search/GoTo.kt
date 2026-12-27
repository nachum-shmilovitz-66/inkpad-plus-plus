package app.inkpad.search

import app.inkpad.engine.ScintillaView
import app.inkpad.generated.Sci

/** upstream's Go To dialog (GoToLineDlg): to a line (1-based) or a byte offset (0-based), unfolding the target. */
object GoTo {
    enum class Mode { LINE, OFFSET }

    /** "You are here:": the caret's line (1-based) or byte position. */
    fun current(editor: ScintillaView, mode: Mode): Long {
        val position = editor.ask(Sci.SCI_GETCURRENTPOS)
        return if (mode == Mode.LINE) editor.ask(Sci.SCI_LINEFROMPOSITION, position) + 1 else position
    }

    /** "You can't go further than:": the line count, or the last byte offset. */
    fun maximum(editor: ScintillaView, mode: Mode): Long =
        if (mode == Mode.LINE) editor.ask(Sci.SCI_GETLINECOUNT) else maxOf(editor.length - 1, 0)

    /** The number typed: null when empty; other text reads as upstream's strtoll does, the leading digits, else 0. */
    fun parse(text: String): Long? {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return null
        return trimmed.takeWhile { it in '0'..'9' }.toLongOrNull() ?: 0
    }

    /**
     * Line: the caret goes to column 0 of that line. Offset: to that byte, moved out of a multi-byte
     * character or a CR LF pair; past the end means the end.
     */
    fun go(editor: ScintillaView, mode: Mode, value: Long) {
        if (mode == Mode.LINE) {
            val line = maxOf(value - 1, 0)
            editor.ask(Sci.SCI_ENSUREVISIBLE, line)
            editor.ask(Sci.SCI_GOTOLINE, line)
        } else {
            val position = if (value > 0) editor.ask(Sci.SCI_POSITIONAFTER, editor.ask(Sci.SCI_POSITIONBEFORE, value)) else 0
            editor.ask(Sci.SCI_ENSUREVISIBLE, editor.ask(Sci.SCI_LINEFROMPOSITION, position))
            editor.ask(Sci.SCI_GOTOPOS, position)
        }
    }
}
