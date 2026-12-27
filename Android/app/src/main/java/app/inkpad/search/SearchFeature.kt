package app.inkpad.search

import android.content.Intent
import android.net.Uri
import androidx.compose.runtime.Composable
import app.inkpad.R
import app.inkpad.app.Feature
import app.inkpad.app.OpenDocument
import app.inkpad.app.Workbench
import app.inkpad.commands.CommandEntry
import app.inkpad.commands.CommandRegistry
import app.inkpad.commands.MenuDivider
import app.inkpad.commands.MenuEntry
import app.inkpad.commands.Shortcut
import app.inkpad.commands.SubmenuEntry
import app.inkpad.commands.commandId
import app.inkpad.engine.EditorNotification
import app.inkpad.engine.Margin
import app.inkpad.engine.MarkIndicator
import app.inkpad.files.DocumentFiles
import app.inkpad.generated.Sci
import java.io.File
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine

/** The Search menu: find, replace, find in files, mark, incremental search, results, Go To, styles and bookmarks. */
class SearchFeature(
    private val bench: Workbench,
    /** Shows the system's folder picker (ACTION_OPEN_DOCUMENT_TREE) and hands back the chosen tree. */
    private val pickFolder: (onPicked: (Uri) -> Unit) -> Unit,
    /** Saves an open document that Replace in Files changed; false leaves it modified and tells the user. */
    save: suspend (OpenDocument) -> Boolean = { false },
    treeFor: (String) -> FileTree? = { documentsTree(bench, it) },
    folderName: (String) -> String = { DocumentsTree.treeName(Uri.parse(it)) },
    private val clipboard: SearchClipboard = SystemClipboard(bench.context) {
        bench.showMessage(bench.context.getString(R.string.search_clipboard_title), bench.context.getString(R.string.search_clipboard_too_large))
    },
) : Feature {
    private val texts = ResourceTexts(bench.context)
    val results = SearchResultsPane(bench, texts, clipboard, ::openHit, ::openDocument)
    val find = FindReplaceModel(bench, texts, results::show, treeFor, folderName, save, clipboard)
    val incremental = IncrementalModel(bench)
    val goTo = GoToModel(bench)

    /** Runs the panel's searches, after a macro being recorded has taken them down. */
    var record: (step: SearchMacroStep, run: () -> Unit) -> Unit by find::record

    /** Replays a recorded search to its end, questions and files included; false when it was cancelled or given up. */
    suspend fun play(step: SearchMacroStep): Boolean = suspendCancellableCoroutine { waiting ->
        waiting.invokeOnCancellation { find.cancelFindInFiles() }
        find.perform(step) { if (waiting.isActive) waiting.resume(it) }
    }

    /** Frees the results panel's editor. */
    override fun release() = results.release()

    /** The folder picker: access to the folder is kept for later runs. */
    fun chooseFolder() = pickFolder { uri ->
        try {
            bench.context.contentResolver.takePersistableUriPermission(
                uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
            )
        } catch (_: SecurityException) {
            // Lent for now only: the folder works while the app is open.
        }
        find.directory = uri.toString()
    }

    private val marker: Marker get() = Marker(bench.active.view)

    /** A change of the text: refused, with a beep, while the document is locked or being read. */
    private fun editing(work: Marker.() -> Unit) {
        val view = bench.active.view
        if (!view.takesInput || view.ask(Sci.SCI_GETREADONLY) != 0L) return bench.beep()
        marker.work()
    }

    private fun reading(work: Marker.() -> Unit) {
        if (bench.active.view.takesInput) marker.work()
    }

    // region Results

    private fun openHit(hit: SearchResultHit, range: Int) {
        openDocument(hit.path, hit.address) { document ->
            val view = document.view
            val length = view.length
            val span = hit.ranges.getOrNull(range.coerceAtLeast(0)) ?: return@openDocument bench.beep()
            val start = minOf(span.start, length)
            val end = minOf(span.end, length)
            view.ask(Sci.SCI_ENSUREVISIBLE, view.ask(Sci.SCI_LINEFROMPOSITION, start))
            view.ask(Sci.SCI_GOTOPOS, end)
            view.ask(Sci.SCI_SETSEL, start, end)
            view.ask(Sci.SCI_SCROLLCARET)
            // Once more when the panels have taken their room.
            view.post { if (!view.isReleased) view.ask(Sci.SCI_SCROLLCARET) }
        }
    }

    private fun openDocument(path: String, address: String?) = openDocument(path, address) {}

    /** The open tab of that address (of that name for a document without a file), else the file opened again. */
    private fun openDocument(path: String, address: String?, then: (OpenDocument) -> Unit) {
        val open = bench.allDocuments.firstOrNull { if (address == null) it.uri == null && it.name == path else it.uri?.toString() == address }
        if (open != null) {
            bench.focus(open)
            then(open)
        } else if (address == null) {
            bench.beep()
        } else {
            bench.open(Uri.parse(address)) { document -> if (document != null) then(document) }
        }
    }

    // endregion
    // region Feature

    override fun onNotification(document: OpenDocument, notification: EditorNotification) {
        val active = document.view === bench.active.view
        when (notification.code) {
            Sci.SCN_MODIFIED ->
                if (active && notification.modificationType and (Sci.SC_MOD_INSERTTEXT or Sci.SC_MOD_DELETETEXT) != 0) incremental.resetCount()
            Sci.SCN_UPDATEUI ->
                if (active && find.isShown && notification.updated and Sci.SC_UPDATE_SELECTION != 0) find.updateSelectionDependentControls(false)
            Sci.SCN_MARGINCLICK -> if (notification.margin == Margin.SYMBOL && notification.modifiers == 0) {
                Marker(document.view).toggleBookmark(document.view.ask(Sci.SCI_LINEFROMPOSITION, notification.position))
            }
        }
    }

    override fun onActiveDocument() {
        incremental.resetCount()
        if (find.isShown) find.updateSelectionDependentControls(false)
    }

    /** Find in Files, or its Replace, in that folder. */
    fun findInFolder(folder: Uri) {
        find.show(FindReplaceModel.Tab.FIND_IN_FILES)
        find.directory = folder.toString()
    }

    override fun onLook() = results.applyTheme(bench.theme)

    override val takesBack: Boolean get() = find.isShown || incremental.isShown || results.isShown

    override fun onBack(): Boolean {
        when {
            find.isShown -> find.close()
            incremental.isShown -> incremental.close()
            results.isShown -> results.isShown = false
            else -> return false
        }
        return true
    }

    @Composable
    override fun BottomDock() = SearchDock(this)

    @Composable
    override fun Overlays() = GoToDialog(goTo)

    // endregion
    // region Commands

    override fun register(commands: CommandRegistry) {
        fun add(action: String, title: Int, shortcut: Shortcut? = null, category: Int = R.string.search_menu, tag: Int = 0, run: () -> Unit) =
            commands.register(action, title, category, shortcut, tag, run = run)
        fun f(number: Int, shift: Boolean = false) = Shortcut.plain(Shortcut.f(number), shift)

        add("showFindPanel:", R.string.search_find_command, Shortcut.ctrl("f")) { find.show(FindReplaceModel.Tab.FIND) }
        add("findNextMatch:", R.string.search_find_next, f(3)) { find.findNext() }
        add("findPreviousMatch:", R.string.search_find_previous, f(3, shift = true)) { find.findNext(reversed = true) }
        add("selectAndFindNext:", R.string.search_select_find_next, Shortcut.ctrl(Shortcut.f(3))) { find.selectAndFindNext(false) }
        add("selectAndFindPrevious:", R.string.search_select_find_previous, Shortcut.ctrl(Shortcut.f(3), shift = true)) {
            find.selectAndFindNext(true)
        }
        add("useSelectionForFind:", R.string.search_use_selection) { find.useSelectionForFind() }
        add("showIncrementalSearch:", R.string.search_incremental, Shortcut.ctrl("i", alt = true)) { incremental.open() }
        add("showGoTo:", R.string.search_go_to_command, Shortcut.ctrl("g")) { goTo.open() }
        add("showReplacePanel:", R.string.search_replace_command, Shortcut.ctrl("h")) { find.show(FindReplaceModel.Tab.REPLACE) }
        add("showFindInFilesPanel:", R.string.search_find_in_files_command, Shortcut.ctrl("f", shift = true)) {
            find.show(FindReplaceModel.Tab.FIND_IN_FILES)
        }
        add("showMarkPanel:", R.string.search_mark_command, Shortcut.ctrl("m")) { find.show(FindReplaceModel.Tab.MARK) }
        add("toggleSearchResultsWindow:", R.string.search_results_window, f(7)) { results.isShown = !results.isShown }
        add("nextSearchResult:", R.string.search_next_result, f(4)) { results.step(true) }
        add("previousSearchResult:", R.string.search_previous_result, f(4, shift = true)) { results.step(false) }

        val styles = listOf(
            R.string.search_style_1, R.string.search_style_2, R.string.search_style_3, R.string.search_style_4, R.string.search_style_5,
        )
        styles.forEachIndexed { tag, title ->
            add("styleAllOccurrences:", title, category = R.string.search_style_all, tag = tag) { reading { styleAllOccurrences(tag) } }
            add("styleOneToken:", title, category = R.string.search_style_one, tag = tag) { reading { styleOneToken(tag) } }
        }
        (styles + R.string.search_clear_all_styles).forEachIndexed { tag, title ->
            add("clearStyle:", title, category = R.string.search_clear_style, tag = tag) {
                reading { if (tag < 5) clearStyle(tokenStyles[tag]) else clearAllStyles() }
            }
        }
        (styles + R.string.search_find_mark_style).forEachIndexed { tag, title ->
            val indicator = tokenStyles.getOrElse(tag) { MarkIndicator.FIND_MARK }
            add("jumpUp:", title, category = R.string.search_jump_up, tag = tag) { reading { if (!jump(indicator, false)) bench.beep() } }
            add("jumpDown:", title, category = R.string.search_jump_down, tag = tag) { reading { if (!jump(indicator, true)) bench.beep() } }
        }
        (styles + R.string.search_all_styles + R.string.search_find_mark_style).forEachIndexed { tag, title ->
            add("copyStyledText:", title, category = R.string.search_copy_styled, tag = tag) {
                val indicators = when {
                    tag < 5 -> listOf(tokenStyles[tag])
                    tag == 5 -> tokenStyles
                    else -> listOf(MarkIndicator.FIND_MARK)
                }
                reading { markedText(indicators)?.let(clipboard::copy) }
            }
        }

        val bookmark = R.string.search_bookmark
        add("toggleBookmark:", R.string.search_toggle_bookmark, Shortcut.ctrl(Shortcut.f(2)), bookmark) { reading { toggleBookmark() } }
        add("nextBookmark:", R.string.search_next_bookmark, f(2), bookmark) { reading { gotoBookmark(true) } }
        add("previousBookmark:", R.string.search_previous_bookmark, f(2, shift = true), bookmark) { reading { gotoBookmark(false) } }
        add("clearAllBookmarks:", R.string.search_clear_bookmarks, category = bookmark) { reading { clearAllBookmarks() } }
        add("cutBookmarkedLines:", R.string.search_cut_bookmarked, category = bookmark) {
            editing {
                if (bookmarkedLines.isEmpty()) return@editing
                // What the clipboard refused stays in the document.
                if (clipboard.copy(bookmarkedLinesText())) removeBookmarkedLines()
            }
        }
        add("copyBookmarkedLines:", R.string.search_copy_bookmarked, category = bookmark) {
            reading { if (bookmarkedLines.isNotEmpty()) clipboard.copy(bookmarkedLinesText()) }
        }
        add("pasteToBookmarkedLines:", R.string.search_paste_bookmarked, category = bookmark) {
            editing { clipboard.paste()?.let(::replaceBookmarkedLines) }
        }
        add("removeBookmarkedLines:", R.string.search_remove_bookmarked, category = bookmark) { editing { removeBookmarkedLines() } }
        add("removeUnbookmarkedLines:", R.string.search_remove_unbookmarked, category = bookmark) { editing { removeUnbookmarkedLines() } }
        add("inverseBookmarks:", R.string.search_inverse_bookmark, category = bookmark) { reading { inverseBookmarks() } }
    }

    /** The Search menu, in upstream's order. */
    fun menu(): List<MenuEntry> {
        fun entry(action: String, tag: Int = 0) = CommandEntry(commandId(action, tag))
        fun submenu(title: Int, action: String, count: Int) =
            SubmenuEntry(bench.context.getString(title)) { (0 until count).map { entry(action, it) } }
        return listOf(
            entry("showFindPanel:"), entry("showFindInFilesPanel:"), entry("findNextMatch:"), entry("findPreviousMatch:"),
            entry("selectAndFindNext:"), entry("selectAndFindPrevious:"), entry("useSelectionForFind:"),
            MenuDivider,
            entry("showReplacePanel:"), entry("showIncrementalSearch:"),
            CommandEntry(commandId("toggleSearchResultsWindow:"), isOn = results.isShown),
            entry("nextSearchResult:"), entry("previousSearchResult:"), entry("showGoTo:"),
            MenuDivider,
            entry("showMarkPanel:"),
            submenu(R.string.search_style_all, "styleAllOccurrences:", 5),
            submenu(R.string.search_style_one, "styleOneToken:", 5),
            submenu(R.string.search_clear_style, "clearStyle:", 6),
            submenu(R.string.search_jump_up, "jumpUp:", 6),
            submenu(R.string.search_jump_down, "jumpDown:", 6),
            submenu(R.string.search_copy_styled, "copyStyledText:", 7),
            MenuDivider,
            SubmenuEntry(bench.context.getString(R.string.search_bookmark)) {
                listOf(
                    "toggleBookmark:", "nextBookmark:", "previousBookmark:", "clearAllBookmarks:", "cutBookmarkedLines:",
                    "copyBookmarkedLines:", "pasteToBookmarkedLines:", "removeBookmarkedLines:", "removeUnbookmarkedLines:", "inverseBookmarks:",
                ).map { entry(it) }
            },
        )
    }

    // endregion

    companion object {
        /** The picked folder behind a remembered address; null when the address is none. */
        fun documentsTree(bench: Workbench, address: String): FileTree? = try {
            val context = bench.context
            DocumentsTree(context.contentResolver, Uri.parse(address), DocumentFiles(context.contentResolver, File(bench.folder, "fif-copies")))
        } catch (_: IllegalArgumentException) {
            null
        }
    }
}
