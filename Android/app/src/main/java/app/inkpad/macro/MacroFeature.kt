package app.inkpad.macro

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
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
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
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
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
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

    /** False once a step of the playback ran out of memory. */
    var hasMemory = true

    /** The document the macro works on, while it waits: only then can something else get between its steps. */
    private var waitsOn: OpenDocument? = null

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
        // Not the macro's doing, unless it closes its document: the steps left are not meant for the other one.
        val own = waitsOn
        if (own != null && bench.active !== own && own in bench.allDocuments) stopPlaying()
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
        /** The texts with an open group, and how much each had to undo before. */
        private val texts = HashMap<Long, Long>()

        private fun textOf(view: ScintillaView) = view.send(Sci.SCI_GETDOCPOINTER)

        fun begin(view: ScintillaView) {
            val text = textOf(view)
            if (text in texts) return
            texts[text] = view.send(Sci.SCI_GETUNDOCURRENT)
            view.send(Sci.SCI_BEGINUNDOACTION)
        }

        /** Closed texts are gone; the engine may give the address of one to a new text. */
        fun forgetClosed() {
            texts.keys.retainAll(bench.allDocuments.mapTo(HashSet()) { textOf(it.view) })
        }

        /** With [undo] the active document gets the text it had before. */
        fun end(undo: Boolean = false) {
            for (document in bench.allDocuments) {
                val view = document.view
                val before = texts.remove(textOf(view)) ?: continue
                view.send(Sci.SCI_ENDUNDOACTION)
                if (undo && textOf(view) == textOf(bench.active.view) && view.send(Sci.SCI_GETUNDOCURRENT) != before) view.send(Sci.SCI_UNDO)
            }
            texts.clear()
        }
    }

    /**
     * Plays [steps] [times] times (null: until the end of the file); each document touched is one undo step for the
     * whole run, as in upstream. Commands that ask, or read and write files, are waited for; when one of them is
     * cancelled or fails, or another document comes to the front meanwhile, the macro ends there.
     */
    fun play(steps: List<MacroStep>, times: Int?) {
        if (recorder.isRecording || isPlaying || steps.isEmpty()) {
            bench.beep()
            return
        }
        isPlaying = true
        hasMemory = true
        // Undispatched: a macro that has nothing to wait for is over when this returns.
        playback = bench.scope.launch(start = CoroutineStart.UNDISPATCHED) {
            var isDone = false
            try {
                isDone = bench.commands.inMemory { playAll(steps, times) }
            } finally {
                undoGroups.end(undo = !hasMemory)   // no step is left half done
                isPlaying = false
                bench.active.view.reportSelection()
                if (!isDone) bench.showStatus(bench.context.getString(R.string.edit_macro_cut_short))
            }
        }
    }

    /** Waits for [work] with the editors taking no keys and touches, and goes on only when nobody stopped the macro. */
    private suspend fun <T> waiting(work: suspend () -> T): T {
        fun takeInput(takes: Boolean) = bench.allDocuments.forEach { it.view.takesInput = takes }
        waitsOn = bench.active
        takeInput(false)
        try {
            return work().also { currentCoroutineContext().ensureActive() }
        } finally {
            waitsOn = null
            takeInput(true)
            undoGroups.forgetClosed()
        }
    }

    private suspend fun playAll(steps: List<MacroStep>, times: Int?): Boolean {
        fun active(): ScintillaView = bench.active.view
        var rested = System.nanoTime()
        suspend fun target(): MacroTarget? {
            // The screen, Escape and the Stop button stay live during a long run.
            if (System.nanoTime() - rested > REST_EVERY) {
                waiting { yield() }
                rested = System.nanoTime()
            }
            val view = active()
            if (view.isReleased) return null
            view.finishComposing()
            undoGroups.begin(view)
            return Editor(view)
        }
        val once: suspend () -> Boolean = {
            recorder.play(
                steps, ::target,
                command = { action, tag ->
                    if (bench.commands.waits(action, tag)) waiting { bench.commands.play(action, tag) } else bench.commands.play(action, tag)
                },
                search = { step -> waiting { playSearch(step) } },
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

    /**
     * Lies over the window while a macro plays, so that nothing is tapped between its steps. After a while it says so,
     * with a button that stops the macro.
     */
    @Composable
    fun PlaybackShield() {
        if (!isPlaying) return
        val playing = stringResource(R.string.edit_macro_playing)
        val shield = Modifier.fillMaxSize().testTag("playback").semantics { contentDescription = playing }.pointerInput(Unit) {
            awaitPointerEventScope { while (true) awaitPointerEvent().changes.forEach { it.consume() } }
        }
        Box(shield, Alignment.BottomCenter) { PlaybackBar(playing) }
    }

    @Composable
    private fun PlaybackBar(playing: String) {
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
                    Text(playing, Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite })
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
