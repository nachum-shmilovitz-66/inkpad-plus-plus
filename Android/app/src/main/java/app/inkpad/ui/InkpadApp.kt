package app.inkpad.ui

import android.content.Context
import android.view.KeyEvent
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.IconButton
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
import app.inkpad.generated.Sci
import app.inkpad.help.HelpCard
import app.inkpad.help.HelpFeature
import app.inkpad.panels.PanelsFeature
import app.inkpad.search.SearchFeature
import app.inkpad.search.SearchMacroStep
import app.inkpad.settings.AppTheme
import app.inkpad.settings.SettingsFeature
import app.inkpad.settings.SettingsLook
import app.inkpad.update.GearIcon
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject

/** The parts of the app put together: one window, its menus, bars and docks. */
class InkpadApp(context: Context, scope: CoroutineScope, folder: File, values: KeyValueStore, host: WindowHost) : Chrome {
    // The window asks for its documents' look while it is made, so the settings come first.
    private lateinit var settings: SettingsFeature
    val window = EditorWindow(context, scope, folder, values, makeLook = { window ->
        settings = SettingsFeature(window, pickThemeFile = host::pickFile, extraCards = { if (help.updateKnown) help.UpdatesCard() }) {
            if (!help.updateKnown) help.UpdatesCard()
            HelpCard(help)
        }
        SettingsLook(settings)
    })
    private val files = WindowMenus(window)
    private val search = SearchFeature(window, pickFolder = host::pickFolder, save = { window.save(it as Document) })
    private val edit = EditFeature(window, ::playSearch)
    private val panels = PanelsFeature(window, pickFolder = host::pickFolder, findInFiles = search::findInFolder)

    val help: HelpFeature = HelpFeature(window, openSettings = { settings.open() })

    init {
        val features = listOf<Feature>(files, search, edit, settings, panels, help)
        features.forEach { it.register(window.commands) }
        window.features = features
        search.record = { step, run -> edit.recordSearch(json.encodeToJsonElement(step).jsonObject, run) }
        window.host = host
        settings.addAppearanceListener {
            window.recent.trim()
            features.forEach(Feature::onLook)
        }
    }

    private suspend fun playSearch(step: JsonObject): Boolean {
        val known = try {
            json.decodeFromJsonElement<SearchMacroStep>(step)
        } catch (_: IllegalArgumentException) {
            window.beep() // a step this version doesn't know
            return true
        }
        return search.play(known)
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

    /** True when a part of the app closed something of its own; a macro that plays is stopped before any panel closes. */
    fun onBack(): Boolean = edit.onBack() || window.features.any { it.onBack() }

    fun onKey(event: KeyEvent): Boolean = edit.handleKey(event)

    override fun menus(): List<SubmenuEntry> = listOf(
        SubmenuEntry(text(R.string.menu_file)) { files.fileMenu(panels.fileEntries()) },
        SubmenuEntry(text(R.string.menu_edit)) { edit.editMenu() },
        SubmenuEntry(text(R.string.search_menu)) { search.menu() },
        SubmenuEntry(text(R.string.menu_view)) { settings.viewMenu() + MenuDivider + panels.viewEntries() + MenuDivider + files.viewEntries() },
        SubmenuEntry(text(R.string.menu_encoding)) { files.encodingMenu() },
        SubmenuEntry(text(R.string.menu_language), ::languageMenu),
        SubmenuEntry(text(R.string.menu_settings)) { settings.settingsMenu() + CommandEntry(commandId("showShortcutMapper:")) },
        SubmenuEntry(text(R.string.menu_macro)) { edit.macroMenu() },
        SubmenuEntry(text(R.string.help_menu)) { help.menu() },
    )

    private fun languageMenu() = window.active.let { document -> settings.languageMenu(document.language, document::chooseLanguage) }

    private fun tool(icon: Int, title: Int, action: String, isEnabled: Boolean = true) =
        Tool(icon, title, isEnabled) { window.commands.perform(commandId(action)) }

    @Composable
    override fun tools(isWide: Boolean): List<Tool> = listOf(
        tool(R.drawable.ic_open, R.string.open, "openDocument:"),
        tool(R.drawable.ic_save, R.string.save, "saveDocument:", window.active.isModified || window.active.uri == null),
        tool(R.drawable.ic_undo, R.string.edit_undo, "undo:", window.active.canUndo),
        tool(R.drawable.ic_redo, R.string.edit_redo, "redo:", window.active.canRedo),
        tool(R.drawable.ic_search, R.string.search_menu, "showFindPanel:"),
    )

    @Composable
    override fun Gear() = IconButton(onClick = { settings.open() }) { GearIcon(help.updateKnown) }

    override fun describe(id: String): String? = window.commands.shortcut(id)?.let(ShortcutKeys::describe)

    override fun statusAction(field: StatusField): (() -> Unit)? = when (field) {
        StatusField.POSITION -> ({ window.commands.perform(commandId("showGoTo:")) })
        StatusField.TYPING -> ({
            window.active.view.send(Sci.SCI_EDITTOGGLEOVERTYPE)
            window.active.refresh()
        })
        else -> null
    }

    override fun statusMenu(field: StatusField): Menu? = when (field) {
        StatusField.ENCODING -> Menu(text(R.string.menu_encoding), files::encodingMenu)
        StatusField.LINE_ENDING -> Menu(text(R.string.eol_conversion), files::lineEndingMenu)
        StatusField.LANGUAGE -> Menu(text(R.string.menu_language), ::languageMenu)
        else -> null
    }

    override fun tabMenu(document: Document) = Menu(document.name) { files.tabMenu(document) }

    @Composable
    override fun Cards() = help.FirstScreenCards()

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

    @Composable
    override fun Shield() = edit.macros.PlaybackShield()

    private companion object {
        /** macros.json may come from another platform or a later version. */
        val json = Json { ignoreUnknownKeys = true }
    }
}
