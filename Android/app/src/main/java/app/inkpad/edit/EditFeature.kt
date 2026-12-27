package app.inkpad.edit

import android.content.ClipData
import android.content.ClipboardManager
import android.view.KeyEvent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.inkpad.R
import app.inkpad.app.Feature
import app.inkpad.app.OpenDocument
import app.inkpad.app.Workbench
import app.inkpad.commands.ActionEntry
import app.inkpad.commands.CommandEntry
import app.inkpad.commands.CommandRecorder
import app.inkpad.commands.CommandRegistry
import app.inkpad.commands.MenuDivider
import app.inkpad.commands.MenuEntry
import app.inkpad.commands.Shortcut
import app.inkpad.commands.ShortcutIndex
import app.inkpad.commands.ShortcutKeys
import app.inkpad.commands.ShortcutMapper
import app.inkpad.commands.ShortcutStore
import app.inkpad.commands.ShortcutTarget
import app.inkpad.commands.SubmenuEntry
import app.inkpad.commands.commandId
import app.inkpad.engine.EditorNotification
import app.inkpad.engine.ScintillaView
import app.inkpad.generated.Sci
import app.inkpad.search.SearchGivenUpException
import app.inkpad.macro.Macro
import app.inkpad.macro.MacroFeature
import java.util.WeakHashMap
import kotlinx.serialization.json.JsonObject

/**
 * The Edit and Macro menus and the Shortcut Mapper. [playSearch] plays a recorded Find / Replace step
 * to its end (false: cancelled); the search part records its steps with [recordSearch].
 */
class EditFeature(private val bench: Workbench, playSearch: suspend (JsonObject) -> Boolean = { true }) : Feature {
    val shortcuts = ShortcutStore(bench.values)
    val macros = MacroFeature(bench, shortcuts, playSearch)
    val mapper = ShortcutMapper(bench, shortcuts, macros.store)
    private val index = ShortcutIndex()

    private var beginSelect by mutableStateOf<SelectionBegin?>(null)

    /** Begin/End Select waits in the document it was started in. */
    private val begins = WeakHashMap<ScintillaView, SelectionBegin>()

    var isColumnEditorShown by mutableStateOf(false)
        private set

    val isRecording: Boolean get() = macros.recorder.isRecording

    /** Records a search and runs it; not while a macro plays, whose steps it would get between. */
    fun recordSearch(step: JsonObject, run: () -> Unit) = if (macros.isPlaying) bench.beep() else macros.recorder.record(step, run)

    override fun register(commands: CommandRegistry) {
        commands.overrides = { shortcuts[it] }
        commands.isHeld = { macros.isPlaying.also { if (it) bench.beep() } }
        commands.onOutOfMemory = {
            macros.hasMemory = false
            val context = bench.context
            bench.showMessage(context.getString(R.string.edit_memory_title), context.getString(R.string.error_memory_edit))
        }
        commands.recorder = object : CommandRecorder {
            override fun commandWillRun(action: String) = macros.commandWillRun(action)
            override fun commandDidRun(action: String, tag: Int) = macros.recorder.commandDidRun(action, tag)
        }
        registerEdit(commands)
        macros.register(commands, showMacroShortcuts = { mapper.show(macrosPage = true) })
        commands.register("showShortcutMapper:", R.string.edit_shortcut_mapper_command, R.string.edit_category_settings) {
            mapper.show(macrosPage = false)
        }
    }

    // region Commands

    private fun registerEdit(c: CommandRegistry) {
        val edit = R.string.edit_menu
        c.register("undo:", R.string.edit_undo, edit, Shortcut.ctrl("z")) { change { it.send(Sci.SCI_UNDO) } }
        c.register("redo:", R.string.edit_redo, edit, Shortcut.ctrl("y")) { change { it.send(Sci.SCI_REDO) } }
        c.register("cut:", R.string.edit_cut, edit, Shortcut.ctrl("x")) { change { it.send(Sci.SCI_CUT) } }
        c.register("copy:", R.string.edit_copy, edit, Shortcut.ctrl("c")) { editor { it.send(Sci.SCI_COPY) } }
        c.register("paste:", R.string.edit_paste, edit, Shortcut.ctrl("v")) { change { it.send(Sci.SCI_PASTE) } }
        c.register("clear:", R.string.edit_delete, edit) { change { it.send(Sci.SCI_CLEAR) } }
        c.register("selectAll:", R.string.edit_select_all, edit, Shortcut.ctrl("a")) { editor { it.send(Sci.SCI_SELECTALL) } }
        c.register("beginEndSelect:", R.string.edit_begin_end_select, edit) { beginEndSelect(column = false) }
        c.register("beginEndSelectColumn:", R.string.edit_begin_end_select_column, edit) { beginEndSelect(column = true) }
        c.register("showColumnEditor:", R.string.edit_column_editor, edit, Shortcut.alt("c")) {
            change { isColumnEditorShown = true }
        }
        tables(c, "copyPathToClipboard:", R.string.edit_copy_menu, EditTables.copy.filterNotNull(), ::copyToClipboard)
        tables(c, "changeIndent:", R.string.edit_indent_menu, indentEntries) { tag -> change { EditCommands(it).indent(increase = tag == 1) } }
        tables(c, "convertCase:", R.string.edit_case_menu, EditTables.cases) { tag ->
            change { EditCommands(it).convertCase(CaseConversion.entries[tag]) }
        }
        operations(c, "lineOperation:", R.string.edit_line_menu, EditTables.lineOperations.filterNotNull(), EditTables::lineOperation)
        tables(c, "commentCommand:", R.string.edit_comment_menu, EditTables.comments, ::comment)
        operations(c, "blankOperation:", R.string.edit_blank_menu, EditTables.blankOperations, EditTables::blankOperation)
        val readOnly = bench.context.getString(R.string.edit_read_only_menu, bench.context.getString(R.string.app_name))
        for (entry in EditTables.readOnly) {
            c.register("readOnlyCommand:", entry.tag, bench.context.getString(entry.title), readOnly) { readOnly(entry.tag) }
        }
    }

    private val indentEntries = listOf(EditTables.Entry(1, R.string.edit_indent_increase), EditTables.Entry(0, R.string.edit_indent_decrease))

    private fun tables(c: CommandRegistry, action: String, category: Int, entries: List<EditTables.Entry>, run: (Int) -> Unit) {
        for (entry in entries) c.register(action, entry.title, category, entry.shortcut, entry.tag) { run(entry.tag) }
    }

    /** The same for operations that may change nothing after all; they tell the user why, and a macro ends there. */
    private fun operations(c: CommandRegistry, action: String, category: Int, entries: List<EditTables.Entry>, run: (Int, ScintillaView) -> Unit) {
        fun work(tag: Int): Boolean {
            var isDone = true
            change { isDone = succeeds { run(tag, it) } }
            return isDone
        }
        for (entry in entries) c.register(action, entry.title, category, entry.shortcut, entry.tag, play = { work(entry.tag) }) { work(entry.tag) }
    }

    /** Runs on the active editor, after the keyboard's composed text is typed for good. */
    private inline fun editor(body: (ScintillaView) -> Unit) {
        val view = bench.active.view
        view.finishComposing()
        body(view)
        view.reportSelection()
    }

    /** A command that changes the text: a read-only document only beeps. */
    private inline fun change(body: (ScintillaView) -> Unit) {
        if (bench.active.view.send(Sci.SCI_GETREADONLY) != 0L) bench.beep() else editor(body)
    }

    private inline fun succeeds(operation: () -> Unit): Boolean {
        val context = bench.context
        try {
            operation()
            return true
        } catch (e: SortException) {
            bench.showMessage(context.getString(R.string.edit_sort_error_title), context.getString(R.string.edit_sort_error, e.line))
        } catch (_: SearchGivenUpException) {
            bench.showMessage(context.getString(R.string.edit_given_up_title), context.getString(R.string.edit_given_up))
        }
        return false
    }

    private fun comment(tag: Int) = change { view ->
        val language = bench.active.language.name
        EditTables.comment(tag, view, CommentTokens.of(bench.data.catalog.languages[language]), language)
    }

    private fun beginEndSelect(column: Boolean) = editor { view ->
        val next = EditCommands(view).beginOrEndSelect(begins[view], column)
        if (next == null) begins.remove(view) else begins[view] = next
        beginSelect = next
    }

    private fun named(document: OpenDocument): NamedDocument {
        val uri = document.uri
        return NamedDocument(document.name, uri?.let { ClipboardTexts.folder(it.scheme, it.authority, it.pathSegments) })
    }

    private fun copyToClipboard(tag: Int) {
        val text = ClipboardTexts.text(tag, named(bench.active), bench.openDocuments.map(::named))
        if (text == null) {
            bench.beep()
            return
        }
        val context = bench.context
        try {
            context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(null, text))
        } catch (_: RuntimeException) {
            bench.showMessage(context.getString(R.string.app_name), context.getString(R.string.error_clipboard))
        }
    }

    private fun readOnly(tag: Int) {
        when (tag) {
            0 -> bench.active.let { it.isReadOnly = !it.isReadOnly }
            1 -> bench.allDocuments.forEach { it.isReadOnly = true }
            else -> bench.allDocuments.forEach { it.isReadOnly = false }
        }
    }

    // endregion
    // region Menus

    private fun entry(action: String, tag: Int = 0, enabled: Boolean = true, on: Boolean? = null) =
        CommandEntry(commandId(action, tag), enabled, on)

    private fun submenu(title: Int, action: String, entries: List<EditTables.Entry?>) =
        SubmenuEntry(bench.context.getString(title)) { entries.map { if (it == null) MenuDivider else entry(action, it.tag) } }

    fun editMenu(): List<MenuEntry> {
        val view = bench.active.view
        val readOnly = view.send(Sci.SCI_GETREADONLY) != 0L
        val pending = begins[view]
        val hasFolder = named(bench.active).folder != null
        return listOf(
            entry("undo:"), entry("redo:"), entry("cut:"), entry("copy:"), entry("paste:"), entry("clear:"), entry("selectAll:"),
            MenuDivider,
            entry("beginEndSelect:", on = pending != null && !pending.column),
            entry("beginEndSelectColumn:", on = pending != null && pending.column),
            entry("showColumnEditor:", enabled = !readOnly),
            MenuDivider,
            SubmenuEntry(bench.context.getString(R.string.edit_copy_menu)) {
                EditTables.copy.map {
                    if (it == null) MenuDivider else entry("copyPathToClipboard:", it.tag, enabled = it.tag != ClipboardTexts.FOLDER || hasFolder)
                }
            },
            submenu(R.string.edit_indent_menu, "changeIndent:", indentEntries),
            submenu(R.string.edit_case_menu, "convertCase:", EditTables.cases),
            submenu(R.string.edit_line_menu, "lineOperation:", EditTables.lineOperations),
            submenu(R.string.edit_comment_menu, "commentCommand:", EditTables.comments),
            submenu(R.string.edit_blank_menu, "blankOperation:", EditTables.blankOperations),
            MenuDivider,
            SubmenuEntry(bench.context.getString(R.string.edit_read_only_menu, bench.context.getString(R.string.app_name))) {
                listOf(entry("readOnlyCommand:", 0, on = bench.active.isReadOnly), entry("readOnlyCommand:", 1), entry("readOnlyCommand:", 2))
            },
        )
    }

    fun macroMenu(): List<MenuEntry> {
        val recorder = macros.recorder
        val hasRecording = macros.hasRecording
        val saved = macros.store.macros
        val entries = mutableListOf<MenuEntry>(
            entry("startRecording:", enabled = !recorder.isRecording && !macros.isPlaying),
            entry("stopRecording:", enabled = recorder.isRecording),
            entry("playbackMacro:", enabled = hasRecording && !macros.isPlaying),
            entry("saveCurrentMacro:", enabled = hasRecording && !recorder.recordingSaved),
            entry("showRunMacroDialog:", enabled = (hasRecording || saved.isNotEmpty()) && !macros.isPlaying),
        )
        if (saved.isNotEmpty()) {
            entries += MenuDivider
            saved.forEachIndexed { number, macro ->
                entries += ActionEntry(macro.name, detail = shortcutText(macro).ifEmpty { null }) { macros.runSaved(number) }
            }
            entries += MenuDivider
            entries += entry("showShortcutMapperMacros:")
        }
        return entries
    }

    private fun shortcutText(macro: Macro) = ShortcutKeys.describe(Shortcut(macro.key, macro.modifiers))

    // endregion
    // region Keys

    /** Runs the command or saved macro that has this key; false when none has. */
    fun handleKey(event: KeyEvent): Boolean {
        if (event.action != KeyEvent.ACTION_DOWN || event.isMetaPressed || mapper.isShown) return false
        if (event.keyCode == KeyEvent.KEYCODE_ESCAPE && macros.stopPlaying()) return true
        // AltGr types characters on many layouts.
        if (!event.isCtrlPressed && event.metaState and KeyEvent.META_ALT_RIGHT_ON != 0) {
            val plain = event.getUnicodeChar(event.metaState and KeyEvent.META_ALT_MASK.inv())
            if (event.unicodeChar != 0 && event.unicodeChar != plain) return false
        }
        val pressed = ShortcutKeys.shortcut(event.keyCode, event.isCtrlPressed, event.isAltPressed, event.isShiftPressed) ?: return false
        return when (val target = index.find(pressed, bench.commands.all, shortcuts.overrides, macros.store.macros)) {
            is ShortcutTarget.Command -> {
                bench.commands.perform(target.id)
                true
            }
            is ShortcutTarget.SavedMacro -> {
                macros.runSaved(target.index)
                true
            }
            null -> false
        }
    }

    // endregion
    // region Feature

    override fun onNotification(document: OpenDocument, notification: EditorNotification) = macros.onNotification(document, notification)

    override fun onActiveDocument() {
        beginSelect = begins[bench.active.view]
        macros.onActiveDocument()
    }

    override val takesBack: Boolean get() = macros.isPlaying

    override fun release() = macros.release()

    override fun onBack(): Boolean = when {
        macros.stopPlaying() -> true
        isColumnEditorShown -> {
            isColumnEditorShown = false
            true
        }
        macros.closeDialog() -> true
        mapper.isShown -> {
            mapper.close()
            true
        }
        else -> false
    }

    @Composable
    override fun Overlays() {
        mapper.Content()
        if (isColumnEditorShown) {
            ColumnEditorDialog(bench.values, onClose = { isColumnEditorShown = false }) { settings ->
                isColumnEditorShown = false
                bench.commands.inMemory {
                    change { ColumnEditor.apply(settings, it) }
                    true
                }
            }
        }
        macros.Dialogs()
    }

    // endregion
}
