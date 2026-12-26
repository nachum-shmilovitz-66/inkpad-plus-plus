package app.inkpad.engine

import android.os.Bundle
import android.view.KeyEvent
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.CompletionInfo
import android.view.inputmethod.CorrectionInfo
import android.view.inputmethod.ExtractedText
import android.view.inputmethod.ExtractedTextRequest

/**
 * The soft keyboard's and input methods' way into the editor. The document is the only copy of the
 * text: what is being composed is tentative text in it, and positions are converted between the
 * keyboard's UTF-16 units and Scintilla's bytes ([ScintillaView.units], [ScintillaView.position]).
 */
internal class EditorInputConnection(private val editor: ScintillaView) : BaseInputConnection(editor, true) {
    private var batches = 0

    override fun beginBatchEdit(): Boolean {
        batches++
        return true
    }

    override fun endBatchEdit(): Boolean {
        if (batches > 0 && --batches == 0) editor.reportSelection()
        return batches > 0
    }

    private inline fun edit(change: () -> Unit): Boolean {
        if (editor.isReleased || !editor.takesInput) return false
        change()
        if (batches == 0) editor.reportSelection()
        return true
    }

    /** True while a batch is open: the keyboard hears of the selection once, at its end. */
    val isBatching: Boolean get() = batches > 0

    override fun getTextBeforeCursor(length: Int, flags: Int): CharSequence {
        if (editor.isReleased) return ""
        val start = editor.selectionStart
        return editor.text(editor.movedBy(start, -length.coerceIn(0, MAXIMUM_CONTEXT)), start)
    }

    override fun getTextAfterCursor(length: Int, flags: Int): CharSequence {
        if (editor.isReleased) return ""
        val end = editor.selectionEnd
        return editor.text(end, editor.movedBy(end, length.coerceIn(0, MAXIMUM_CONTEXT)))
    }

    override fun getSelectedText(flags: Int): CharSequence? {
        if (editor.isReleased || editor.selectionStart == editor.selectionEnd) return null
        // A keyboard asks for this on every tap; a huge selection is not worth copying to it.
        if (editor.selectionEnd - editor.selectionStart > MAXIMUM_CONTEXT) return null
        return editor.text(editor.selectionStart, editor.selectionEnd)
    }

    override fun getCursorCapsMode(reqModes: Int): Int = 0

    override fun getExtractedText(request: ExtractedTextRequest?, flags: Int): ExtractedText? {
        if (editor.isReleased) return null
        // The lines around the selection, not the document: it can be hundreds of megabytes.
        val start = editor.movedBy(editor.selectionStart, -EXTRACT_MARGIN)
        val end = editor.movedBy(editor.selectionEnd.coerceAtMost(editor.selectionStart + MAXIMUM_CONTEXT), EXTRACT_MARGIN)
        val offset = editor.units(start)
        return ExtractedText().apply {
            text = editor.text(start, end)
            startOffset = offset
            partialStartOffset = -1
            selectionStart = editor.units(editor.selectionStart) - offset
            selectionEnd = editor.units(editor.selectionEnd) - offset
        }
    }

    override fun setComposingText(text: CharSequence, newCursorPosition: Int): Boolean = edit { editor.compose(text.toString()) }

    override fun commitText(text: CharSequence, newCursorPosition: Int): Boolean = edit { editor.commit(text.toString()) }

    override fun finishComposingText(): Boolean = edit { editor.finishComposing() }

    override fun setComposingRegion(start: Int, end: Int): Boolean =
        edit { editor.markForReplacement(editor.position(start), editor.position(end)) }

    override fun setSelection(start: Int, end: Int): Boolean =
        edit {
            editor.finishComposing()
            editor.select(editor.position(start), editor.position(end))
        }

    override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean =
        edit { editor.deleteAround(beforeLength.coerceAtLeast(0), afterLength.coerceAtLeast(0)) }

    override fun deleteSurroundingTextInCodePoints(beforeLength: Int, afterLength: Int): Boolean =
        edit { editor.deleteAroundInCharacters(beforeLength.coerceAtLeast(0), afterLength.coerceAtLeast(0)) }

    override fun sendKeyEvent(event: KeyEvent): Boolean =
        edit { if (event.action == KeyEvent.ACTION_DOWN) editor.onKeyDown(event.keyCode, event) }

    override fun performEditorAction(actionCode: Int): Boolean = edit { editor.commit("\n") }

    override fun performContextMenuAction(id: Int): Boolean = edit { editor.performCommand(id) }

    override fun commitCompletion(text: CompletionInfo?): Boolean = false
    override fun commitCorrection(correctionInfo: CorrectionInfo?): Boolean = false
    override fun performPrivateCommand(action: String?, data: Bundle?): Boolean = false

    private companion object {
        const val MAXIMUM_CONTEXT = 100_000
        const val EXTRACT_MARGIN = 2_000
    }
}
