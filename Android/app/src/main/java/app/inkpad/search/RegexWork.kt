package app.inkpad.search

import app.inkpad.engine.ScintillaView
import app.inkpad.generated.Sci

/** A regular expression takes too long for the text; what was changed is taken back. */
class SearchGivenUpException : Exception()

/**
 * The time an operation of many regex searches has. The engine ends a single search that is too slow, but a thousand
 * that are nearly so freeze the app as well. Text got through and matches earn time, far more than they need (a replace
 * takes some 4 microseconds on a fast device): an ordinary one in a huge text goes on to its end.
 */
internal class RegexTime(private val clock: () -> Long = System::nanoTime) {
    private val start = clock()

    fun isOver(bytes: Long, matches: Int): Boolean = clock() - start > FREE + bytes * PER_BYTE + matches * PER_MATCH

    private companion object {
        /** In nanoseconds. */
        const val FREE = 5_000_000_000L
        const val PER_BYTE = 2_000L
        const val PER_MATCH = 100_000L
    }
}

/**
 * Runs [edit] as one undo step, taken back when the memory runs out. Within a macro's undo group the macro takes it back.
 */
internal inline fun <T> ScintillaView.undoStep(edit: () -> T): T {
    val undoable = ask(Sci.SCI_GETUNDOCURRENT)
    var hasFailed = false
    ask(Sci.SCI_BEGINUNDOACTION)
    try {
        return edit()
    } catch (e: OutOfMemoryError) {
        hasFailed = true
        throw e
    } finally {
        ask(Sci.SCI_ENDUNDOACTION)
        if (hasFailed && ask(Sci.SCI_GETUNDOSEQUENCE) == 0L && ask(Sci.SCI_GETUNDOCURRENT) != undoable) ask(Sci.SCI_UNDO)
    }
}

/**
 * Runs [edit], which changes only [range], as one undo step. When it answers false, the text and the selection are as
 * before; only what [canFail] is prepared for that inside a macro's step.
 */
internal fun ScintillaView.attempt(range: Span, canFail: Boolean = true, edit: () -> Boolean): Boolean {
    // Within a macro's undo group, Undo would take back the steps before this one as well.
    val before = if (canFail && ask(Sci.SCI_GETUNDOSEQUENCE) != 0L) utf8(range.start, range.end) else null
    val (anchor, caret) = ask(Sci.SCI_GETANCHOR) to ask(Sci.SCI_GETCURRENTPOS)
    val size = length
    val undoable = ask(Sci.SCI_GETUNDOCURRENT)
    // Empty matches replaced by nothing are no change: Undo would take back what the user did before.
    fun isChanged() = ask(Sci.SCI_GETUNDOCURRENT) != undoable
    undoStep {
        if (edit()) return true
        if (before != null && isChanged()) {
            ask(Sci.SCI_SETTARGETRANGE, range.start, range.end + length - size)
            replaceTarget(before)
        }
    }
    if (before == null && isChanged()) ask(Sci.SCI_UNDO)
    ask(Sci.SCI_SETSEL, anchor, caret)
    return false
}
