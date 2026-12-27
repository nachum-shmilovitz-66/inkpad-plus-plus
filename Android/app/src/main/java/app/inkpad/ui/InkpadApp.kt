package app.inkpad.ui

import android.view.KeyEvent
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import app.inkpad.R
import app.inkpad.app.Document
import app.inkpad.app.EditorWindow
import app.inkpad.app.Feature
import app.inkpad.app.WindowMenus
import app.inkpad.commands.ShortcutKeys
import app.inkpad.commands.SubmenuEntry
import app.inkpad.edit.EditFeature

/** The parts of the app put together: one window, its menus, bars and docks. */
class InkpadApp(private val window: EditorWindow) : Chrome {
    private val files = WindowMenus(window)
    private val edit = EditFeature(window)

    init {
        val features = listOf<Feature>(files, edit)
        features.forEach { it.register(window.commands) }
        window.features = features
    }

    private fun text(id: Int) = window.context.getString(id)

    @Composable
    fun Content() {
        InkpadTheme(isSystemInDarkTheme()) { EditorScreen(window, this) }
    }

    /** Something is open that Back closes before it leaves the app. */
    val takesBack: Boolean get() = window.features.any { it.takesBack }

    /** True when a part of the app closed something of its own. */
    fun onBack(): Boolean = window.features.any { it.onBack() }

    fun onKey(event: KeyEvent): Boolean = edit.handleKey(event)

    override fun menus(): List<SubmenuEntry> = listOf(
        SubmenuEntry(text(R.string.menu_file)) { files.fileMenu() },
        SubmenuEntry(text(R.string.menu_edit)) { edit.editMenu() },
        SubmenuEntry(text(R.string.menu_macro)) { edit.macroMenu() },
        SubmenuEntry(text(R.string.menu_view)) { files.viewEntries() },
        SubmenuEntry(text(R.string.menu_encoding)) { files.encodingMenu() },
    )

    @Composable
    override fun tools(isWide: Boolean): List<Tool> = listOf(
        Tool(R.drawable.ic_open, R.string.open) { window.commands.perform("openDocument:#0") },
        Tool(R.drawable.ic_save, R.string.save, window.active.isModified || window.active.uri == null) { window.commands.perform("saveDocument:#0") },
    )

    @Composable
    override fun Gear() = Unit

    override fun describe(id: String): String? = window.commands.shortcut(id)?.let(ShortcutKeys::describe)

    override fun statusMenu(field: StatusField): Menu? = when (field) {
        StatusField.ENCODING -> Menu(text(R.string.menu_encoding), files::encodingMenu)
        StatusField.LINE_ENDING -> Menu(text(R.string.eol_conversion), files::lineEndingMenu)
        else -> null
    }

    override fun tabMenu(document: Document) = Menu(document.name) { files.tabMenu(document) }

    @Composable
    override fun Cards() = Unit

    @Composable
    override fun LeftDock() = Unit

    @Composable
    override fun RightDock() = Unit

    @Composable
    override fun NarrowMap() = Unit

    @Composable
    override fun BottomDock(isWide: Boolean) = Unit

    @Composable
    override fun Overlays() = window.features.forEach { it.Overlays() }
}
