package app.inkpad.ui

import android.content.Context
import android.view.KeyEvent
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import app.inkpad.R
import app.inkpad.app.Document
import app.inkpad.app.EditorWindow
import app.inkpad.app.Feature
import app.inkpad.app.KeyValueStore
import app.inkpad.app.WindowHost
import app.inkpad.app.WindowMenus
import app.inkpad.commands.CommandEntry
import app.inkpad.commands.MenuDivider
import app.inkpad.commands.ShortcutKeys
import app.inkpad.commands.SubmenuEntry
import app.inkpad.commands.commandId
import app.inkpad.edit.EditFeature
import app.inkpad.panels.PanelsFeature
import app.inkpad.settings.AppTheme
import app.inkpad.settings.SettingsFeature
import app.inkpad.settings.SettingsLook
import java.io.File
import kotlinx.coroutines.CoroutineScope

/** The parts of the app put together: one window, its menus, bars and docks. */
class InkpadApp(context: Context, scope: CoroutineScope, folder: File, values: KeyValueStore, host: WindowHost) : Chrome {
    // The window asks for its documents' look while it is made, so the settings come first.
    private lateinit var settings: SettingsFeature
    val window = EditorWindow(context, scope, folder, values, makeLook = { window ->
        settings = SettingsFeature(window, pickThemeFile = host::pickFile)
        SettingsLook(settings)
    })
    private val files = WindowMenus(window)
    private val edit = EditFeature(window)
    private val panels = PanelsFeature(window, pickFolder = host::pickFolder)

    init {
        val features = listOf<Feature>(files, edit, settings, panels)
        features.forEach { it.register(window.commands) }
        window.features = features
        window.host = host
        settings.addAppearanceListener {
            window.recent.trim()
            features.forEach(Feature::onLook)
        }
    }

    private fun text(id: Int) = window.context.getString(id)

    @Composable
    fun isDark(): Boolean = when (settings.appTheme) {
        AppTheme.SYSTEM -> isSystemInDarkTheme()
        AppTheme.LIGHT -> false
        AppTheme.DARK -> true
    }

    @Composable
    fun Content() {
        InkpadTheme(isDark()) { EditorScreen(window, this) }
    }

    /** Something is open that Back closes before it leaves the app. */
    val takesBack: Boolean get() = window.features.any { it.takesBack }

    /** True when a part of the app closed something of its own. */
    fun onBack(): Boolean = window.features.any { it.onBack() }

    fun onKey(event: KeyEvent): Boolean = edit.handleKey(event)

    override fun menus(): List<SubmenuEntry> = listOf(
        SubmenuEntry(text(R.string.menu_file)) { files.fileMenu(panels.fileEntries()) },
        SubmenuEntry(text(R.string.menu_edit)) { edit.editMenu() },
        SubmenuEntry(text(R.string.menu_view)) { settings.viewMenu() + MenuDivider + panels.viewEntries() + MenuDivider + files.viewEntries() },
        SubmenuEntry(text(R.string.menu_encoding)) { files.encodingMenu() },
        SubmenuEntry(text(R.string.menu_language), ::languageMenu),
        SubmenuEntry(text(R.string.menu_settings)) { settings.settingsMenu() + CommandEntry(commandId("showShortcutMapper:")) },
        SubmenuEntry(text(R.string.menu_macro)) { edit.macroMenu() },
    )

    private fun languageMenu() = window.active.let { document -> settings.languageMenu(document.language, document::chooseLanguage) }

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
        StatusField.LANGUAGE -> Menu(text(R.string.menu_language), ::languageMenu)
        else -> null
    }

    override fun tabMenu(document: Document) = Menu(document.name) { files.tabMenu(document) }

    @Composable
    override fun Cards() = Unit

    @Composable
    override fun LeftDock() = panels.LeftDock()

    @Composable
    override fun RightDock() = panels.RightDock()

    @Composable
    override fun NarrowMap() = panels.NarrowMap()

    @Composable
    override fun BottomDock(isWide: Boolean) = window.features.forEach { it.BottomDock() }

    @Composable
    override fun Overlays() = window.features.forEach { it.Overlays() }
}
