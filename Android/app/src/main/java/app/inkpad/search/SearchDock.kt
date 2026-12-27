package app.inkpad.search

import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import app.inkpad.R
import app.inkpad.ui.CheckRow

/** A window at least this wide shows the find and replace fields side by side. */
private const val WIDE_WIDTH_DP = 600

@Composable
private fun keyboardShown(): Boolean = WindowInsets.ime.getBottom(LocalDensity.current) > 0

/** Everything the Search menu docks under the editor: results, incremental search, and the find panel. */
@Composable
fun SearchDock(feature: SearchFeature) {
    val results = feature.results
    val incremental = feature.incremental
    val find = feature.find
    if (!results.isShown && !incremental.isShown && !find.isShown) return
    Surface(Modifier.fillMaxWidth(), color = MaterialTheme.colorScheme.surface) {
        Column {
            if (results.isShown) ResultsPanel(results, isCrowded = find.isShown || incremental.isShown)
            if (incremental.isShown) IncrementalBar(incremental)
            if (find.isShown) FindPanel(find, feature::chooseFolder)
        }
    }
}

// region Fields and buttons

@Composable
private fun DockButton(icon: Int, label: Int, tag: String, enabled: Boolean = true, onClick: () -> Unit) {
    IconButton(onClick, Modifier.size(48.dp).testTag(tag), enabled = enabled) { Icon(painterResource(icon), stringResource(label)) }
}

/** A one-line field of the dock; Return and the keyboard's action key submit, Escape closes. */
@Composable
private fun DockField(
    value: String, label: Int, tag: String, modifier: Modifier = Modifier, focus: FocusRequester? = null, history: List<String> = emptyList(),
    isError: Boolean = false, action: ImeAction = ImeAction.Search, onSubmit: (reversed: Boolean) -> Unit, onClose: () -> Unit,
    onChange: (String) -> Unit,
) {
    var field by remember { mutableStateOf(TextFieldValue(value, TextRange(0, value.length))) }
    // A value set from outside (the selection, the history) comes in selected, so typing replaces it.
    if (field.text != value) field = TextFieldValue(value, TextRange(0, value.length))
    var isHistoryShown by remember { mutableStateOf(false) }
    val colours = MaterialTheme.colorScheme
    val name = stringResource(label)
    Surface(
        modifier.heightIn(min = 48.dp).padding(vertical = 2.dp), shape = RoundedCornerShape(8.dp), color = colours.surface,
        border = BorderStroke(1.dp, if (isError) colours.error else colours.outline),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            var input = Modifier.weight(1f).padding(horizontal = 8.dp).testTag(tag).semantics { contentDescription = name }
                .onPreviewKeyEvent { event ->
                    val isEnter = event.key == Key.Enter || event.key == Key.NumPadEnter
                    if (!isEnter && event.key != Key.Escape) return@onPreviewKeyEvent false
                    if (event.type == KeyEventType.KeyDown) if (isEnter) onSubmit(event.isShiftPressed) else onClose()
                    true
                }
            if (focus != null) input = input.focusRequester(focus)
            BasicTextField(
                field,
                onValueChange = {
                    val changed = it.text != field.text
                    field = it
                    if (changed) onChange(it.text)
                },
                modifier = input,
                singleLine = true,
                textStyle = MaterialTheme.typography.bodyLarge.copy(color = colours.onSurface),
                cursorBrush = SolidColor(colours.primary),
                keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, imeAction = action),
                keyboardActions = KeyboardActions(onSearch = { onSubmit(false) }, onDone = { onSubmit(false) }, onGo = { onSubmit(false) }),
                decorationBox = { inner ->
                    Box(contentAlignment = Alignment.CenterStart) {
                        if (field.text.isEmpty()) {
                            val style = MaterialTheme.typography.bodyLarge
                            Text(name, color = colours.onSurfaceVariant, style = style, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        inner()
                    }
                },
            )
            if (history.isNotEmpty()) {
                Box {
                    IconButton({ isHistoryShown = true }, Modifier.size(40.dp).testTag("$tag.history")) {
                        Icon(painterResource(R.drawable.ic_search_history), stringResource(R.string.search_history, name))
                    }
                    DropdownMenu(isHistoryShown, onDismissRequest = { isHistoryShown = false }) {
                        for (item in history) {
                            DropdownMenuItem(
                                text = { Text(item, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                onClick = {
                                    isHistoryShown = false
                                    onChange(item)
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DockAction(text: Int, tag: String, enabled: Boolean = true, onClick: () -> Unit) {
    TextButton(onClick, Modifier.heightIn(min = 48.dp).testTag(tag), enabled = enabled, shape = RoundedCornerShape(10.dp)) {
        Text(stringResource(text))
    }
}

@Composable
private fun Chip(text: Int, isOn: Boolean, tag: String, onClick: () -> Unit) {
    FilterChip(isOn, onClick, label = { Text(stringResource(text)) }, modifier = Modifier.padding(end = 8.dp).testTag(tag))
}

// endregion
// region Find panel

/**
 * The Find / Replace / Find in Files / Mark panel. The rows always shown hold what is needed to search;
 * the options and further commands open below them and scroll, so the text stays in view above the keyboard.
 */
@Composable
fun FindPanel(model: FindReplaceModel, chooseFolder: () -> Unit) {
    val tab = model.tab
    val isWide = LocalConfiguration.current.screenWidthDp >= WIDE_WIDTH_DP
    val focus = remember { FocusRequester() }
    LaunchedEffect(model.focusRequests) {
        if (model.focusRequests > 0) focus.requestFocus()
    }
    HorizontalDivider()
    Column(Modifier.fillMaxWidth().padding(horizontal = 4.dp).testTag("findPanel")) {
        @Composable
        fun findField(modifier: Modifier) = DockField(
            model.findText, R.string.search_field_find, "find", modifier, focus, model.findHistory.items,
            isError = model.status?.kind == SearchStatusKind.NOT_FOUND,
            onSubmit = model::enterPressed, onClose = model::close,
        ) { model.findText = it }

        @Composable
        fun replaceField(modifier: Modifier) = DockField(
            model.replaceText, R.string.search_field_replace, "replace", modifier, history = model.replaceHistory.items,
            onSubmit = model::enterPressed, onClose = model::close,
        ) { model.replaceText = it }

        @Composable
        fun RowScope.replaceButtons() {
            DockAction(R.string.search_replace, "replaceOne") { model.run(SearchMacroStep.Operation.REPLACE) }
            DockAction(R.string.search_replace_all_short, "replaceAll") { model.run(SearchMacroStep.Operation.REPLACE_ALL) }
        }

        Row(verticalAlignment = Alignment.CenterVertically) {
            findField(Modifier.weight(1f))
            if (tab == FindReplaceModel.Tab.FIND || tab == FindReplaceModel.Tab.REPLACE) {
                DockButton(R.drawable.ic_search_previous, R.string.search_find_previous, "findPrevious") {
                    model.run(SearchMacroStep.Operation.FIND_PREVIOUS)
                }
                DockButton(R.drawable.ic_search_next, R.string.search_find_next, "findNext") { model.run(SearchMacroStep.Operation.FIND_NEXT) }
            }
            if (isWide && tab == FindReplaceModel.Tab.REPLACE) {
                replaceField(Modifier.weight(1f))
                replaceButtons()
            }
            DockButton(
                if (model.isExpanded) R.drawable.ic_search_less else R.drawable.ic_search_options,
                if (model.isExpanded) R.string.search_hide_options else R.string.search_show_options, "options",
            ) { model.isExpanded = !model.isExpanded }
            DockButton(R.drawable.ic_search_close, R.string.close, "closeFind", onClick = model::close)
        }
        when (tab) {
            FindReplaceModel.Tab.REPLACE -> if (!isWide) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    replaceField(Modifier.weight(1f))
                    replaceButtons()
                }
            }
            FindReplaceModel.Tab.MARK -> Row(Modifier.horizontalScroll(rememberScrollState())) {
                DockAction(R.string.search_mark_all, "markAll") { model.run(SearchMacroStep.Operation.MARK_ALL) }
                DockAction(R.string.search_clear_marks, "clearMarks") { model.run(SearchMacroStep.Operation.CLEAR_MARKS) }
                DockAction(R.string.search_copy_marked, "copyMarked", onClick = model::copyMarkedText)
            }
            FindReplaceModel.Tab.FIND_IN_FILES -> Row(verticalAlignment = Alignment.CenterVertically) {
                val folder = model.directory
                TextButton(chooseFolder, Modifier.weight(1f).heightIn(min = 48.dp).testTag("folder"), shape = RoundedCornerShape(10.dp)) {
                    Icon(painterResource(R.drawable.ic_search_folder), null, Modifier.padding(end = 8.dp).size(20.dp))
                    Text(
                        if (folder.isEmpty()) stringResource(R.string.search_choose_folder)
                        else stringResource(R.string.search_in_folder, DocumentsTree.treeName(android.net.Uri.parse(folder))),
                        Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.MiddleEllipsis,
                    )
                }
                DockAction(R.string.search_find_all, "findAllInFiles", !model.isRunning) { model.run(SearchMacroStep.Operation.FIND_IN_FILES) }
            }
            FindReplaceModel.Tab.FIND -> {}
        }
        StatusLine(model)
        if (model.isExpanded) FindOptions(model)
    }
}

@Composable
private fun StatusLine(model: FindReplaceModel) {
    val status = model.status ?: return
    val context = LocalContext.current
    val colours = MaterialTheme.colorScheme
    val colour = when (status.kind) {
        SearchStatusKind.NOT_FOUND -> colours.error
        SearchStatusKind.MESSAGE -> colours.primary
        SearchStatusKind.WRAPPED, SearchStatusKind.WARNING -> colours.tertiary
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        val hint = model.hint?.let { "\n" + context.resolve(it) }.orEmpty()
        Text(
            context.resolve(status.text) + hint,
            Modifier.weight(1f).padding(horizontal = 8.dp, vertical = 2.dp).testTag("findStatus").semantics { liveRegion = LiveRegionMode.Polite },
            color = colour, style = MaterialTheme.typography.bodySmall, maxLines = 3, overflow = TextOverflow.Ellipsis,
        )
        if (model.isRunning) DockAction(R.string.cancel, "cancelSearch", onClick = model::cancelFindInFiles)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FindOptions(model: FindReplaceModel) {
    val tab = model.tab
    val options = model.options
    val inFiles = tab == FindReplaceModel.Tab.FIND_IN_FILES
    // With the keyboard up only a strip is left for the options, which scroll in it.
    val height = if (keyboardShown()) 56 else LocalConfiguration.current.screenHeightDp * 2 / 5
    Column(Modifier.fillMaxWidth().heightIn(max = height.dp).verticalScroll(rememberScrollState()).testTag("findOptions")) {
        if (inFiles) {
            DockField(
                model.replaceText, R.string.search_field_replace, "replace", Modifier.fillMaxWidth(), history = model.replaceHistory.items,
                onSubmit = model::enterPressed, onClose = model::close,
            ) { model.replaceText = it }
            DockField(
                model.filters, R.string.search_field_filters, "filters", Modifier.fillMaxWidth(), history = model.filterHistory.items,
                onSubmit = model::enterPressed, onClose = model::close,
            ) { model.filters = it }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            val commands = when (tab) {
                FindReplaceModel.Tab.FIND -> listOf(
                    R.string.search_count_command to SearchMacroStep.Operation.COUNT,
                    R.string.search_find_all_current to SearchMacroStep.Operation.FIND_ALL_IN_CURRENT,
                    R.string.search_find_all_opened to SearchMacroStep.Operation.FIND_ALL_IN_OPENED,
                )
                FindReplaceModel.Tab.REPLACE -> listOf(R.string.search_replace_all_opened to SearchMacroStep.Operation.REPLACE_ALL_IN_OPENED)
                FindReplaceModel.Tab.FIND_IN_FILES -> listOf(R.string.search_replace_in_files to SearchMacroStep.Operation.REPLACE_IN_FILES)
                FindReplaceModel.Tab.MARK -> emptyList()
            }
            for ((title, operation) in commands) DockAction(title, operation.name, !model.isRunning) { model.run(operation) }
        }
        Row(Modifier.horizontalScroll(rememberScrollState())) {
            Chip(R.string.search_mode_normal, options.mode == SearchMode.NORMAL, "modeNormal") { model.change { it.copy(mode = SearchMode.NORMAL) } }
            Chip(R.string.search_mode_extended, options.mode == SearchMode.EXTENDED, "modeExtended") {
                model.change { it.copy(mode = SearchMode.EXTENDED) }
            }
            Chip(R.string.search_mode_regex, options.mode == SearchMode.REGEX, "modeRegex") { model.change { it.copy(mode = SearchMode.REGEX) } }
        }
        val isRegex = options.mode == SearchMode.REGEX
        FlowRow {
            @Composable
            fun check(title: Int, tag: String, isOn: Boolean, enabled: Boolean = true, change: SearchOptions.(Boolean) -> SearchOptions) =
                CheckRow(stringResource(title), isOn, Modifier.testTag(tag), enabled) { on -> model.change { it.change(on) } }

            check(R.string.search_match_case, "matchCase", options.matchCase) { copy(matchCase = it) }
            check(R.string.search_whole_word, "wholeWord", options.effectiveWholeWord, !isRegex) { copy(wholeWord = it) }
            if (!inFiles) {
                check(R.string.search_wrap_around, "wrapAround", options.wrapAround) { copy(wrapAround = it) }
                check(R.string.search_in_selection, "inSelection", options.inSelection, model.isInSelectionUsable) { copy(inSelection = it) }
            }
            if (tab == FindReplaceModel.Tab.FIND || tab == FindReplaceModel.Tab.REPLACE) {
                check(R.string.search_backward, "backward", options.effectiveBackward, !isRegex) { copy(backward = it) }
            }
            check(R.string.search_dot_newline, "dotNewline", options.effectiveDotMatchesNewline, isRegex) { copy(dotMatchesNewline = it) }
            if (tab == FindReplaceModel.Tab.MARK) {
                check(R.string.search_bookmark_line, "bookmarkLine", options.bookmarkLine) { copy(bookmarkLine = it) }
                check(R.string.search_purge, "purge", options.purge) { copy(purge = it) }
            }
            if (inFiles) {
                check(R.string.search_subfolders, "subfolders", options.inAllSubfolders) { copy(inAllSubfolders = it) }
                check(R.string.search_hidden_folders, "hiddenFolders", options.inHiddenFolders) { copy(inHiddenFolders = it) }
            }
        }
        Row(Modifier.horizontalScroll(rememberScrollState())) {
            val tabs = listOf(
                FindReplaceModel.Tab.FIND to R.string.search_tab_find, FindReplaceModel.Tab.REPLACE to R.string.search_tab_replace,
                FindReplaceModel.Tab.FIND_IN_FILES to R.string.search_tab_files, FindReplaceModel.Tab.MARK to R.string.search_tab_mark,
            )
            for ((each, title) in tabs) Chip(title, tab == each, "tab${each.name}") { model.tab = each }
        }
    }
}

// endregion
// region Incremental search

@Composable
fun IncrementalBar(model: IncrementalModel) {
    val context = LocalContext.current
    val focus = remember { FocusRequester() }
    LaunchedEffect(model.focusRequests) {
        if (model.focusRequests > 0) focus.requestFocus()
    }
    HorizontalDivider()
    Column(Modifier.fillMaxWidth().padding(horizontal = 4.dp).testTag("incrementalBar")) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            DockField(
                model.text, R.string.search_field_incremental, "incremental", Modifier.weight(1f), focus, isError = model.isNotFound,
                onSubmit = { reversed -> if (reversed) model.previous() else model.next() }, onClose = model::close,
                onChange = model::type,
            )
            DockButton(R.drawable.ic_search_previous, R.string.search_find_previous, "incrementalPrevious", onClick = model::previous)
            DockButton(R.drawable.ic_search_next, R.string.search_find_next, "incrementalNext", onClick = model::next)
            DockButton(R.drawable.ic_search_close, R.string.close, "closeIncremental", onClick = model::close)
        }
        Row(Modifier.horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
            Chip(R.string.search_match_case, model.matchCase, "incrementalCase", model::toggleMatchCase)
            Chip(R.string.search_highlight_all, model.highlightAll, "highlightAll", model::toggleHighlightAll)
            Chip(R.string.search_show_count, model.counts, "showCount", model::toggleCounts)
        }
        // On its own line: beside the chips it would be off the side of a phone.
        model.status?.let {
            Text(
                context.resolve(it),
                Modifier.padding(horizontal = 8.dp, vertical = 2.dp).testTag("incrementalStatus").semantics { liveRegion = LiveRegionMode.Polite },
                color = if (model.isNotFound) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

// endregion
// region Results

/** The Search results window: a title bar whose top edge is dragged to size it, and the read-only list below. */
@Composable
fun ResultsPanel(pane: SearchResultsPane, isCrowded: Boolean = false) {
    var isMenuShown by remember { mutableStateOf(false) }
    val screen = LocalConfiguration.current.screenHeightDp
    val maximum = screen * 3 / 5
    val available = when {
        keyboardShown() -> SearchResultsPane.MINIMUM_HEIGHT
        isCrowded -> screen / 4
        else -> maximum
    }
    // New results are there to be read. The panel above them closes and gives the editor the focus, which keeps the
    // keyboard open: it is sent away after that.
    val window = LocalView.current
    LaunchedEffect(pane.searches) {
        if (pane.searches == 0) return@LaunchedEffect
        withFrameNanos {}
        window.context.getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(window.windowToken, 0)
    }
    val density = LocalDensity.current
    val resizeLabel = stringResource(R.string.search_resize_results)
    val taller = stringResource(R.string.search_results_taller)
    val shorter = stringResource(R.string.search_results_shorter)
    HorizontalDivider()
    Column(Modifier.fillMaxWidth().testTag("resultsPanel")) {
        Row(
            Modifier.fillMaxWidth().pointerInput(pane, maximum) {
                var rest = 0f
                detectVerticalDragGestures { _, drag ->
                    rest -= drag / density.density
                    val whole = rest.toInt()
                    rest -= whole
                    if (whole != 0) pane.resizeBy(whole, maximum)
                }
            },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                pane.title,
                Modifier.weight(1f).padding(horizontal = 12.dp).testTag("resultsTitle").semantics {
                    heading()
                    contentDescription = "${pane.title}. $resizeLabel"
                    customActions = listOf(
                        CustomAccessibilityAction(taller) { pane.resizeBy(48, maximum); true },
                        CustomAccessibilityAction(shorter) { pane.resizeBy(-48, maximum); true },
                    )
                },
                style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            DockButton(R.drawable.ic_search_previous, R.string.search_previous_result, "previousResult") { pane.step(false) }
            DockButton(R.drawable.ic_search_next, R.string.search_next_result, "nextResult") { pane.step(true) }
            Box {
                DockButton(R.drawable.ic_more, R.string.more, "resultsMenu") { isMenuShown = true }
                ResultsMenu(pane, isMenuShown) { isMenuShown = false }
            }
            DockButton(R.drawable.ic_search_close, R.string.close, "closeResults") { pane.isShown = false }
        }
        AndroidView(
            factory = {
                pane.view.also { view -> (view.parent as? ViewGroup)?.removeView(view) }
            },
            modifier = Modifier.fillMaxWidth().height(minOf(pane.height, available).dp).testTag("results"),
        )
    }
}

@Composable
private fun ResultsMenu(pane: SearchResultsPane, isShown: Boolean, onClose: () -> Unit) {
    DropdownMenu(isShown, onDismissRequest = onClose) {
        @Composable
        fun item(title: Int, checked: Boolean? = null, action: () -> Unit) = DropdownMenuItem(
            text = { Text(stringResource(title)) },
            trailingIcon = if (checked == true) ({ Icon(painterResource(R.drawable.ic_search_check), stringResource(R.string.search_on)) }) else null,
            onClick = {
                onClose()
                action()
            },
        )
        item(R.string.search_fold_all) { pane.foldAll() }
        item(R.string.search_unfold_all) { pane.unfoldAll() }
        HorizontalDivider()
        item(R.string.search_copy_lines) { pane.copyLines() }
        item(R.string.search_copy_paths) { pane.copyPathnames() }
        item(R.string.search_select_all) { pane.selectAll() }
        item(R.string.search_clear_all) { pane.clearAll() }
        HorizontalDivider()
        item(R.string.search_open_paths) { pane.openPathnames() }
        HorizontalDivider()
        item(R.string.search_word_wrap, pane.wrapLongLines) { pane.wrapLongLines = !pane.wrapLongLines }
        item(R.string.search_purge_every, pane.purgeForEverySearch) { pane.purgeForEverySearch = !pane.purgeForEverySearch }
    }
}

// endregion
// region Go To

@Composable
fun GoToDialog(model: GoToModel) {
    if (!model.isShown) return
    val focus = remember { FocusRequester() }
    val close = { model.isShown = false }
    AlertDialog(
        onDismissRequest = close,
        title = { Text(stringResource(R.string.search_go_to_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Row {
                    Chip(R.string.search_go_line, model.mode == GoTo.Mode.LINE, "goLine") { model.choose(GoTo.Mode.LINE) }
                    Chip(R.string.search_go_offset, model.mode == GoTo.Mode.OFFSET, "goOffset") { model.choose(GoTo.Mode.OFFSET) }
                }
                Text(stringResource(R.string.search_you_are_here, model.current))
                val name = stringResource(R.string.search_you_want)
                Text(name, Modifier.padding(top = 8.dp))
                Surface(shape = RoundedCornerShape(8.dp), border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)) {
                    BasicTextField(
                        model.text, { model.text = it },
                        Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(12.dp).focusRequester(focus).testTag("goTo")
                            .semantics { contentDescription = name },
                        singleLine = true,
                        textStyle = MaterialTheme.typography.bodyLarge.copy(color = MaterialTheme.colorScheme.onSurface),
                        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Go),
                        keyboardActions = KeyboardActions(onGo = { model.go() }),
                    )
                }
                Text(stringResource(R.string.search_no_further, model.maximum), Modifier.padding(top = 8.dp))
                LaunchedEffect(Unit) { focus.requestFocus() }
            }
        },
        confirmButton = { TextButton({ model.go() }, Modifier.testTag("go")) { Text(stringResource(R.string.search_go)) } },
        dismissButton = { TextButton(close) { Text(stringResource(R.string.search_go_nowhere)) } },
    )
}

// endregion
