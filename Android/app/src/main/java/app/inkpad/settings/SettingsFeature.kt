package app.inkpad.settings

import android.net.Uri
import android.provider.OpenableColumns
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.inkpad.R
import app.inkpad.app.Feature
import app.inkpad.app.Workbench
import app.inkpad.commands.ActionEntry
import app.inkpad.commands.CommandEntry
import app.inkpad.commands.CommandRegistry
import app.inkpad.commands.MenuDivider
import app.inkpad.commands.MenuEntry
import app.inkpad.commands.Shortcut
import app.inkpad.commands.SubmenuEntry
import app.inkpad.commands.commandId
import app.inkpad.core.SafeXml
import app.inkpad.engine.EditorStyler
import app.inkpad.engine.ScintillaView
import app.inkpad.generated.LanguageInfo
import app.inkpad.generated.Sci
import java.io.ByteArrayOutputStream
import java.io.IOException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The Settings page's parts, in the order they are shown. */
enum class SettingsCategory(val title: Int) {
    GENERAL(R.string.settings_general),
    NEW_DOCUMENT(R.string.settings_new_document),
    EDITING(R.string.settings_editing),
    MARGINS(R.string.settings_margins),
    INDENTATION(R.string.settings_indentation),
    SEARCHING(R.string.settings_searching),
    FILE_STATUS(R.string.settings_file_status),
    RECENT_FILES(R.string.settings_recent_files),
    MISC(R.string.settings_misc),
}

/**
 * Settings (A4): the Preferences, themes, the Style Configurator, the View and Language menus.
 * Themes and preferences apply to every open document at once.
 *
 * The window's own editors are painted with [configure] once and [style] after that.
 */
class SettingsFeature(
    private val bench: Workbench,
    /** Shows Android's file picker for a theme file and hands back what was picked, or null. */
    private val pickThemeFile: ((Uri?) -> Unit) -> Unit = { it(null) },
    /** Cards of other parts at the top of the Settings page (Updates) and at its end (About, Help). */
    private val extraCards: @Composable ColumnScope.() -> Unit = {},
    private val aboutAndHelp: @Composable ColumnScope.() -> Unit = {},
) : Feature {
    val preferences = PreferenceStore(bench.values)
    val themes = ThemeManager(bench.values, bench.folder, bench.data)
    val styler = EditorStyler(bench.data.catalog, { preferences.current }, { GlobalOverride.load(bench.values) })
    val configurator = StyleConfiguratorModel(themes, bench.values, bench.data.catalog)

    internal val catalog get() = bench.data.catalog
    private val listeners = mutableListOf<() -> Unit>()

    /** Rises with every change of a setting or theme; what reads it in a composition is drawn again. */
    var revision by mutableIntStateOf(0)
        private set
    var configuratorRevision by mutableIntStateOf(0)
        private set

    /** The Settings page's open category; null while the page is closed. */
    var page: SettingsCategory? by mutableStateOf(null)
        private set

    val appTheme: AppTheme
        get() {
            revision
            return preferences.current.appTheme
        }

    init {
        preferences.addListener(::applyEverywhere)
        themes.addListener(::applyEverywhere)
        configurator.onChange = { configuratorRevision++ }
    }

    /** Hears of every change of a theme or setting, after the editors were repainted (panels, the app's colours). */
    fun addAppearanceListener(listener: () -> Unit) {
        listeners += listener
    }

    /** A new editor: what does not depend on the language. */
    fun configure(view: ScintillaView) = styler.configure(view)

    fun style(language: LanguageInfo, view: ScintillaView) = styler.apply(language, themes.current, view)

    fun applyEverywhere() {
        bench.allDocuments.forEach { style(it.language, it.view) }
        revision++
        listeners.forEach { it() }
    }

    // region Commands and menus

    override fun register(commands: CommandRegistry) {
        val view = R.string.settings_view_menu
        commands.register("toggleShowAllCharacters:", R.string.settings_show_all_characters, view) { toggleShowAllCharacters() }
        commands.register("toggleWordWrap:", R.string.settings_word_wrap, view) { toggleWordWrap() }
        commands.register("zoomInText:", R.string.settings_zoom_in, view, Shortcut.ctrl("+")) { zoom(Sci.SCI_ZOOMIN) }
        commands.register("zoomInText:", R.string.settings_zoom_in_equals, view, Shortcut.ctrl("="), tag = 1) { zoom(Sci.SCI_ZOOMIN) }
        commands.register("zoomOutText:", R.string.settings_zoom_out, view, Shortcut.ctrl("-")) { zoom(Sci.SCI_ZOOMOUT) }
        commands.register("restoreTextZoom:", R.string.settings_zoom_restore, view, Shortcut.ctrl("/")) {
            bench.active.view.send(Sci.SCI_SETZOOM, 0)
        }
        val settings = R.string.settings_menu
        commands.register("showStyleConfigurator:", R.string.settings_style_configurator, settings) { openStyleConfigurator() }
        commands.register("showPreferences:", R.string.settings_open, settings) { open() }
    }

    private fun zoom(message: Int) {
        bench.active.view.send(message)
    }

    private val showsAllCharacters: Boolean get() = bench.active.view.send(Sci.SCI_GETVIEWWS) != Sci.SCWS_INVISIBLE.toLong()
    private val wrapsWords: Boolean get() = bench.active.view.send(Sci.SCI_GETWRAPMODE) != Sci.SC_WRAP_NONE.toLong()

    fun toggleShowAllCharacters() {
        val editor = bench.active.view
        val on = !showsAllCharacters
        editor.send(Sci.SCI_SETVIEWWS, (if (on) Sci.SCWS_VISIBLEALWAYS else Sci.SCWS_INVISIBLE).toLong())
        editor.send(Sci.SCI_SETVIEWEOL, if (on) 1L else 0L)
    }

    fun toggleWordWrap() {
        bench.active.view.send(Sci.SCI_SETWRAPMODE, (if (wrapsWords) Sci.SC_WRAP_NONE else Sci.SC_WRAP_WORD).toLong())
    }

    fun viewMenu(): List<MenuEntry> = listOf(
        CommandEntry(commandId("toggleShowAllCharacters:"), isOn = showsAllCharacters),
        CommandEntry(commandId("toggleWordWrap:"), isOn = wrapsWords),
        MenuDivider,
        CommandEntry(commandId("zoomInText:")),
        CommandEntry(commandId("zoomOutText:")),
        CommandEntry(commandId("restoreTextZoom:")),
    )

    fun settingsMenu(): List<MenuEntry> = listOf(
        SubmenuEntry(bench.context.getString(R.string.settings_theme)) { themeMenu() },
        CommandEntry(commandId("showStyleConfigurator:")),
        CommandEntry(commandId("showPreferences:")),
    )

    private fun themeMenu(): List<MenuEntry> {
        // The Style Configurator owns the theme while it is open.
        val free = !configurator.isOpen
        val selected = themes.selectedName
        return themes.available.map { entry ->
            ActionEntry(themeTitle(entry.name), isEnabled = free, isOn = entry.name == selected) { themes.select(entry.name) }
        } + MenuDivider + ActionEntry(bench.context.getString(R.string.settings_import_theme), isEnabled = free) { importTheme() } +
            ActionEntry(bench.context.getString(R.string.settings_delete_theme), isEnabled = free && canDeleteTheme) { deleteTheme() }
    }

    /** [current] is checked; [choose] is for the active document. */
    fun languageMenu(current: LanguageInfo, choose: (LanguageInfo) -> Unit): List<MenuEntry> =
        LanguageMenu.entries(current.name) { name -> bench.data.catalog.language(name)?.let(choose) }

    fun themeTitle(name: String): String =
        if (name == ThemeManager.DEFAULT_NAME) bench.context.getString(R.string.settings_default_theme) else name

    // endregion
    // region Themes

    val canDeleteTheme: Boolean get() = themes.available.any { it.name == themes.selectedName && it.isUser }

    fun deleteTheme() {
        val name = themes.selectedName
        val context = bench.context
        bench.ask(
            context.getString(R.string.settings_delete_theme_title), context.getString(R.string.settings_delete_theme_text, name),
            listOf(context.getString(R.string.settings_delete), context.getString(R.string.cancel)),
        ) { answer ->
            if (answer == 0 && !themes.delete(name)) {
                bench.showMessage(context.getString(R.string.settings_delete_theme_title), context.getString(R.string.settings_delete_failed, name))
            }
        }
    }

    fun importTheme() {
        pickThemeFile { uri -> if (uri != null) bench.scope.launch { importTheme(uri) } }
    }

    /** Copies the picked theme file into the app and chooses it. */
    suspend fun importTheme(uri: Uri) {
        val result = withContext(bench.io) {
            try {
                val (name, data) = read(uri)
                themes.importTheme(name, data)
            } catch (_: IOException) {
                null
            } catch (_: RuntimeException) {   // the other app's own fault can be any of them
                null
            }
        }
        val error = when (result) {
            is ImportResult.Imported -> {
                themes.reload()
                if (!configurator.isOpen) themes.select(result.name)
                bench.showStatus(bench.context.getString(R.string.settings_theme_imported, result.name))
                return
            }
            ImportResult.TooLarge -> R.string.settings_import_too_large
            ImportResult.NotATheme -> R.string.settings_import_not_theme
            ImportResult.NotWritten -> R.string.settings_import_not_written
            null -> R.string.settings_import_unreadable
        }
        bench.showMessage(bench.context.getString(R.string.settings_import_failed), bench.context.getString(error))
    }

    /** The picked file's name and at most one byte more than a theme may have. */
    private fun read(uri: Uri): Pair<String, ByteArray> {
        val resolver = bench.context.contentResolver
        var name: String? = null
        if (uri.scheme == "content") {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst() && !it.isNull(0)) name = it.getString(0)
            }
        }
        val out = ByteArrayOutputStream()
        (resolver.openInputStream(uri) ?: throw IOException("no stream")).use { input ->
            val buffer = ByteArray(16 * 1024)
            while (out.size() <= SafeXml.MAXIMUM_SIZE) {
                val count = input.read(buffer)
                if (count < 0) break
                out.write(buffer, 0, count)
            }
        }
        return (name ?: uri.lastPathSegment.orEmpty()) to out.toByteArray()
    }

    // endregion
    // region Pages

    fun open(category: SettingsCategory? = null) {
        page = category ?: SettingsCategory.GENERAL
    }

    fun close() {
        page = null
    }

    fun resetPreferences() {
        val context = bench.context
        bench.ask(
            context.getString(R.string.settings_reset_title), context.getString(R.string.settings_reset_text),
            listOf(context.getString(R.string.settings_reset), context.getString(R.string.cancel)),
        ) { if (it == 0) preferences.reset() }
    }

    fun openStyleConfigurator() {
        close()
        if (!configurator.open()) {
            val context = bench.context
            bench.showMessage(context.getString(R.string.settings_style_title), context.getString(R.string.settings_theme_unreadable))
        }
    }

    fun saveStyles() {
        if (!configurator.saveAndClose()) styleSaveFailed()
    }

    private fun styleSaveFailed() {
        val context = bench.context
        bench.showMessage(context.getString(R.string.settings_style_title), context.getString(R.string.settings_theme_not_saved))
    }

    /** Another theme in the Style Configurator: unsaved edits are asked about first. */
    fun switchStyleTheme(name: String) {
        if (!configurator.needsSaveQuestion(name)) {
            if (!configurator.switchTheme(name, saveCurrent = false)) styleSaveFailed()
            return
        }
        val context = bench.context
        bench.ask(
            context.getString(R.string.settings_save_theme_title),
            context.getString(R.string.settings_save_theme_text, themeTitle(configurator.themeName)),
            listOf(context.getString(R.string.save), context.getString(R.string.dont_save), context.getString(R.string.cancel)),
        ) { answer ->
            if (answer < 2 && !configurator.switchTheme(name, saveCurrent = answer == 0)) styleSaveFailed()
        }
    }

    override val takesBack: Boolean
        get() {
            configuratorRevision
            return page != null || configurator.isOpen
        }

    override fun onBack(): Boolean {
        if (page != null) {
            close()
            return true
        }
        if (!configurator.isOpen) return false
        // Back is easy to press by accident: edits are not thrown away without a question. Cancel is explicit.
        if (!configurator.isDirty) {
            configurator.cancel()
            return true
        }
        val context = bench.context
        bench.ask(
            context.getString(R.string.settings_discard_title), context.getString(R.string.settings_discard_text),
            listOf(context.getString(R.string.settings_discard), context.getString(R.string.settings_keep_editing)),
        ) { if (it == 0) configurator.cancel() }
        return true
    }

    override fun onActiveDocument() {
        revision++
    }

    @Composable
    override fun Overlays() {
        val category = page ?: return
        SettingsScreen(this, category, extraCards, aboutAndHelp)
    }

    @Composable
    override fun BottomDock() {
        configuratorRevision
        if (configurator.isOpen) StyleConfiguratorPanel(this)
    }

    // endregion
}
