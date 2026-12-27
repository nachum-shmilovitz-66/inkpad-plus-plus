package app.inkpad.panels

import android.content.ClipData
import android.content.ClipboardManager
import android.net.Uri
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.net.toUri
import app.inkpad.R
import app.inkpad.app.Feature
import app.inkpad.app.OpenDocument
import app.inkpad.app.Workbench
import app.inkpad.app.bool
import app.inkpad.app.int
import app.inkpad.commands.CommandEntry
import app.inkpad.commands.CommandRegistry
import app.inkpad.commands.MenuDivider
import app.inkpad.commands.MenuEntry
import app.inkpad.commands.ActionEntry
import app.inkpad.commands.commandId
import app.inkpad.core.StyleTheme
import app.inkpad.engine.EditorNotification
import app.inkpad.generated.Sci
import java.util.WeakHashMap
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The docked panels, with the key their visibility is remembered under. */
enum class Panel(val key: String, val title: Int) {
    WORKSPACE("WorkspaceVisible", R.string.panels_workspace),
    DOCUMENT_MAP("DocumentMapVisible", R.string.panels_document_map),
    FUNCTION_LIST("FunctionListVisible", R.string.panels_function_list),
}

/**
 * Folder as Workspace, Document Map and Function List. In a wide window the workspace docks on the
 * left ([LeftDock]) and the other two on the right ([RightDock]); in a narrow one the workspace and
 * the Function List share the place under the editor ([BottomDock]) and the map is a slim column
 * ([NarrowMap]). Each of the four shows nothing in a window of the other kind.
 */
class PanelsFeature(
    private val bench: Workbench,
    private val pickFolder: (onPicked: (Uri) -> Unit) -> Unit,
    /** Searches a folder of the workspace; without it the menu has no Find in Files. */
    private val findInFiles: ((Uri) -> Unit)? = null,
    files: WorkspaceFiles = SafWorkspaceFiles(bench.context.contentResolver),
    private val parser: (language: String) -> FunctionParserDefinition? = FunctionParsers(bench.context.assets)::forLanguage,
    /** How long typing has to pause before the functions are read again. */
    private val parseDelayMillis: Long = 1000,
    private val isNarrow: () -> Boolean = { bench.context.resources.configuration.screenWidthDp < WIDE_DP },
    private val copy: (String) -> Unit = { text ->
        bench.context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(null, text))
    },
) : Feature {
    val workspace = WorkspaceModel(bench.values, files, bench.scope, bench.io)
    val functionList = FunctionListModel()

    var visible: Set<Panel> by mutableStateOf(
        Panel.entries.filter { bench.values.bool(it.key, false) && (it != Panel.WORKSPACE || !workspace.isEmpty) }.toSet(),
    )
        private set

    /** Of the two panels under the editor in a narrow window, the one asked for last. */
    private var front by mutableStateOf(Panel.FUNCTION_LIST)

    var map: DocumentMap? by mutableStateOf(null)
        private set

    var leftWidth by mutableFloatStateOf(bench.values.int(LEFT_WIDTH, SIDE_WIDTH).toFloat())
        private set
    var rightWidth by mutableFloatStateOf(bench.values.int(RIGHT_WIDTH, SIDE_WIDTH).toFloat())
        private set
    var bottomHeight by mutableFloatStateOf(bench.values.int(BOTTOM_HEIGHT, DEFAULT_BOTTOM_HEIGHT).toFloat())
        private set

    /** The row Locate Current File found, for the tree to scroll to; [locations] counts the requests. */
    var located: Int? = null
        private set
    var locations by mutableStateOf(0)
        private set

    /** What the Function List shows or is reading. */
    private class Parsed(val document: OpenDocument, val language: String, val name: String, val pointer: Long)

    private var parsed: Parsed? = null
    private var parsing: Job? = null
    var isParsing by mutableStateOf(false)
        private set

    /** What a parse had found when the engine gave a search up. */
    private class GivenUp(val language: String, val entries: List<FunctionEntry>) {
        var textChanged = false
    }

    /** Reading such a text holds the main thread for a second or more, so it isn't read again until it changes. */
    private val givenUp = WeakHashMap<OpenDocument, GivenUp>()

    // region Commands and menus

    override fun register(commands: CommandRegistry) {
        commands.register("openFolderAsWorkspace:", R.string.panels_open_folder, R.string.panels_category_file) { openFolder() }
        commands.register("toggleWorkspace:", R.string.panels_workspace, R.string.panels_category_view) { toggle(Panel.WORKSPACE) }
        commands.register("toggleDocumentMap:", R.string.panels_document_map, R.string.panels_category_view) { toggle(Panel.DOCUMENT_MAP) }
        commands.register("toggleFunctionList:", R.string.panels_function_list, R.string.panels_category_view) { toggle(Panel.FUNCTION_LIST) }
    }

    fun fileEntries(): List<MenuEntry> = listOf(CommandEntry(commandId("openFolderAsWorkspace:")))

    fun viewEntries(): List<MenuEntry> = listOf(
        CommandEntry(commandId("toggleWorkspace:"), isOn = Panel.WORKSPACE in visible),
        CommandEntry(commandId("toggleDocumentMap:"), isOn = Panel.DOCUMENT_MAP in visible),
        CommandEntry(commandId("toggleFunctionList:"), isOn = Panel.FUNCTION_LIST in visible),
    )

    /** The panel under the editor in a narrow window. */
    val bottomPanel: Panel?
        get() {
            val both = listOf(Panel.WORKSPACE, Panel.FUNCTION_LIST).filter { it in visible }
            return if (front in both) front else both.firstOrNull()
        }

    fun toggle(panel: Panel) {
        // Open but hidden behind the other one under the editor: bring it forward.
        if (isNarrow() && panel != Panel.DOCUMENT_MAP && panel in visible && bottomPanel != panel) show(panel)
        else setVisible(panel, panel !in visible)
    }

    fun show(panel: Panel) {
        if (panel != Panel.DOCUMENT_MAP) front = panel
        if (panel !in visible) setVisible(panel, true)
    }

    fun setVisible(panel: Panel, show: Boolean) {
        visible = if (show) visible + panel else visible - panel
        bench.values[panel.key] = show.toString()
        if (show && panel != Panel.DOCUMENT_MAP) front = panel
        when (panel) {
            Panel.FUNCTION_LIST -> if (show) reloadFunctionList() else stopParsing()
            Panel.DOCUMENT_MAP -> if (show) followMap(restyle = true) else releaseMap()
            Panel.WORKSPACE -> {}
        }
    }

    // endregion
    // region Following the documents

    override fun onActiveDocument() {
        followMap(restyle = true)
        val shown = parsed
        val document = bench.active
        if (shown == null || shown.document !== document || shown.language != document.language.name || shown.name != document.name) {
            reloadFunctionList()
        } else {
            markFunction()
        }
    }

    override fun onLook() = followMap(restyle = true)

    override fun onNotification(document: OpenDocument, notification: EditorNotification) {
        when (notification.code) {
            Sci.SCN_MODIFIED -> if (notification.modificationType and (Sci.SC_MOD_INSERTTEXT or Sci.SC_MOD_DELETETEXT) != 0) {
                val slow = givenUp[document]?.also { it.textChanged = true }
                if (isParsed(document)) reloadFunctionList(if (slow == null) parseDelayMillis else parseDelayMillis * SLOW_FACTOR)
            }
            // upstream reads the functions again on a save.
            Sci.SCN_SAVEPOINTREACHED -> if (isParsed(document)) reloadFunctionList()
            Sci.SCN_UPDATEUI -> if (document === bench.active) {
                if (notification.updated and (Sci.SC_UPDATE_SELECTION or Sci.SC_UPDATE_CONTENT) != 0) markFunction()
                map?.sync()
            }
        }
    }

    override val takesBack: Boolean get() = isNarrow() && bottomPanel != null

    override fun onBack(): Boolean {
        if (!isNarrow()) return false
        setVisible(bottomPanel ?: return false, false)
        return true
    }

    private fun followMap(restyle: Boolean) {
        if (Panel.DOCUMENT_MAP !in visible) return
        val map = map ?: DocumentMap(bench.context).also { map = it }
        val editor = bench.active.view
        if (restyle || map.editor !== editor) map.attach(editor, bench.theme) else map.sync()
    }

    private fun releaseMap() {
        map?.release()
        map = null
    }

    // endregion
    // region Function List

    /** Whether the list shows (or is reading) this document's text, which a clone shares. */
    private fun isParsed(document: OpenDocument): Boolean {
        val shown = parsed ?: return false
        if (Panel.FUNCTION_LIST !in visible) return false
        return shown.document === document || document.view.send(Sci.SCI_GETDOCPOINTER) == shown.pointer
    }

    private fun stopParsing() {
        parsing?.cancel()
        parsed = null
        isParsing = false
    }

    /**
     * Reads the active document's functions again. The engine works on the main thread only, so a
     * long parse goes in slices, between which the screen is drawn and typing goes on; a change to
     * the text ends it and starts another after a pause.
     */
    fun reloadFunctionList(delayMillis: Long = 0) {
        if (Panel.FUNCTION_LIST !in visible) return
        parsing?.cancel()
        val document = bench.active
        val view = document.view
        // The other document's functions would lead to the wrong places: they go at once.
        if (parsed?.document !== document) functionList.show(null)
        val request = Parsed(document, document.language.name, document.name, view.send(Sci.SCI_GETDOCPOINTER))
        parsed = request
        isParsing = true
        parsing = bench.scope.launch {
            // Never at once: this may be called from one of the editor's notifications.
            delay(delayMillis.coerceAtLeast(1))
            val definition = withContext(bench.io) { parser(request.language) }
            val known = givenUp[document]?.takeIf { !it.textChanged && it.language == request.language }
            val tree = definition?.let { FunctionTree.from(request.name, known?.entries ?: read(request, it)) }
            isParsing = false
            if (view.isReleased) return@launch
            functionList.show(tree) { view.send(Sci.SCI_LINEFROMPOSITION, it.toLong()).toInt() }
            markFunction()
        }
    }

    private suspend fun read(request: Parsed, definition: FunctionParserDefinition): List<FunctionEntry> {
        var sliceStart = System.nanoTime()
        val parser = FunctionListParser(EditorSearchText(request.document.view), definition) {
            if (System.nanoTime() - sliceStart > SLICE_NANOS) {
                delay(1)
                sliceStart = System.nanoTime()
            }
        }
        val entries = parser.parse()
        if (parser.gaveUp) givenUp[request.document] = GivenUp(request.language, entries) else givenUp.remove(request.document)
        return entries
    }

    private fun markFunction() {
        if (Panel.FUNCTION_LIST !in visible || parsed?.document !== bench.active) return
        val view = bench.active.view
        functionList.mark(view.send(Sci.SCI_LINEFROMPOSITION, view.send(Sci.SCI_GETCURRENTPOS)).toInt())
    }

    /** A function jumps the editor to it; the root or a class folds. */
    fun activate(row: FunctionListModel.Row) {
        if (!row.isLeaf || row.position < 0) return functionList.toggleFold(row)
        if (parsed?.document !== bench.active) return
        val view = bench.active.view
        // The caret at the function's name, its line centred (upstream's scrollPosToCenter).
        val position = minOf(row.position.toLong(), view.length)
        val line = view.send(Sci.SCI_LINEFROMPOSITION, position)
        view.send(Sci.SCI_ENSUREVISIBLE, line)
        view.send(Sci.SCI_GOTOPOS, position)
        view.send(Sci.SCI_SETFIRSTVISIBLELINE, (view.send(Sci.SCI_VISIBLEFROMDOCLINE, line) - view.send(Sci.SCI_LINESONSCREEN) / 2).coerceAtLeast(0))
        view.requestFocus()
    }

    // endregion
    // region Folder as Workspace

    fun openFolder() = pickFolder { folder ->
        workspace.add(folder.toString())
        show(Panel.WORKSPACE)
    }

    /** For a folder the app may no longer read. */
    fun chooseAgain(node: WorkspaceNode) = pickFolder { workspace.replace(node, it.toString()) }

    /** A folder opens or closes; a file opens in a tab. */
    fun activate(node: WorkspaceNode) {
        if (node.isDirectory) workspace.toggle(node) else bench.open(workspace.documentUri(node).toUri())
    }

    /** upstream's context menus of a root, a folder and a file (the ones a phone can do). */
    fun menuEntries(node: WorkspaceNode): List<MenuEntry> = buildList {
        fun add(title: Int, run: () -> Unit) = add(ActionEntry(bench.context.getString(title), run = run))
        if (node.isRoot) {
            add(R.string.panels_remove) { workspace.remove(node) }
            add(R.string.panels_remove_all) { workspace.removeAll() }
            add(MenuDivider)
        } else if (!node.isDirectory) {
            add(R.string.panels_open) { activate(node) }
            add(MenuDivider)
        }
        add(R.string.panels_copy_path) { copy(workspace.path(node)) }
        add(R.string.panels_copy_name) { copy(node.name) }
        val search = findInFiles
        if (search != null && node.isDirectory) add(R.string.panels_find_in_files) { search(workspace.documentUri(node).toUri()) }
    }

    fun locateCurrentFile() {
        val document = bench.active.uri ?: return bench.beep()
        workspace.locate(document.toString()) { row ->
            if (row == null) {
                bench.showStatus(bench.context.getString(R.string.panels_not_in_workspace))
                bench.beep()
            } else {
                located = row
                locations++
            }
        }
    }

    // endregion
    // region Sizes

    fun resizeLeft(by: Float) {
        leftWidth = (leftWidth + by).coerceIn(MIN_WIDTH, MAX_WIDTH)
    }

    fun resizeRight(by: Float) {
        rightWidth = (rightWidth + by).coerceIn(MIN_WIDTH, MAX_WIDTH)
    }

    /** [highest] is what the window has room for now (less with the keyboard open). */
    fun resizeBottom(by: Float, highest: Float) {
        bottomHeight = (bottomHeight.coerceAtMost(highest) + by).coerceIn(minOf(MIN_HEIGHT, highest), highest)
    }

    fun saveSizes() {
        bench.values[LEFT_WIDTH] = leftWidth.toInt().toString()
        bench.values[RIGHT_WIDTH] = rightWidth.toInt().toString()
        bench.values[BOTTOM_HEIGHT] = bottomHeight.toInt().toString()
    }

    // endregion

    /** The window is closing: the map's engine goes. */
    override fun release() {
        stopParsing()
        releaseMap()
    }

    @Composable
    fun LeftDock() = PanelsLeftDock(this)

    @Composable
    fun RightDock() = PanelsRightDock(this)

    @Composable
    override fun BottomDock() = PanelsBottomDock(this)

    @Composable
    fun NarrowMap() = PanelsNarrowMap(this)

    /** What the composables need of the window. */
    internal val activeDocument: OpenDocument get() = bench.active
    internal val theme: StyleTheme get() = bench.theme

    companion object {
        /** From this width the panels dock at the sides. */
        const val WIDE_DP = 840

        private const val SLICE_NANOS = 8_000_000L

        /** So much longer typing has to pause in a text that a search was given up on. */
        private const val SLOW_FACTOR = 5
        private const val LEFT_WIDTH = "PanelsLeftWidth"
        private const val RIGHT_WIDTH = "PanelsRightWidth"
        private const val BOTTOM_HEIGHT = "PanelsBottomHeight"
        private const val SIDE_WIDTH = 260
        private const val DEFAULT_BOTTOM_HEIGHT = 260
        const val MIN_WIDTH = 180f
        const val MAX_WIDTH = 480f
        const val MIN_HEIGHT = 140f
    }
}
