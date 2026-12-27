package app.inkpad.settings

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import app.inkpad.R
import app.inkpad.core.scintillaColour
import app.inkpad.ui.ChoiceRow
import app.inkpad.ui.OutlinedAction
import app.inkpad.ui.Page
import app.inkpad.ui.SettingsCard
import app.inkpad.ui.SwitchRow

/**
 * upstream's Preferences, page by page: a scrolling page of cards on a phone; on a wide window the list
 * of pages beside the chosen one. Each control is bound to one setting and applied at once.
 */
@Composable
fun SettingsScreen(
    feature: SettingsFeature,
    category: SettingsCategory,
    extraCards: @Composable ColumnScope.() -> Unit,
    aboutAndHelp: @Composable ColumnScope.() -> Unit,
) {
    feature.revision
    Page(stringResource(R.string.settings_title), onClose = feature::close, scrolls = false) {
        Box(Modifier.fillMaxSize().imePadding()) {
            if (LocalConfiguration.current.screenWidthDp >= 600) {
                TwoColumns(feature, category, extraCards, aboutAndHelp)
            } else {
                Cards(feature, category, extraCards, aboutAndHelp)
            }
        }
    }
}

@Composable
private fun Cards(
    feature: SettingsFeature,
    category: SettingsCategory,
    extraCards: @Composable ColumnScope.() -> Unit,
    aboutAndHelp: @Composable ColumnScope.() -> Unit,
) {
    // The other parts' cards are item 0, then one item per category.
    val state = rememberLazyListState()
    LaunchedEffect(category) { if (category != SettingsCategory.GENERAL) state.scrollToItem(category.ordinal + 1) }
    LazyColumn(Modifier.fillMaxSize().padding(horizontal = 16.dp), state = state) {
        item { Column(verticalArrangement = Arrangement.spacedBy(16.dp), content = extraCards) }
        SettingsCategory.entries.forEach { each ->
            item(key = each) { Column(Modifier.padding(top = 16.dp)) { CategoryCard(feature, each) } }
        }
        item { Column(Modifier.padding(vertical = 16.dp), verticalArrangement = Arrangement.spacedBy(16.dp), content = aboutAndHelp) }
    }
}

@Composable
private fun TwoColumns(
    feature: SettingsFeature,
    category: SettingsCategory,
    extraCards: @Composable ColumnScope.() -> Unit,
    aboutAndHelp: @Composable ColumnScope.() -> Unit,
) {
    var selected by rememberSaveable(category) { mutableStateOf(category) }
    Row(Modifier.fillMaxSize()) {
        Column(Modifier.width(220.dp).fillMaxHeight().verticalScroll(rememberScrollState()).padding(8.dp)) {
            SettingsCategory.entries.forEach { each ->
                val colours = MaterialTheme.colorScheme
                Text(
                    stringResource(each.title),
                    Modifier.fillMaxWidth().background(if (each == selected) colours.secondaryContainer else colours.surfaceContainer)
                        .selectable(each == selected, role = Role.Tab) { selected = each }.heightIn(min = 48.dp).padding(12.dp),
                    color = if (each == selected) colours.onSecondaryContainer else colours.onSurface,
                )
            }
        }
        val scroll = remember(selected) { ScrollState(0) }
        Column(Modifier.weight(1f).fillMaxHeight().verticalScroll(scroll).padding(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            if (selected == SettingsCategory.GENERAL) extraCards()
            CategoryCard(feature, selected)
            if (selected == SettingsCategory.GENERAL) aboutAndHelp()
        }
    }
}

@Composable
private fun CategoryCard(feature: SettingsFeature, category: SettingsCategory) {
    val p = run {
        feature.revision
        feature.preferences.current
    }
    val set: (Preferences.() -> Preferences) -> Unit = { change -> feature.preferences.update { it.change() } }
    SettingsCard(stringResource(category.title)) {
        when (category) {
            SettingsCategory.GENERAL -> General(feature, p, set)
            SettingsCategory.NEW_DOCUMENT -> NewDocument(p, set)
            SettingsCategory.EDITING -> Editing(p, set)
            SettingsCategory.MARGINS -> Margins(p, set)
            SettingsCategory.INDENTATION -> Indentation(feature, p, set)
            SettingsCategory.SEARCHING -> Searching(p, set)
            SettingsCategory.FILE_STATUS -> FileStatus(p, set)
            SettingsCategory.RECENT_FILES ->
                NumberRow(stringResource(R.string.settings_max_recent), p.maxRecentFiles, Preferences.RECENT_FILES) {
                    set { copy(maxRecentFiles = it) }
                }
            SettingsCategory.MISC -> Misc(feature, p, set)
        }
    }
}

private typealias Change = (Preferences.() -> Preferences) -> Unit

/** A choice among values that each have a name. */
@Composable
private fun <T> Choice(title: Int, value: T, choices: List<Pair<T, String>>, enabled: Boolean = true, onChange: (T) -> Unit) {
    ChoiceRow(
        stringResource(title), value, choices.map { it.first }, { each -> choices.firstOrNull { it.first == each }?.second ?: "$each" },
        enabled = enabled, onChange = onChange,
    )
}

@Composable
private fun Toggle(title: Int, isOn: Boolean, enabled: Boolean = true, onChange: (Boolean) -> Unit) =
    SwitchRow(stringResource(title), isOn, enabled = enabled, onChange = onChange)

/** A number with a button on each side. */
@Composable
internal fun NumberRow(title: String, value: Int, range: IntRange, step: Int = 1, enabled: Boolean = true, onChange: (Int) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(title, Modifier.weight(1f).padding(end = 8.dp), style = MaterialTheme.typography.bodyLarge)
        IconButton({ onChange((value - step).coerceIn(range)) }, enabled = enabled && value > range.first) {
            Icon(painterResource(R.drawable.ic_settings_minus), stringResource(R.string.settings_decrease, title))
        }
        Text(value.toString(), Modifier.width(52.dp), textAlign = TextAlign.Center, style = MaterialTheme.typography.bodyLarge)
        IconButton({ onChange((value + step).coerceIn(range)) }, enabled = enabled && value < range.last) {
            Icon(painterResource(R.drawable.ic_settings_plus), stringResource(R.string.settings_increase, title))
        }
    }
}

@Composable
private fun General(feature: SettingsFeature, p: Preferences, set: Change) {
    Choice(
        R.string.settings_app_theme, p.appTheme,
        listOf(
            AppTheme.SYSTEM to stringResource(R.string.settings_theme_system), AppTheme.LIGHT to stringResource(R.string.settings_theme_light),
            AppTheme.DARK to stringResource(R.string.settings_theme_dark),
        ),
    ) { set { copy(appTheme = it) } }
    val free = !feature.configurator.isOpen
    val themes = feature.themes
    Choice(
        R.string.settings_editor_theme, themes.selectedName, themes.available.map { it.name to feature.themeTitle(it.name) }, enabled = free,
    ) { themes.select(it) }
    // As on the Mac the editor theme never changes by itself; a dark app offers a dark one once.
    val dark = p.appTheme == AppTheme.DARK || (p.appTheme == AppTheme.SYSTEM && isSystemInDarkTheme())
    if (dark && !themes.hasPicked && free && isLight(themes.current.global("Default Style")?.background)) {
        OutlinedAction(stringResource(R.string.settings_use_dark_theme)) { themes.select(ThemeManager.DARK_NAME) }
    }
    OutlinedAction(stringResource(R.string.settings_import_theme), enabled = free) { feature.importTheme() }
    if (feature.canDeleteTheme) {
        OutlinedAction(stringResource(R.string.settings_delete_theme), enabled = free) { feature.deleteTheme() }
    }
    OutlinedAction(stringResource(R.string.settings_style_configurator)) { feature.openStyleConfigurator() }
}

/** A theme's background (Scintilla BGR; white when it has none). */
internal fun isLight(bgr: Int?): Boolean {
    val colour = bgr ?: scintillaColour("FFFFFF")!!
    val red = colour and 0xFF
    val green = (colour shr 8) and 0xFF
    val blue = (colour shr 16) and 0xFF
    return red * 299 + green * 587 + blue * 114 > 128_000
}

@Composable
private fun NewDocument(p: Preferences, set: Change) {
    Choice(R.string.settings_line_ending, p.newDocLineEnding, NewDocLineEnding.entries.map { it to it.lineEnding.statusName }) {
        set { copy(newDocLineEnding = it) }
    }
    val encodings = listOf(
        NewDocEncoding.ANSI to "ANSI", NewDocEncoding.UTF8 to "UTF-8",
        NewDocEncoding.UTF8_BOM to stringResource(R.string.settings_utf8_bom),
        NewDocEncoding.UTF16_BE to stringResource(R.string.settings_utf16_be),
        NewDocEncoding.UTF16_LE to stringResource(R.string.settings_utf16_le),
    )
    Choice(R.string.settings_encoding, p.newDocEncoding, encodings) { set { copy(newDocEncoding = it) } }
    Choice(R.string.settings_default_language, p.newDocLanguage, LanguageMenu.sorted.map { it.language to it.title }) {
        set { copy(newDocLanguage = it) }
    }
}

@Composable
private fun Editing(p: Preferences, set: Change) {
    Choice(
        R.string.settings_current_line, p.currentLineIndicator,
        listOf(
            CurrentLineIndicator.NONE to stringResource(R.string.settings_none),
            CurrentLineIndicator.HIGHLIGHT to stringResource(R.string.settings_highlight),
            CurrentLineIndicator.FRAME to stringResource(R.string.settings_frame),
        ),
    ) { set { copy(currentLineIndicator = it) } }
    if (p.currentLineIndicator == CurrentLineIndicator.FRAME) {
        NumberRow(stringResource(R.string.settings_frame_width), p.currentLineFrameWidth, Preferences.FRAME_WIDTHS) {
            set { copy(currentLineFrameWidth = it) }
        }
    }
    val block = stringResource(R.string.settings_caret_block)
    val blockAfter = stringResource(R.string.settings_caret_block_after)
    Choice(R.string.settings_caret_width, p.caretWidth, listOf(0 to "0", 1 to "1", 2 to "2", 3 to "3", 4 to block, 5 to blockAfter)) {
        set { copy(caretWidth = it) }
    }
    NumberRow(stringResource(R.string.settings_blink_rate), p.caretBlinkRate, Preferences.BLINK_RATES, step = 50) {
        set { copy(caretBlinkRate = it) }
    }
    Choice(
        R.string.settings_line_wrap, p.lineWrap,
        listOf(
            LineWrap.DEFAULT to stringResource(R.string.settings_wrap_default), LineWrap.ALIGNED to stringResource(R.string.settings_wrap_aligned),
            LineWrap.INDENT to stringResource(R.string.settings_wrap_indent),
        ),
    ) { set { copy(lineWrap = it) } }
    Choice(R.string.settings_line_spacing, p.lineSpacing, Preferences.LINE_SPACINGS.map { it to it.toString() }) { set { copy(lineSpacing = it) } }
    Toggle(R.string.settings_virtual_space, p.virtualSpace) { set { copy(virtualSpace = it) } }
    Toggle(R.string.settings_scroll_beyond, p.scrollBeyondLastLine) { set { copy(scrollBeyondLastLine = it) } }
    Toggle(R.string.settings_multi_editing, p.multiEditing) { set { copy(multiEditing = it) } }
    Toggle(R.string.settings_eol_rounded, p.eolRounded) { set { copy(eolRounded = it) } }
}

@Composable
private fun Margins(p: Preferences, set: Change) {
    Choice(
        R.string.settings_fold_style, p.foldMarkStyle,
        listOf(
            FoldMarkStyle.SIMPLE to stringResource(R.string.settings_fold_simple),
            FoldMarkStyle.ARROW to stringResource(R.string.settings_fold_arrow),
            FoldMarkStyle.CIRCLE to stringResource(R.string.settings_fold_circle), FoldMarkStyle.BOX to stringResource(R.string.settings_fold_box),
            FoldMarkStyle.NONE to stringResource(R.string.settings_none),
        ),
    ) { set { copy(foldMarkStyle = it) } }
    Toggle(R.string.settings_line_numbers, p.showLineNumbers) { set { copy(showLineNumbers = it) } }
    Toggle(R.string.settings_dynamic_width, p.lineNumberDynamicWidth, enabled = p.showLineNumbers) { set { copy(lineNumberDynamicWidth = it) } }
    Toggle(R.string.settings_bookmark_margin, p.showBookmarkMargin) { set { copy(showBookmarkMargin = it) } }
    // The typed text is kept: parsing it on every key must not rewrite what is being typed.
    var edge by rememberSaveable { mutableStateOf(p.edgeColumns.joinToString(" ")) }
    if (Preferences.parseColumns(edge) != p.edgeColumns) edge = p.edgeColumns.joinToString(" ")
    OutlinedTextField(
        edge,
        {
            edge = it
            set { copy(edgeColumns = Preferences.parseColumns(it)) }
        },
        Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.settings_edge_columns)) }, singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
    )
    Toggle(R.string.settings_edge_background, p.edgeBackgroundMode, enabled = p.edgeColumns.size == 1) { set { copy(edgeBackgroundMode = it) } }
    NumberRow(stringResource(R.string.settings_padding_left), p.paddingLeft, Preferences.PADDINGS) { set { copy(paddingLeft = it) } }
    NumberRow(stringResource(R.string.settings_padding_right), p.paddingRight, Preferences.PADDINGS) { set { copy(paddingRight = it) } }
}

@Composable
private fun Indentation(feature: SettingsFeature, p: Preferences, set: Change) {
    // "" is [Default].
    var language by rememberSaveable { mutableStateOf("") }
    val choices = listOf("" to stringResource(R.string.settings_indent_default)) + LanguageMenu.sorted.drop(1).map { it.language to it.title }
    Choice(R.string.settings_language, language, choices) { language = it }
    val catalog = feature.catalog
    val own = language.isNotEmpty()
    val setting = if (own) p.tabs(language, catalog) else p.defaultTabs
    val usesDefault = own && language !in p.languageTabs
    if (own) {
        Toggle(R.string.settings_use_default, usesDefault) { on ->
            set { copy(languageTabs = if (on) languageTabs - language else languageTabs + (language to setting)) }
        }
    }
    fun change(next: TabSetting) {
        set { if (own) copy(languageTabs = languageTabs + (language to next)) else copy(defaultTabs = next) }
    }
    NumberRow(stringResource(R.string.settings_indent_size), setting.size, Preferences.TAB_SIZES, enabled = !usesDefault) {
        change(setting.copy(size = it))
    }
    Toggle(R.string.settings_spaces, setting.useSpaces, enabled = !usesDefault) { change(setting.copy(useSpaces = it)) }
    Toggle(R.string.settings_backspace_unindents, setting.backspaceUnindent, enabled = !usesDefault) { change(setting.copy(backspaceUnindent = it)) }
}

@Composable
private fun Searching(p: Preferences, set: Change) {
    NumberRow(stringResource(R.string.settings_in_selection), p.inSelectionThreshold, Preferences.IN_SELECTION_THRESHOLDS, step = 16) {
        set { copy(inSelectionThreshold = it) }
    }
    Toggle(R.string.settings_fill_find, p.fillFindWithSelection) { set { copy(fillFindWithSelection = it) } }
    NumberRow(
        stringResource(R.string.settings_fill_max), p.fillFindMaxCharacters, Preferences.FILL_FIND_LENGTHS, step = 64,
        enabled = p.fillFindWithSelection,
    ) { set { copy(fillFindMaxCharacters = it) } }
    Toggle(R.string.settings_word_under_caret, p.selectWordUnderCaret, enabled = p.fillFindWithSelection) { set { copy(selectWordUnderCaret = it) } }
    Toggle(R.string.settings_find_stays, p.findDialogStaysOpen) { set { copy(findDialogStaysOpen = it) } }
    Toggle(R.string.settings_confirm_replace_all, p.confirmReplaceInAllOpened) { set { copy(confirmReplaceInAllOpened = it) } }
    Toggle(R.string.settings_replace_stays, p.replaceStopsWithoutFindingNext) { set { copy(replaceStopsWithoutFindingNext = it) } }
}

@Composable
private fun FileStatus(p: Preferences, set: Change) {
    Toggle(R.string.settings_file_status_enable, p.fileStatusDetection) { set { copy(fileStatusDetection = it) } }
    Toggle(R.string.settings_file_status_silent, p.fileStatusUpdateSilently, enabled = p.fileStatusDetection) {
        set { copy(fileStatusUpdateSilently = it) }
    }
}

@Composable
private fun Misc(feature: SettingsFeature, p: Preferences, set: Change) {
    Toggle(R.string.settings_sql_backslash, p.sqlBackslashEscapes) { set { copy(sqlBackslashEscapes = it) } }
    Toggle(R.string.settings_scale_fonts, p.scaleWindowsFontSizes) { set { copy(scaleWindowsFontSizes = it) } }
    Text(stringResource(R.string.settings_reset_note), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
    OutlinedAction(stringResource(R.string.settings_reset_button)) { feature.resetPreferences() }
}
