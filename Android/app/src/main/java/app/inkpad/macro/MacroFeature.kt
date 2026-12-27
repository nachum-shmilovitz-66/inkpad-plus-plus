package app.inkpad.macro

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.inkpad.R
import app.inkpad.app.OpenDocument
import app.inkpad.app.Workbench
import app.inkpad.commands.CommandRegistry
import app.inkpad.commands.Shortcut
import app.inkpad.commands.ShortcutDialog
import app.inkpad.commands.ShortcutMapperModel
import app.inkpad.commands.ShortcutRow
import app.inkpad.commands.ShortcutStore
import app.inkpad.engine.EditorNotification
import app.inkpad.engine.ScintillaView
import app.inkpad.generated.Sci
import java.io.File
import kotlinx.serialization.json.JsonObject

/** The Macro menu: recording, playback and the saved macros. */
class MacroFeature(private val bench: Workbench, private val shortcuts: ShortcutStore, private val playSearch: (JsonObject) -> Unit) {
    val recorder = MacroRecorder()
    val store = MacroStore(File(bench.folder, "macros.json"), defaults())

    var isSaveShown by mutableStateOf(false)
        private set
    var isRunShown by mutableStateOf(false)
        private set
    private var toldAside = false

    val hasRecording: Boolean get() = !recorder.isRecording && recorder.steps.isNotEmpty()

    private fun defaults() = listOf(
        Macro(
            bench.context.getString(R.string.edit_macro_trim_save),
            listOf(MacroStep.command("blankOperation:", 1), MacroStep.command("saveDocument:")),
            "s", Shortcut.COMMAND or Shortcut.OPTION or Shortcut.SHIFT,
        ),
    )

    fun register(c: CommandRegistry, showMacroShortcuts: () -> Unit) {
        val macro = R.string.edit_macro_menu
        // One key starts and stops, as in upstream.
        c.register("startRecording:", R.string.edit_macro_start, macro, Shortcut.ctrl("r", shift = true)) {
            if (recorder.isRecording) stopRecording() else startRecording()
        }
        c.register("stopRecording:", R.string.edit_macro_stop, macro) { stopRecording() }
        c.register("playbackMacro:", R.string.edit_macro_playback, macro, Shortcut.ctrl("p", shift = true)) { play(recorder.steps, 1) }
        c.register("saveCurrentMacro:", R.string.edit_macro_save, macro) { if (hasRecording) isSaveShown = true else bench.beep() }
        c.register("showRunMacroDialog:", R.string.edit_macro_run_many, macro) {
            if (hasRecording || store.macros.isNotEmpty()) isRunShown = true else bench.beep()
        }
        c.register("showShortcutMapperMacros:", R.string.edit_macro_modify, macro, run = showMacroShortcuts)
    }

    private val editors: List<ScintillaView> get() = bench.allDocuments.map { it.view }

    fun startRecording() {
        if (recorder.isRecording) return
        editors.forEach { it.finishComposing() }
        recorder.start()
        editors.forEach { it.send(Sci.SCI_STARTRECORD) }
        bench.showStatus(bench.context.getString(R.string.edit_macro_recording))
    }

    fun stopRecording() {
        if (!recorder.isRecording) return
        // What the keyboard is still composing belongs to the macro.
        bench.active.view.finishComposing()
        editors.forEach { it.send(Sci.SCI_STOPRECORD) }
        recorder.stop()
        bench.showStatus(bench.context.getString(R.string.edit_macro_stopped))
    }

    fun commandWillRun(action: String) {
        // Text being composed is typed before the command, so it is recorded before it.
        if (recorder.isRecording && action in MacroRecorder.recordableActions) bench.active.view.finishComposing()
        recorder.commandWillRun(action)
    }

    fun onActiveDocument() {
        // A tab opened while recording records too.
        if (recorder.isRecording) editors.forEach { it.send(Sci.SCI_STARTRECORD) }
        warnIfSetAside()
    }

    fun onNotification(document: OpenDocument, n: EditorNotification) {
        if (n.code != Sci.SCN_MACRORECORD || !document.view.takesInput) return
        recorder.scintillaMessage(n.message, n.wParam, n.lParam, n.text, document.view.send(Sci.SCI_GETEOLMODE).toInt())
    }

    private class Editor(val view: ScintillaView) : MacroTarget {
        override fun send(message: Int, wParam: Long, lParam: Long) {
            view.send(message, wParam, lParam)
        }

        override fun send(message: Int, wParam: Long, bytes: ByteArray) {
            view.send(message, wParam, bytes)
        }
    }

    /**
     * Plays [steps] [times] times (null: until the end of the file); each document touched is one undo step for the
     * whole run, as in upstream.
     */
    fun play(steps: List<MacroStep>, times: Int?) {
        if (recorder.isRecording || steps.isEmpty()) {
            bench.beep()
            return
        }
        val touched = LinkedHashSet<ScintillaView>()
        fun active(): ScintillaView = bench.active.view
        fun target(): MacroTarget? {
            val view = active()
            if (view.isReleased || !view.takesInput) return null
            if (touched.add(view)) view.send(Sci.SCI_BEGINUNDOACTION)
            return Editor(view)
        }
        active().finishComposing()
        val once = { recorder.play(steps, ::target, bench.commands::play, playSearch) }
        try {
            if (times != null) {
                repeat(maxOf(times, 1)) { once() }
            } else {
                MacroRecorder.runUntilEndOfFile(
                    lineCount = { active().send(Sci.SCI_GETLINECOUNT) },
                    caretLine = { active().send(Sci.SCI_LINEFROMPOSITION, active().send(Sci.SCI_GETCURRENTPOS)) },
                    play = once,
                )
            }
        } finally {
            touched.forEach { it.send(Sci.SCI_ENDUNDOACTION) }
            active().reportSelection()
        }
    }

    fun runSaved(index: Int) {
        store.macros.getOrNull(index)?.let { play(it.steps, 1) }
    }

    private fun warnIfSetAside() {
        val name = store.setAside ?: return
        if (toldAside) return
        toldAside = true
        bench.showMessage(bench.context.getString(R.string.edit_macro_title), bench.context.getString(R.string.edit_macro_unreadable, name))
    }

    private fun save(name: String, shortcut: Shortcut?) {
        val steps = recorder.steps
        if (steps.isEmpty()) return
        if (store.add(Macro(name, steps, shortcut?.key.orEmpty(), shortcut?.modifiers ?: 0))) {
            recorder.markSaved()
        } else {
            bench.showMessage(bench.context.getString(R.string.edit_macro_title), bench.context.getString(R.string.edit_macro_not_saved))
        }
    }

    /** Closes the open dialog; false when none was. */
    fun closeDialog(): Boolean {
        val open = isSaveShown || isRunShown
        isSaveShown = false
        isRunShown = false
        return open
    }

    @Composable
    fun Dialogs() {
        if (isSaveShown) {
            ShortcutDialog(
                title = bench.context.getString(R.string.edit_macro_save_title), name = "", nameEditable = true, shortcut = null,
                conflict = { keys ->
                    val row = ShortcutRow("", "", null, store.macros.size, keys)
                    ShortcutMapperModel.conflict(keys, row, bench.commands.all, shortcuts.overrides, store.macros)
                },
                onDismiss = { isSaveShown = false },
            ) { name, shortcut ->
                isSaveShown = false
                save(name, shortcut)
            }
        }
        if (isRunShown) {
            RunMacroDialog(hasRecording, store.macros.map { it.name }, onDismiss = { isRunShown = false }) { choice, times ->
                isRunShown = false
                val steps = choice?.let { store.macros.getOrNull(it)?.steps } ?: recorder.steps
                play(steps, times)
            }
        }
    }
}
