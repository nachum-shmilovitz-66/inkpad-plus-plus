package app.inkpad.panels

import android.view.ViewGroup
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconToggleButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import app.inkpad.R
import app.inkpad.commands.ActionEntry
import app.inkpad.commands.MenuDivider
import app.inkpad.ui.OutlinedAction

@Composable
private fun isWide(): Boolean = LocalConfiguration.current.screenWidthDp >= PanelsFeature.WIDE_DP

/** Panels restored from the last launch, and ones shown in another layout, catch up with the active document. */
@Composable
private fun Follow(feature: PanelsFeature) {
    val document = feature.activeDocument
    LaunchedEffect(feature, document) { feature.onActiveDocument() }
}

@Composable
internal fun PanelsLeftDock(feature: PanelsFeature) {
    if (!isWide() || Panel.WORKSPACE !in feature.visible) return
    Row(Modifier.fillMaxHeight()) {
        Surface(Modifier.width(feature.leftWidth.dp).fillMaxHeight()) { WorkspacePanel(feature) }
        ResizeHandle(Orientation.Horizontal, onDrag = feature::resizeLeft, onDone = feature::saveSizes)
    }
}

@Composable
internal fun PanelsRightDock(feature: PanelsFeature) {
    if (!isWide()) return
    val map = Panel.DOCUMENT_MAP in feature.visible
    val functions = Panel.FUNCTION_LIST in feature.visible
    if (!map && !functions) return
    Follow(feature)
    Row(Modifier.fillMaxHeight()) {
        ResizeHandle(Orientation.Horizontal, onDrag = { feature.resizeRight(-it) }, onDone = feature::saveSizes)
        Surface(Modifier.width(feature.rightWidth.dp).fillMaxHeight()) {
            Column {
                if (map) Box(Modifier.weight(1f)) { MapPanel(feature, slim = false) }
                if (map && functions) HorizontalDivider()
                if (functions) Box(Modifier.weight(1f)) { FunctionListPanel(feature) }
            }
        }
    }
}

@Composable
internal fun PanelsNarrowMap(feature: PanelsFeature) {
    if (isWide() || Panel.DOCUMENT_MAP !in feature.visible) return
    Follow(feature)
    Row(Modifier.fillMaxHeight()) {
        VerticalDivider()
        Surface(Modifier.width(72.dp).fillMaxHeight()) { MapPanel(feature, slim = true) }
    }
}

@Composable
internal fun PanelsBottomDock(feature: PanelsFeature) {
    if (isWide()) return
    val panel = feature.bottomPanel ?: return
    Follow(feature)
    val density = LocalDensity.current
    val window = with(density) { LocalWindowInfo.current.containerSize.height.toDp().value }
    val keyboard = with(density) { WindowInsets.ime.getBottom(this).toDp().value }
    // Half of what the keyboard leaves: the editor keeps the other half.
    val highest = ((window - keyboard) / 2).coerceAtLeast(96f)
    // Typing somewhere else: the text gets the room. The panel stays as it was, only without a height, and comes back after the keyboard.
    var isTypedIn by remember { mutableStateOf(false) }
    val isAway = keyboard > 0 && !isTypedIn
    val room = if (isAway) Modifier.height(0.dp).clipToBounds().clearAndSetSemantics {} else Modifier
    Surface(Modifier.fillMaxWidth().onFocusChanged { isTypedIn = it.hasFocus }.then(room)) {
        Column {
            ResizeHandle(Orientation.Vertical, onDrag = { feature.resizeBottom(-it, highest) }, onDone = feature::saveSizes)
            if (Panel.WORKSPACE in feature.visible && Panel.FUNCTION_LIST in feature.visible) {
                Row(Modifier.fillMaxWidth()) {
                    for (each in listOf(Panel.WORKSPACE, Panel.FUNCTION_LIST)) {
                        val chosen = each == panel
                        Text(
                            stringResource(each.title),
                            Modifier.weight(1f).heightIn(min = 40.dp)
                                .background(if (chosen) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent)
                                .clickable(role = Role.Tab) { feature.show(each) }
                                .semantics { selected = chosen }.padding(horizontal = 8.dp, vertical = 10.dp),
                            maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelLarge,
                        )
                    }
                }
            }
            Box(Modifier.height(feature.bottomHeight.coerceAtMost(highest).dp)) {
                if (panel == Panel.WORKSPACE) WorkspacePanel(feature) else FunctionListPanel(feature)
            }
        }
    }
}

/** A grip between a panel and the editor; a screen reader resizes with its two actions. */
@Composable
private fun ResizeHandle(direction: Orientation, onDrag: (Float) -> Unit, onDone: () -> Unit) {
    val density = LocalDensity.current
    val across = direction == Orientation.Horizontal
    val label = stringResource(R.string.panels_resize)
    val less = stringResource(if (across) R.string.panels_move_left else R.string.panels_move_up)
    val more = stringResource(if (across) R.string.panels_move_right else R.string.panels_move_down)
    fun step(by: Float): Boolean {
        onDrag(by)
        onDone()
        return true
    }
    Box(
        (if (across) Modifier.width(16.dp).fillMaxHeight() else Modifier.fillMaxWidth().height(16.dp))
            .background(MaterialTheme.colorScheme.surfaceContainer)
            .draggable(rememberDraggableState { onDrag(it / density.density) }, direction, onDragStopped = { onDone() })
            .semantics {
                contentDescription = label
                customActions = listOf(CustomAccessibilityAction(less) { step(-32f) }, CustomAccessibilityAction(more) { step(32f) })
            },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            (if (across) Modifier.size(4.dp, 32.dp) else Modifier.size(32.dp, 4.dp))
                .background(MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(2.dp)),
        )
    }
}

/** A panel's title bar: the title, the panel's tools and a close button. */
@Composable
private fun Header(feature: PanelsFeature, panel: Panel, tools: @Composable RowScope.() -> Unit = {}) {
    val title = stringResource(panel.title)
    Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                title, Modifier.weight(1f).semantics { heading() }, style = MaterialTheme.typography.titleSmall, maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            tools()
            CloseButton(feature, panel)
        }
    }
}

@Composable
private fun CloseButton(feature: PanelsFeature, panel: Panel) {
    val label = stringResource(R.string.panels_close, stringResource(panel.title))
    IconButton({ feature.setVisible(panel, false) }) { Icon(painterResource(R.drawable.ic_panels_close), label) }
}

@Composable
private fun Hint(text: String) {
    Text(
        text, Modifier.fillMaxWidth().padding(12.dp), color = MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.bodyMedium,
    )
}

/** Scrolls only when the row is out of sight. */
private suspend fun LazyListState.reveal(row: Int) {
    val shown = layoutInfo.visibleItemsInfo
    val inside = shown.any { it.index == row && it.offset >= 0 && it.offset + it.size <= layoutInfo.viewportEndOffset }
    if (!inside) scrollToItem(row, -layoutInfo.viewportEndOffset / 3)
}

@Composable
private fun FunctionListPanel(feature: PanelsFeature) {
    val model = feature.functionList
    Column(Modifier.fillMaxSize()) {
        Header(feature, Panel.FUNCTION_LIST) {
            IconToggleButton(model.sortAlphabetically, { model.sortAlphabetically = it }) {
                Icon(
                    painterResource(R.drawable.ic_panels_sort), stringResource(R.string.panels_sort),
                    tint = if (model.sortAlphabetically) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            IconButton({ feature.reloadFunctionList() }) {
                Icon(painterResource(R.drawable.ic_panels_reload), stringResource(R.string.panels_reload))
            }
        }
        SearchField(model)
        val rows = model.rows
        if (rows.isEmpty()) {
            Hint(stringResource(if (feature.isParsing) R.string.panels_reading else R.string.panels_no_parser))
        } else if (model.hasNoMatch) {
            Hint(stringResource(R.string.panels_no_match))
        }
        val state = rememberLazyListState()
        val marked = model.marked
        LaunchedEffect(marked) { if (marked != null && marked < rows.size) state.reveal(marked) }
        LazyColumn(Modifier.fillMaxSize(), state) {
            itemsIndexed(rows) { index, row ->
                val fold = if (row.isLeaf) null else stringResource(if (row.isFolded) R.string.panels_collapsed else R.string.panels_expanded)
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 48.dp)
                        .background(if (index == marked) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent)
                        .clickable { feature.activate(row) }
                        .semantics {
                            selected = index == marked
                            if (fold != null) stateDescription = fold
                        }
                        .padding(start = (8 + row.level * 16).dp, end = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val icon = when {
                        row.level == 0 -> R.drawable.ic_panels_file
                        row.isLeaf -> R.drawable.ic_panels_function
                        else -> R.drawable.ic_panels_class
                    }
                    Icon(painterResource(icon), null, Modifier.size(18.dp), MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(
                        row.title.replace("\r\n", " ").replace('\n', ' '), Modifier.padding(start = 8.dp),
                        fontWeight = if (row.isLeaf) null else FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
        }
    }
}

@Composable
private fun SearchField(model: FunctionListModel) {
    val label = stringResource(R.string.panels_search)
    val colour = if (model.hasNoMatch) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface
    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        BasicTextField(
            model.filter, { model.filter = it },
            Modifier.weight(1f).semantics { contentDescription = label },
            singleLine = true,
            textStyle = MaterialTheme.typography.bodyMedium.copy(color = colour),
            cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false),
            decorationBox = { field ->
                Surface(shape = RoundedCornerShape(8.dp), color = MaterialTheme.colorScheme.surfaceContainerHighest) {
                    Box(Modifier.heightIn(min = 48.dp).padding(horizontal = 12.dp), contentAlignment = Alignment.CenterStart) {
                        if (model.filter.isEmpty()) {
                            Text(label, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
                        }
                        field()
                    }
                }
            },
        )
        if (model.filter.isNotEmpty()) {
            IconButton({ model.filter = "" }) { Icon(painterResource(R.drawable.ic_panels_close), stringResource(R.string.panels_clear_search)) }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun WorkspacePanel(feature: PanelsFeature) {
    val model = feature.workspace
    var more by remember { mutableStateOf(false) }
    var menuFor by remember { mutableStateOf<String?>(null) }
    Column(Modifier.fillMaxSize()) {
        Header(feature, Panel.WORKSPACE) {
            IconButton({ feature.openFolder() }) {
                Icon(painterResource(R.drawable.ic_panels_add_folder), stringResource(R.string.panels_add_folder))
            }
            Box {
                IconButton({ more = true }) { Icon(painterResource(R.drawable.ic_panels_more), stringResource(R.string.panels_more)) }
                DropdownMenu(more, onDismissRequest = { more = false }) {
                    fun run(action: () -> Unit) {
                        more = false
                        action()
                    }
                    DropdownMenuItem({ Text(stringResource(R.string.panels_refresh)) }, { run(model::refresh) })
                    DropdownMenuItem({ Text(stringResource(R.string.panels_locate)) }, { run(feature::locateCurrentFile) })
                    DropdownMenuItem({ Text(stringResource(R.string.panels_collapse_all)) }, { run(model::collapseAll) })
                }
            }
        }
        val rows = model.rows
        if (rows.isEmpty()) {
            Hint(stringResource(R.string.panels_no_folder))
            OutlinedAction(stringResource(R.string.panels_add_folder), Modifier.padding(horizontal = 12.dp)) {
                feature.openFolder()
            }
        }
        val state = rememberLazyListState()
        LaunchedEffect(feature.locations) {
            val row = feature.located
            if (row != null && row < model.rows.size) state.reveal(row)
        }
        LazyColumn(Modifier.fillMaxSize(), state) {
            itemsIndexed(rows) { _, row ->
                val indent = Modifier.padding(start = (8 + row.level * 16).dp, end = 8.dp)
                when (row) {
                    is WorkspaceModel.Note -> NoteRow(feature, row, indent)
                    is WorkspaceModel.Item -> Box {
                        val node = row.node
                        val fold = if (!node.isDirectory) null
                        else stringResource(if (row.isExpanded) R.string.panels_expanded else R.string.panels_collapsed)
                        Row(
                            Modifier.fillMaxWidth().heightIn(min = 48.dp)
                                .combinedClickable(onLongClickLabel = stringResource(R.string.panels_more), onLongClick = { menuFor = node.key }) {
                                    feature.activate(node)
                                }
                                .semantics { if (fold != null) stateDescription = fold }
                                .then(indent),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            val icon = when {
                                !node.isDirectory -> R.drawable.ic_panels_file
                                row.isExpanded -> R.drawable.ic_panels_folder_open
                                else -> R.drawable.ic_panels_folder
                            }
                            Icon(painterResource(icon), null, Modifier.size(20.dp), MaterialTheme.colorScheme.onSurfaceVariant)
                            Text(
                                node.name, Modifier.padding(start = 8.dp), fontWeight = if (node.isRoot) FontWeight.SemiBold else null,
                                maxLines = 1, overflow = TextOverflow.MiddleEllipsis, style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                        DropdownMenu(menuFor == node.key, onDismissRequest = { menuFor = null }) {
                            for (entry in feature.menuEntries(node)) {
                                if (entry === MenuDivider) HorizontalDivider()
                                if (entry is ActionEntry) {
                                    DropdownMenuItem({ Text(entry.title) }, {
                                        menuFor = null
                                        entry.run()
                                    })
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun NoteRow(feature: PanelsFeature, note: WorkspaceModel.Note, indent: Modifier) {
    val text = stringResource(
        when (note.kind) {
            WorkspaceModel.Note.Kind.LOADING -> R.string.panels_reading
            WorkspaceModel.Note.Kind.EMPTY -> R.string.panels_empty_folder
            WorkspaceModel.Note.Kind.UNREADABLE -> R.string.panels_unreadable
            WorkspaceModel.Note.Kind.ACCESS_LOST -> R.string.panels_access_lost
            WorkspaceModel.Note.Kind.PARTIAL -> R.string.panels_partial
        },
    )
    Column(Modifier.fillMaxWidth().then(indent).padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        val colour = when (note.kind) {
            WorkspaceModel.Note.Kind.UNREADABLE, WorkspaceModel.Note.Kind.ACCESS_LOST -> MaterialTheme.colorScheme.error
            else -> MaterialTheme.colorScheme.onSurfaceVariant
        }
        Text(text, color = colour, style = MaterialTheme.typography.bodyMedium)
        if (note.kind == WorkspaceModel.Note.Kind.ACCESS_LOST) {
            // Below a root the whole root is chosen again.
            var root = note.node
            while (true) root = root.parent ?: break
            OutlinedAction(stringResource(R.string.panels_choose_again)) { feature.chooseAgain(root) }
        }
    }
}

@Composable
private fun MapPanel(feature: PanelsFeature, slim: Boolean) {
    Column(Modifier.fillMaxSize()) {
        if (slim) {
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) { CloseButton(feature, Panel.DOCUMENT_MAP) }
        } else {
            Header(feature, Panel.DOCUMENT_MAP)
        }
        val map = feature.map ?: return@Column
        val theme = feature.theme
        val band = theme.global("Document map")?.foreground?.let(::themeColour) ?: MaterialTheme.colorScheme.primary
        val label = stringResource(R.string.panels_document_map)
        val up = stringResource(R.string.panels_scroll_up)
        val down = stringResource(R.string.panels_scroll_down)
        val density = LocalDensity.current.density
        Box(Modifier.fillMaxSize()) {
            key(map) {
                AndroidView(
                    factory = { map.view.also { view -> (view.parent as? ViewGroup)?.removeView(view) } },
                    modifier = Modifier.fillMaxSize(),
                )
            }
            // Takes the touches, so that the map itself never gets them.
            Canvas(
                Modifier.fillMaxSize()
                    .pointerInput(map) {
                        awaitEachGesture {
                            val first = awaitFirstDown()
                            first.consume()
                            map.moveEditor(first.position.y / density)
                            while (true) {
                                val change = awaitPointerEvent().changes.firstOrNull { it.id == first.id } ?: break
                                if (!change.pressed) break
                                change.consume()
                                map.moveEditor(change.position.y / density)
                            }
                        }
                    }
                    .pointerInput(map) {
                        awaitPointerEventScope {
                            while (true) {
                                val event = awaitPointerEvent()
                                if (event.type != PointerEventType.Scroll) continue
                                val delta = event.changes.firstOrNull()?.scrollDelta?.y ?: 0f
                                if (delta != 0f) map.scrollEditor(down = delta > 0)
                            }
                        }
                    }
                    .semantics {
                        contentDescription = label
                        customActions = listOf(
                            CustomAccessibilityAction(up) {
                                map.scrollEditor(down = false)
                                true
                            },
                            CustomAccessibilityAction(down) {
                                map.scrollEditor(down = true)
                                true
                            },
                        )
                    },
            ) {
                val shown = map.band ?: return@Canvas
                val top = Offset(0f, shown.top * density)
                val area = Size(size.width, shown.height * density)
                drawRect(band.copy(alpha = 0.25f), top, area)
                drawRect(band.copy(alpha = 0.6f), top, area, style = Stroke(1.dp.toPx()))
            }
        }
    }
}

/** Scintilla's 0xBBGGRR. */
private fun themeColour(bgr: Int): Color = Color(bgr and 0xFF, (bgr shr 8) and 0xFF, (bgr shr 16) and 0xFF)
