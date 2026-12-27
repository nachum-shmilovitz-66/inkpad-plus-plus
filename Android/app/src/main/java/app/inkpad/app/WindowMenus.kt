package app.inkpad.app

import android.content.ClipData
import android.content.ClipboardManager
import app.inkpad.R
import app.inkpad.commands.ActionEntry
import app.inkpad.commands.CommandEntry
import app.inkpad.commands.CommandRegistry
import app.inkpad.commands.MenuDivider
import app.inkpad.commands.MenuEntry
import app.inkpad.commands.Shortcut
import app.inkpad.commands.SubmenuEntry
import app.inkpad.commands.commandId
import app.inkpad.core.FileFormat
import app.inkpad.core.LineEnding
import app.inkpad.core.ScrollSync
import app.inkpad.engine.EditorNotification
import app.inkpad.generated.Sci
import java.text.DateFormat
import kotlinx.coroutines.launch

/** The window's own commands and menus: files, tabs, encodings and the two views. */
class WindowMenus(private val window: EditorWindow) : Feature {
    private val context = window.context
    private var sync = ScrollSync()
    private var isSyncing = false

    private fun text(id: Int) = context.getString(id)
    private fun launch(work: suspend () -> Any?) {
        window.scope.launch { work() }
    }

    override fun register(commands: CommandRegistry) = with(commands) {
        val file = R.string.menu_file
        // A menu or key starts these; a macro waits for their end.
        fun long(action: String, title: Int, shortcut: Shortcut? = null, work: suspend () -> Boolean) =
            register(action, title, file, shortcut, play = work) { launch(work) }
        register("newDocument:", R.string.new_document, file, Shortcut.ctrl("n")) { window.newDocument().view.showKeyboard() }
        register("openDocument:", R.string.open_dots, file, Shortcut.ctrl("o")) { window.host?.pickFiles() }
        long("reloadDocument:", R.string.reload_from_disk) {
            window.reload(window.active)
            true
        }
        long("saveDocument:", R.string.save, Shortcut.ctrl("s")) { window.save(window.active) }
        long("saveDocumentAs:", R.string.save_as, Shortcut.ctrl("s", shift = true)) { window.saveAs(window.active) }
        long("saveAllDocuments:", R.string.save_all, Shortcut.ctrl("s", alt = true)) {
            window.saveAll()
            window.openDocuments.none { it.isModified }
        }
        register("shareDocument:", R.string.share_dots, file) { window.share(window.active) }
        long("closeTab:", R.string.close, Shortcut.ctrl("w")) { window.close(window.active) }
        long("closeAllTabs:", R.string.close_all, Shortcut.ctrl("w", shift = true)) { window.allDocuments.all { window.close(it) } }
        val win = R.string.menu_window
        register("selectNextTab:", R.string.next_tab, win, Shortcut("\t", Shortcut.CONTROL)) { window.selectNext() }
        register("selectPreviousTab:", R.string.previous_tab, win, Shortcut("\t", Shortcut.CONTROL or Shortcut.SHIFT)) { window.selectPrevious() }
        FileFormat.menuOrder.forEachIndexed { index, encoding ->
            register("convertEncoding:", index, context.getString(R.string.convert_to, encoding.statusName), text(R.string.menu_encoding)) {
                window.convert(window.active, encoding)
            }
        }
        for (ending in LineEnding.menuOrder) {
            register("convertLineEndings:", ending.eolMode, ending.statusName, text(R.string.eol_conversion)) { window.convert(window.active, ending) }
        }
        val view = R.string.menu_view
        register("moveToOtherView:", R.string.move_to_other_view, view) { window.moveToOtherView() }
        register("cloneToOtherView:", R.string.clone_to_other_view, view) { window.cloneToOtherView() }
        register("switchToOtherView:", R.string.switch_to_other_view, view) { window.switchToOtherView() }
        register("toggleSyncVerticalScrolling:", R.string.sync_vertical, view) { toggleSync(vertical = true) }
        register("toggleSyncHorizontalScrolling:", R.string.sync_horizontal, view) { toggleSync(vertical = false) }
    }

    /** [workspace]: "Open Folder as Workspace…", which belongs to the panels. */
    fun fileMenu(workspace: List<MenuEntry> = emptyList()): List<MenuEntry> {
        val document = window.active
        return buildList {
            add(CommandEntry(commandId("newDocument:")))
            add(CommandEntry(commandId("openDocument:")))
            addAll(workspace)
            add(SubmenuEntry(text(R.string.recent_files), ::recentFiles))
            if (window.recoveredTexts().isNotEmpty()) add(SubmenuEntry(text(R.string.recovered_text), ::recovered))
            add(CommandEntry(commandId("reloadDocument:"), isEnabled = document.uri != null))
            add(MenuDivider)
            add(CommandEntry(commandId("saveDocument:"), isEnabled = document.isModified || document.uri == null))
            add(CommandEntry(commandId("saveDocumentAs:")))
            add(CommandEntry(commandId("saveAllDocuments:"), isEnabled = window.openDocuments.any { it.isModified }))
            add(CommandEntry(commandId("shareDocument:")))
            add(MenuDivider)
            add(CommandEntry(commandId("closeTab:")))
            add(CommandEntry(commandId("closeAllTabs:")))
        }
    }

    private fun recentFiles(): List<MenuEntry> {
        val files = window.recent.files
        if (files.isEmpty()) return listOf(ActionEntry(text(R.string.no_recent_files), isEnabled = false) {})
        return files.map { ActionEntry(it.name, it.folder) { window.openRecent(it) } } + MenuDivider +
            ActionEntry(text(R.string.clear_recent_files)) { window.recent.clear() }
    }

    private fun recovered(): List<MenuEntry> = window.recoveredTexts().map { file ->
        val detail = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(file.lastModified())
        ActionEntry(file.name, detail) { launch { window.openRecovered(file) } }
    }

    fun encodingMenu(): List<MenuEntry> {
        val current = window.active.format.encoding
        // A detected code page can be converted back to; it is no command, as it differs from document to document.
        return FileFormat.menuOrder.mapIndexed { index, encoding -> CommandEntry(commandId("convertEncoding:", index), isOn = encoding == current) } +
            FileFormat.choices(window.active.owner.format.savedEncoding).drop(FileFormat.menuOrder.size).map { encoding ->
                ActionEntry(context.getString(R.string.convert_to, encoding.statusName), isOn = encoding == current) { window.convert(window.active, encoding) }
            }
    }

    fun lineEndingMenu(): List<MenuEntry> = LineEnding.menuOrder.map {
        CommandEntry(commandId("convertLineEndings:", it.eolMode), isOn = it == window.active.lineEnding, isEnabled = !window.active.isReadOnly)
    }

    fun viewEntries(): List<MenuEntry> = listOf(
        CommandEntry(commandId("moveToOtherView:"), isEnabled = window.isSplit || window.allDocuments.size > 1),
        CommandEntry(commandId("cloneToOtherView:")),
        CommandEntry(commandId("switchToOtherView:"), isEnabled = window.isSplit),
        CommandEntry(commandId("toggleSyncVerticalScrolling:"), isOn = sync.vertical, isEnabled = window.isSplit),
        CommandEntry(commandId("toggleSyncHorizontalScrolling:"), isOn = sync.horizontal, isEnabled = window.isSplit),
    )

    /** A tab's own menu, with upstream's Close commands. */
    fun tabMenu(document: Document): List<MenuEntry> {
        val (view, index) = window.locate(document) ?: return emptyList()
        val tabs = window.panes[view].tabs.items
        fun close(documents: List<Document>) = launch { window.close(documents) }
        return buildList {
            add(ActionEntry(text(R.string.close)) { close(listOf(document)) })
            add(ActionEntry(text(R.string.close_others), isEnabled = tabs.size > 1) { close(tabs - document) })
            add(ActionEntry(text(R.string.close_left), isEnabled = index > 0) { close(tabs.take(index)) })
            add(ActionEntry(text(R.string.close_right), isEnabled = index < tabs.lastIndex) { close(tabs.drop(index + 1)) })
            add(MenuDivider)
            add(ActionEntry(text(R.string.save), isEnabled = document.isModified || document.uri == null) { launch { window.save(document) } })
            add(ActionEntry(text(R.string.move_left), isEnabled = index > 0) { window.moveTab(view, index, index - 1) })
            add(ActionEntry(text(R.string.move_right), isEnabled = index < tabs.lastIndex) { window.moveTab(view, index, index + 1) })
            add(MenuDivider)
            add(ActionEntry(text(R.string.move_to_other_view), isEnabled = window.isSplit || window.allDocuments.size > 1) {
                window.focus(document)
                window.moveToOtherView()
            })
            add(ActionEntry(text(R.string.clone_to_other_view)) {
                window.focus(document)
                window.cloneToOtherView()
            })
            add(ActionEntry(text(R.string.copy_name)) {
                context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(document.name, document.name))
            })
        }
    }

    private fun position(view: Int, message: Int): Long = window.panes[view].tabs.active?.view?.send(message) ?: 0

    private fun toggleSync(vertical: Boolean) {
        sync = if (vertical) {
            sync.copy(vertical = !sync.vertical, lineOffset = position(1, Sci.SCI_GETFIRSTVISIBLELINE) - position(0, Sci.SCI_GETFIRSTVISIBLELINE))
        } else {
            sync.copy(horizontal = !sync.horizontal, xOffset = position(1, Sci.SCI_GETXOFFSET) - position(0, Sci.SCI_GETXOFFSET))
        }
    }

    /** The view with the focus scrolled: the other one follows, keeping the offset it had when the option was turned on. */
    override fun onNotification(document: OpenDocument, notification: EditorNotification) {
        if (notification.code != Sci.SCN_UPDATEUI || !sync.isOn || isSyncing || !window.isSplit || document !== window.active) return
        val from = window.activeView
        val other = window.panes[1 - from].tabs.active?.view ?: return
        isSyncing = true
        val target = sync.target(from, position(from, Sci.SCI_GETFIRSTVISIBLELINE), position(from, Sci.SCI_GETXOFFSET))
        if (sync.vertical) other.send(Sci.SCI_SETFIRSTVISIBLELINE, target.line)
        if (sync.horizontal) other.send(Sci.SCI_SETXOFFSET, target.x)
        isSyncing = false
    }
}
