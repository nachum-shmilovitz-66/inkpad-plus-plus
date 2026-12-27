package app.inkpad.ui

import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import app.inkpad.R
import app.inkpad.app.Document
import app.inkpad.app.EditorWindow
import app.inkpad.app.Question
import app.inkpad.app.StatusTexts
import app.inkpad.commands.SubmenuEntry
import app.inkpad.panels.PanelsFeature
import kotlinx.coroutines.launch

/** A button of the bar. */
class Tool(val icon: Int, val label: Int, val isEnabled: Boolean = true, val run: () -> Unit)

/** What surrounds the documents: filled in by the app from its parts. */
interface Chrome {
    /** The menu bar's menus; on a phone they are in the bar's More button. */
    fun menus(): List<SubmenuEntry>

    /** The bar's buttons, the most used first. */
    @Composable
    fun tools(isWide: Boolean): List<Tool>

    /** The gear, with its dot while an update is known. */
    @Composable
    fun Gear()

    /** A shortcut as the menus show it. */
    fun describe(id: String): String?

    /** What a tap on a text of the status bar does at once; null when it has a menu. */
    fun statusAction(field: StatusField): (() -> Unit)?

    /** The menu behind a text of the status bar, or null. */
    fun statusMenu(field: StatusField): Menu?
    fun tabMenu(document: Document): Menu

    @Composable
    fun Cards()

    @Composable
    fun LeftDock()

    @Composable
    fun RightDock()

    @Composable
    fun NarrowMap()

    @Composable
    fun BottomDock(isWide: Boolean)

    @Composable
    fun Overlays()

    /** Over the window while the app is busy with something that must not be disturbed. */
    @Composable
    fun Shield()
}

enum class StatusField { LANGUAGE, POSITION, LENGTH, LINE_ENDING, ENCODING, TYPING }

@Composable
fun InkpadTheme(isDark: Boolean, content: @Composable () -> Unit) {
    val colours = if (isDark) {
        darkColorScheme(primary = Color(0xFF8AB4F8), surface = Color(0xFF1C1B1F))
    } else {
        lightColorScheme(primary = Color(0xFF1F5FBF), surface = Color(0xFFFFFFFF))
    }
    MaterialTheme(colorScheme = colours, content = content)
}

/** From this width on the window has a menu bar, docks at its sides and two views next to each other. */
const val WIDE = PanelsFeature.WIDE_DP
private val TWO_COLUMNS: Dp = 600.dp

/** With the keyboard open on a phone held sideways, little is left: the text gets all of it. */
private val VERY_LOW: Dp = 260.dp

@Composable
fun EditorScreen(window: EditorWindow, chrome: Chrome) {
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surfaceContainer) {
        Box(Modifier.windowInsetsPadding(WindowInsets.safeDrawing)) {
            val isWide = LocalConfiguration.current.screenWidthDp >= WIDE
            val isLow = isVeryLow()
            Column {
                if (!isLow) EditorBar(window, chrome, isWide)
                Box(Modifier.fillMaxWidth().height(2.dp)) { if (window.isBusy) LinearProgressIndicator(Modifier.fillMaxWidth()) else HorizontalDivider() }
                // What they say can wait until the keyboard is gone: while typing the text needs the room.
                if (!isLow && WindowInsets.ime.getBottom(LocalDensity.current) == 0) chrome.Cards()
                Row(Modifier.fillMaxWidth().weight(1f)) {
                    if (isWide) chrome.LeftDock()
                    Views(window, chrome, isLow, Modifier.weight(1f).fillMaxHeight())
                    if (isWide) chrome.RightDock() else if (!isLow) chrome.NarrowMap()
                }
                chrome.BottomDock(isWide)
                if (!isLow) StatusBar(window, chrome, isWide)
            }
            chrome.Shield()
        }
    }
    chrome.Overlays()
    window.questions.firstOrNull()?.let { QuestionDialog(it) { choice -> window.answer(it, choice) } }
}

@Composable
private fun EditorBar(window: EditorWindow, chrome: Chrome, isWide: Boolean) {
    var menu: Menu? by remember { mutableStateOf(null) }
    val close = { menu = null }
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
        if (isWide) {
            Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()).padding(start = 4.dp).testTag("menuBar")) {
                for (entry in remember { chrome.menus() }) {
                    MenuAnchor(menu.takeIf { it?.title == entry.title }?.let { Menu(null, it.entries) }, true, window.commands, chrome::describe, close) {
                        TextButton(onClick = { menu = Menu(entry.title, entry.entries) }) { Text(entry.title, color = MaterialTheme.colorScheme.onSurface) }
                    }
                }
            }
            BarButtons(chrome.tools(true))
            chrome.Gear()
        } else {
            Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()), Arrangement.SpaceBetween) { BarButtons(chrome.tools(false)) }
            chrome.Gear()
            MenuAnchor(menu, false, window.commands, chrome::describe, close) {
                IconButton(onClick = { menu = Menu(null) { chrome.menus() } }) { Icon(painterResource(R.drawable.ic_more), stringResource(R.string.more)) }
            }
        }
    }
}

@Composable
private fun RowScope.BarButtons(tools: List<Tool>) {
    for (tool in tools) IconButton(tool.run, enabled = tool.isEnabled) { Icon(painterResource(tool.icon), stringResource(tool.label)) }
}

/**
 * Whether little height is left. Not with BoxWithConstraints: its content is composed while Android measures the window,
 * and Compose fails when a view with the focus goes away in that moment.
 */
@Composable
private fun isVeryLow(): Boolean {
    val height = LocalWindowInfo.current.containerSize.height
    val density = LocalDensity.current
    val taken = WindowInsets.safeDrawing
    val isLow by remember(height, density, taken) {
        derivedStateOf { with(density) { (height - taken.getTop(this) - taken.getBottom(this)).toDp() < VERY_LOW } }
    }
    return isLow
}

/**
 * The one or two views: next to each other when there is room, else one above the other. Both arrangements have the same
 * content, so turning the device leaves the editors where they are.
 */
@Composable
private fun Views(window: EditorWindow, chrome: Chrome, isLow: Boolean, modifier: Modifier) {
    // In a very low window only the view with the focus is of use.
    val shown = window.panes.indices.filter { !window.panes[it].tabs.isEmpty && (!isLow || it == window.activeView) }
    val line = MaterialTheme.colorScheme.outlineVariant
    Layout(
        content = {
            for (view in shown) key(view) { DocumentView(window, chrome, view, isLow, Modifier.fillMaxSize()) }
            if (shown.size > 1) Box(Modifier.fillMaxSize().background(line))
        },
        modifier = modifier,
    ) { parts, room ->
        val (width, height) = room.maxWidth to room.maxHeight
        val views = shown.size.coerceAtLeast(1)
        val besideEachOther = width >= TWO_COLUMNS.roundToPx()
        val gap = if (views > 1) 1.dp.roundToPx() else 0
        val each = (((if (besideEachOther) width else height) - gap * (views - 1)) / views).coerceAtLeast(0)
        val placed = parts.mapIndexed { index, part ->
            val along = if (index < shown.size) each else gap
            part.measure(if (besideEachOther) Constraints.fixed(along, height) else Constraints.fixed(width, along))
        }
        layout(width, height) {
            placed.forEachIndexed { index, part ->
                val at = if (index < shown.size) index * (each + gap) else each
                if (besideEachOther) part.placeRelative(at, 0) else part.placeRelative(0, at)
            }
        }
    }
}

@Composable
private fun DocumentView(window: EditorWindow, chrome: Chrome, view: Int, isLow: Boolean, modifier: Modifier) {
    val tabs = window.panes[view].tabs
    var menu: Menu? by remember { mutableStateOf(null) }
    Column(modifier) {
        if (!isLow) {
            Box {
                TabStrip(
                    tabs.items, tabs.activeIndex, hasFocus = view == window.activeView || !window.isSplit,
                    TabActions(
                        select = { window.select(view, it) }, close = { document -> window.scope.launch { window.close(document) } },
                        move = { from, to -> window.moveTab(view, from, to) }, menu = { menu = chrome.tabMenu(it) },
                    ),
                )
                menu?.let { MenuSheet(it, window.commands, chrome::describe) { menu = null } }
            }
        }
        val editor = tabs.active?.view ?: return@Column
        AndroidView(factory = ::EditorHolder, update = { it.show(editor, view == window.activeView) }, onRelease = EditorHolder::removeAllViews, modifier = Modifier.fillMaxWidth().weight(1f).keepsFocus())
    }
}

/** Android takes the focus from a view without a size, which the editor is for a moment when the device is turned: it stays a pixel high. */
private fun Modifier.keepsFocus() = layout { editor, room ->
    val placed = editor.measure(Constraints.fixed(room.maxWidth.coerceAtLeast(1), room.maxHeight.coerceAtLeast(1)))
    layout(room.maxWidth, room.maxHeight) { placed.place(0, 0) }
}

/** Holds the editor of a view's active tab. */
private class EditorHolder(context: Context) : FrameLayout(context) {
    /**
     * The editor that becomes the active one takes the focus from the other view's. A field keeps it, but Android gives the
     * first button of a new window the focus, which is then the whole Compose view's: that is nobody's.
     */
    private fun mayTakeFocus(isNew: Boolean): Boolean {
        val focused = rootView.findFocus() ?: return isNew
        return focused.parent is EditorHolder || isNew && generateSequence(parent) { it.parent }.any { it === focused }
    }

    fun show(editor: View, isActive: Boolean) {
        if (editor.parent === this) return
        // The new editor takes the focus before the old one goes, so that the keyboard stays open.
        val old = getChildAt(0)
        val hadFocus = old?.isFocused == true
        (editor.parent as? ViewGroup)?.removeView(editor)
        addView(editor, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        // Otherwise once it is on the screen.
        if (hadFocus) editor.requestFocus() else if (isActive) post { if (editor.parent === this && mayTakeFocus(old == null)) editor.requestFocus() }
        if (old != null) removeView(old)
    }
}

/** The desktop's status bar; on a narrow phone it scrolls sideways instead of cutting its texts. */
@Composable
private fun StatusBar(window: EditorWindow, chrome: Chrome, isWide: Boolean) {
    HorizontalDivider()
    val message = window.statusLine
    if (message != null) {
        Text(
            message, Modifier.fillMaxWidth().heightIn(min = 32.dp).padding(horizontal = 12.dp, vertical = 6.dp).testTag("status.message")
                .semantics { liveRegion = LiveRegionMode.Polite },
            style = MaterialTheme.typography.bodySmall, maxLines = 2,
        )
        return
    }
    val status = window.active.status
    val texts = listOf(
        StatusField.LANGUAGE to status.language,
        StatusField.POSITION to stringResource(R.string.status_position, status.line, status.column, status.position),
        StatusField.LENGTH to stringResource(R.string.status_length, status.length, status.lines),
        StatusField.LINE_ENDING to status.lineEnding,
        StatusField.ENCODING to status.encoding,
        StatusField.TYPING to typing(status),
    )
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        for ((field, text) in texts) StatusText(text, field, window, chrome, isWide)
    }
}

@Composable
private fun typing(status: StatusTexts) = stringResource(if (status.overtype) R.string.status_overtype else R.string.status_insert)

@Composable
private fun StatusText(text: String, field: StatusField, window: EditorWindow, chrome: Chrome, isWide: Boolean) {
    var menu: Menu? by remember { mutableStateOf(null) }
    val opens = field != StatusField.LENGTH
    MenuAnchor(menu, isWide, window.commands, chrome::describe, { menu = null }) {
        Text(
            text,
            Modifier.then(if (opens) Modifier.clickable(role = Role.Button) {
                    val action = chrome.statusAction(field)
                    if (action != null) action() else menu = chrome.statusMenu(field)
                } else Modifier)
                .heightIn(min = 32.dp).padding(horizontal = 8.dp, vertical = 7.dp).testTag("status.${field.name}"),
            color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall, maxLines = 1, softWrap = false,
        )
    }
}

@Composable
private fun QuestionDialog(question: Question, onAnswer: (Int) -> Unit) {
    val last = question.buttons.lastIndex
    AlertDialog(
        onDismissRequest = { onAnswer(last) },
        title = { Text(question.title) },
        text = { Text(question.text) },
        confirmButton = { TextButton(onClick = { onAnswer(0) }) { Text(question.buttons.first()) } },
        dismissButton = if (last == 0) null else ({
            Row {
                for (index in last downTo 1) TextButton(onClick = { onAnswer(index) }) { Text(question.buttons[index]) }
            }
        }),
    )
}
