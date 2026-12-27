package app.inkpad.macro

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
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
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import kotlinx.serialization.json.JsonObject

/** The Macro menu: recording, playback and the saved macros. */
class MacroFeature(private val bench: Workbench, private val shortcuts: ShortcutStore, private val playSearch: suspend (JsonObject) -> Boolean) {
    val recorder = MacroRecorder()
    val store = MacroStore(File(bench.folder, "macros.json"), defaults())

    var isSaveShown by mutableStateOf(false)
        private set
    var isRunShown by mutableStateOf(false)
        private set
    private var toldAside = false

    /** A macro is being played; it may wait for a file to be written, or for an answer. */
    var isPlaying by mutableStateOf(false)
        private set
    private var playback: Job? = null
    private val undoGroups = UndoGroups(bench)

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
        if (isPlaying) return bench.beep()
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
     * The undo groups of a playback, one per text: the two tabs of a cloned document share their history, and either
     * may be closed on the way.
     */
    private class UndoGroups(private val bench: Workbench) {
        private val texts = HashSet<Long>()

        private fun textOf(view: ScintillaView) = view.send(Sci.SCI_GETDOCPOINTER)

        fun begin(view: ScintillaView) {
            if (texts.add(textOf(view))) view.send(Sci.SCI_BEGINUNDOACTION)
        }

        /** Closed texts are gone; the engine may give the address of one to a new text. */
        fun forgetClosed() {
            texts.retainAll(bench.allDocuments.mapTo(HashSet()) { textOf(it.view) })
        }

        fun end() {
            for (document in bench.allDocuments) if (texts.remove(textOf(document.view))) document.view.send(Sci.SCI_ENDUNDOACTION)
            texts.clear()
        }
    }

    /**
     * Plays [steps] [times] times (null: until the end of the file); each document touched is one undo step for the
     * whole run, as in upstream. Commands that ask, or read and write files, are waited for; when one of them is
     * cancelled or fails, the macro ends there.
     */
    fun play(steps: List<MacroStep>, times: Int?) {
        if (recorder.isRecording || isPlaying || steps.isEmpty()) {
            bench.beep()
            return
        }
        isPlaying = true
        // Undispatched: a macro that has nothing to wait for is over when this returns.
        playback = bench.scope.launch(start = CoroutineStart.UNDISPATCHED) {
            var isDone = false
            try {
                isDone = playAll(steps, times)
            } finally {
                undoGroups.end()
                isPlaying = false
                bench.active.view.reportSelection()
                if (!isDone) bench.showStatus(bench.context.getString(R.string.edit_macro_cut_short))
            }
        }
    }

    private suspend fun playAll(steps: List<MacroStep>, times: Int?): Boolean {
        fun active(): ScintillaView = bench.active.view
        var rested = System.nanoTime()
        suspend fun target(): MacroTarget? {
            // The screen, Escape and the Stop button stay live during a long run.
            if (System.nanoTime() - rested > REST_EVERY) {
                yield()
                rested = System.nanoTime()
                undoGroups.forgetClosed()
            }
            val view = active()
            if (view.isReleased || !view.takesInput) return null
            view.finishComposing()
            undoGroups.begin(view)
            return Editor(view)
        }
        val once: suspend () -> Boolean = {
            recorder.play(
                steps, ::target,
                command = { action, tag -> bench.commands.play(action, tag).also { undoGroups.forgetClosed() } },
                search = { step -> playSearch(step).also { undoGroups.forgetClosed() } },
            )
        }
        if (times != null) return (1..maxOf(times, 1)).all { once() }
        return MacroRecorder.runUntilEndOfFile(
            lineCount = { active().send(Sci.SCI_GETLINECOUNT) },
            caretLine = { active().send(Sci.SCI_LINEFROMPOSITION, active().send(Sci.SCI_GETCURRENTPOS)) },
            play = once,
        )
    }

    /** Ends the playback after its current step; false when none was going on. A file being written is written to its end. */
    fun stopPlaying(): Boolean {
        if (!isPlaying) return false
        playback?.cancel()
        return true
    }

    /** The window closes. */
    fun release() {
        stopPlaying()
        undoGroups.end()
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

    /** Says that a macro is playing and offers to stop it; only a playback that takes a while shows it. */
    @Composable
    fun PlaybackBar() {
        if (!isPlaying) return
        var isLong by remember { mutableStateOf(false) }
        LaunchedEffect(Unit) {
            delay(BAR_AFTER)
            isLong = true
        }
        if (!isLong) return
        Surface(Modifier.fillMaxWidth(), color = MaterialTheme.colorScheme.surface) {
            Column {
                HorizontalDivider()
                Row(Modifier.padding(start = 16.dp, end = 4.dp).heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.edit_macro_playing), Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite })
                    TextButton({ stopPlaying() }, Modifier.testTag("stopMacro")) { Text(stringResource(R.string.edit_macro_stop_playing)) }
                }
            }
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

    private companion object {
        /** How long a playback may keep the main thread, in nanoseconds. */
        const val REST_EVERY = 200_000_000L

        /** In milliseconds. */
        const val BAR_AFTER = 400L
    }
}
