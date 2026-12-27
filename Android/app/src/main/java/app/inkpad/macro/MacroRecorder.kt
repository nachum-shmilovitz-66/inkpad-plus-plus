package app.inkpad.macro

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.inkpad.generated.Sci
import kotlinx.serialization.json.JsonObject

/** The editor a macro plays into. */
interface MacroTarget {
    fun send(message: Int, wParam: Long, lParam: Long)
    fun send(message: Int, wParam: Long, bytes: ByteArray)
}

/**
 * upstream's macro machinery: recording from every editor's SCN_MACRORECORD and from menu commands, and playback.
 */
class MacroRecorder {
    var isRecording by mutableStateOf(false)
        private set
    var steps by mutableStateOf(listOf<MacroStep>())
        private set

    /** The current recording has been saved (Save is then disabled, as in upstream). */
    var recordingSaved by mutableStateOf(false)
        private set

    private val recording = ArrayList<MacroStep>()

    /** While a recordable menu command runs, the Scintilla messages it sends are not recorded too. */
    private var suppressed = 0

    fun start() {
        recording.clear()
        steps = emptyList()
        suppressed = 0
        isRecording = true
        recordingSaved = false
    }

    fun stop() {
        isRecording = false
        recordingSaved = false
        steps = recording.toList()
    }

    fun markSaved() {
        recordingSaved = true
    }

    private fun add(step: MacroStep) {
        recording += step
    }

    fun commandWillRun(action: String) {
        if (isRecording && action in recordableActions) suppressed++
    }

    fun commandDidRun(action: String, tag: Int) {
        if (!isRecording || action !in recordableActions) return
        suppressed = maxOf(suppressed - 1, 0)
        add(MacroStep.command(action, tag))
    }

    /** SCN_MACRORECORD: a string message keeps a copy of its text; a typed line break becomes SCI_NEWLINE (CR LF once). */
    fun scintillaMessage(message: Int, wParam: Long, lParam: Long, text: ByteArray?, eolMode: Int) {
        if (!isRecording || suppressed > 0) return
        // Only the app sends these, when it loads a file: no key or menu does.
        if (message == Sci.SCI_APPENDTEXT || message == Sci.SCI_CLEARALL) return
        if (message !in stringMessages || text == null) {
            add(MacroStep.scintilla(message, wParam, lParam))
            return
        }
        val string = String(text, Charsets.UTF_8)
        if (message == Sci.SCI_REPLACESEL && (string == "\n" || string == "\r")) {
            if (eolMode == Sci.SC_EOL_CRLF && string == "\n" && recording.lastOrNull() == MacroStep.scintilla(Sci.SCI_NEWLINE)) return
            add(MacroStep.scintilla(Sci.SCI_NEWLINE))
            return
        }
        add(MacroStep.text(message, string, wParam))
    }

    /** A Find / Replace operation from the dialog, which [run] performs: the messages it sends are not recorded too. */
    fun record(search: JsonObject, run: () -> Unit = {}) {
        if (isRecording) add(MacroStep(StepKind.SEARCH, search = search))
        suppressed++
        try {
            run()
        } finally {
            suppressed = maxOf(suppressed - 1, 0)
        }
    }

    /**
     * Plays every step into [target], asked again before each one (a step may switch tabs). [command] and [search] run
     * a recorded menu command or search to its end. False when one of them was cancelled or failed, or there is no
     * editor: the steps after it would work on something they are not meant for.
     */
    suspend fun play(
        steps: List<MacroStep>, target: suspend () -> MacroTarget?,
        command: suspend (String, Int) -> Boolean, search: suspend (JsonObject) -> Boolean,
    ): Boolean {
        for (step in steps) {
            val editor = target() ?: return false
            when (step.kind) {
                StepKind.SCINTILLA -> if (step.message in playableMessages) editor.send(step.message, step.wParam, step.lParam)
                StepKind.SCINTILLA_STRING -> {
                    val string = step.string
                    if (step.message !in playableStringMessages || string == null) continue
                    val bytes = string.toByteArray()
                    val counted = step.message == Sci.SCI_ADDTEXT || step.message == Sci.SCI_APPENDTEXT
                    editor.send(step.message, if (counted) bytes.size.toLong() else step.wParam, bytes)
                }
                // Only what can be recorded is played: a hand-edited macros.json cannot run any other command.
                StepKind.MENU_COMMAND -> {
                    val action = step.action?.takeIf { it in recordableActions } ?: continue
                    if (!command(action, step.tag)) return false
                }
                StepKind.SEARCH -> if (step.search != null && !search(step.search)) return false
            }
        }
        return true
    }

    companion object {
        private val stringMessages = setOf(
            Sci.SCI_SETTEXT, Sci.SCI_REPLACESEL, Sci.SCI_REPLACETARGET, Sci.SCI_REPLACETARGETRE, Sci.SCI_SEARCHINTARGET,
            Sci.SCI_ADDTEXT, Sci.SCI_INSERTTEXT, Sci.SCI_APPENDTEXT, Sci.SCI_SEARCHNEXT, Sci.SCI_SEARCHPREV,
        )

        /** Menu commands upstream records (NppCommands.cpp's list), by their Mac actions. */
        val recordableActions = setOf(
            "lineOperation:", "blankOperation:", "convertCase:", "commentCommand:", "changeIndent:", "copyPathToClipboard:",
            "readOnlyCommand:", "beginEndSelect:", "beginEndSelectColumn:", "toggleBookmark:", "nextBookmark:", "previousBookmark:",
            "clearAllBookmarks:", "cutBookmarkedLines:", "copyBookmarkedLines:", "pasteToBookmarkedLines:", "removeBookmarkedLines:",
            "removeUnbookmarkedLines:", "inverseBookmarks:", "styleAllOccurrences:", "styleOneToken:", "clearStyle:", "jumpUp:",
            "jumpDown:", "copyStyledText:", "findNextMatch:", "findPreviousMatch:", "selectAndFindNext:", "selectAndFindPrevious:",
            "saveDocument:", "newDocument:", "closeTab:", "undo:", "redo:", "cut:", "copy:", "paste:", "selectAll:", "clear:",
            "selectNextTab:", "selectPreviousTab:", "toggleWordWrap:",
        )

        private val playableStringMessages = setOf(
            Sci.SCI_REPLACESEL, Sci.SCI_ADDTEXT, Sci.SCI_INSERTTEXT, Sci.SCI_APPENDTEXT, Sci.SCI_SEARCHNEXT, Sci.SCI_SEARCHPREV,
        )

        /** Scintilla messages that play back (upstream's isMacroable); others are skipped. */
        private val playableMessages = with(Sci) {
            setOf(
                SCI_GOTOLINE, SCI_GOTOPOS, SCI_SETSELECTIONMODE, SCI_CUT, SCI_COPY, SCI_PASTE, SCI_CLEAR, SCI_CLEARALL, SCI_SELECTALL,
                SCI_SEARCHANCHOR, SCI_LINEDOWN, SCI_LINEDOWNEXTEND, SCI_PARADOWN, SCI_PARADOWNEXTEND, SCI_LINEUP, SCI_LINEUPEXTEND,
                SCI_PARAUP, SCI_PARAUPEXTEND, SCI_CHARLEFT, SCI_CHARLEFTEXTEND, SCI_CHARRIGHT, SCI_CHARRIGHTEXTEND, SCI_WORDLEFT,
                SCI_WORDLEFTEXTEND, SCI_WORDRIGHT, SCI_WORDRIGHTEXTEND, SCI_WORDPARTLEFT, SCI_WORDPARTLEFTEXTEND, SCI_WORDPARTRIGHT,
                SCI_WORDPARTRIGHTEXTEND, SCI_WORDLEFTEND, SCI_WORDLEFTENDEXTEND, SCI_WORDRIGHTEND, SCI_WORDRIGHTENDEXTEND, SCI_HOME,
                SCI_HOMEEXTEND, SCI_LINEEND, SCI_LINEENDEXTEND, SCI_HOMEWRAP, SCI_HOMEWRAPEXTEND, SCI_LINEENDWRAP,
                SCI_LINEENDWRAPEXTEND, SCI_DOCUMENTSTART, SCI_DOCUMENTSTARTEXTEND, SCI_DOCUMENTEND, SCI_DOCUMENTENDEXTEND,
                SCI_STUTTEREDPAGEUP, SCI_STUTTEREDPAGEUPEXTEND, SCI_STUTTEREDPAGEDOWN, SCI_STUTTEREDPAGEDOWNEXTEND, SCI_PAGEUP,
                SCI_PAGEUPEXTEND, SCI_PAGEDOWN, SCI_PAGEDOWNEXTEND, SCI_EDITTOGGLEOVERTYPE, SCI_CANCEL, SCI_DELETEBACK, SCI_TAB,
                SCI_BACKTAB, SCI_FORMFEED, SCI_VCHOME, SCI_VCHOMEEXTEND, SCI_VCHOMEWRAP, SCI_VCHOMEWRAPEXTEND, SCI_DELWORDLEFT,
                SCI_DELWORDRIGHT, SCI_DELWORDRIGHTEND, SCI_DELLINELEFT, SCI_DELLINERIGHT, SCI_LINECOPY, SCI_LINECUT,
                SCI_LINEDELETE, SCI_LINETRANSPOSE, SCI_LINEDUPLICATE, SCI_LOWERCASE, SCI_UPPERCASE, SCI_LINESCROLLDOWN,
                SCI_LINESCROLLUP, SCI_DELETEBACKNOTLINE, SCI_HOMEDISPLAY, SCI_HOMEDISPLAYEXTEND, SCI_LINEENDDISPLAY,
                SCI_LINEENDDISPLAYEXTEND, SCI_LINEDOWNRECTEXTEND, SCI_LINEUPRECTEXTEND, SCI_CHARLEFTRECTEXTEND,
                SCI_CHARRIGHTRECTEXTEND, SCI_HOMERECTEXTEND, SCI_VCHOMERECTEXTEND, SCI_LINEENDRECTEXTEND, SCI_PAGEUPRECTEXTEND,
                SCI_PAGEDOWNRECTEXTEND, SCI_SELECTIONDUPLICATE, SCI_COPYALLOWLINE, SCI_VERTICALCENTRECARET, SCI_MOVESELECTEDLINESUP,
                SCI_MOVESELECTEDLINESDOWN, SCI_SCROLLTOSTART, SCI_SCROLLTOEND, SCI_SETVIRTUALSPACEOPTIONS, SCI_NEWLINE,
            )
        }

        /**
         * upstream's "Run until the end of file": plays again while the caret keeps moving the same way through the
         * lines and the end has not been reached (line based, as upstream does it). False when [play] was stopped.
         */
        suspend fun runUntilEndOfFile(lineCount: () -> Long, caretLine: () -> Long, play: suspend () -> Boolean, limit: Int = 100_000): Boolean {
            var lastLine = lineCount() - 1
            var currentLine = caretLine()
            var counter = 0
            var movedUp = false
            var deltaLast = 0L
            var deltaCurrent = 0L
            while (counter < limit) {
                if (!play()) return false
                counter++
                if (counter > 2 && movedUp != (deltaCurrent < 0) && deltaLast >= 0) break
                movedUp = deltaCurrent < 0
                deltaLast = lineCount() - 1 - lastLine
                deltaCurrent = caretLine() - currentLine
                if (deltaCurrent == 0L && deltaLast >= 0) break
                if (deltaLast < deltaCurrent) lastLine += deltaLast
                currentLine += deltaCurrent
                if (currentLine > lastLine || currentLine < 0 || (deltaCurrent == 0L && currentLine == 0L && (deltaLast >= 0 || movedUp))) break
            }
            return true
        }
    }
}
