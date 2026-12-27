package app.inkpad.panels

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * upstream's Function List, its logic without a screen: the parsed tree as rows, a filter, sorting,
 * folding, and the caret's function marked.
 */
class FunctionListModel {
    data class Row(
        val title: String,
        val level: Int,
        /** The name's position in the document; -1 for the root and a class without one. */
        val position: Int,
        val isLeaf: Boolean,
        val isFolded: Boolean = false,
    )

    private var tree: FunctionTree? = null
    private var shown: FunctionTree? = null
    private var lines: Map<Int, Int> = emptyMap()

    /** Folded groups, by title ("" for the root). */
    private val folded = HashSet<String>()

    private var filterText by mutableStateOf("")
    var filter: String
        get() = filterText
        set(value) {
            filterText = value
            rebuild()
        }

    private var alphabetical by mutableStateOf(false)
    var sortAlphabetically: Boolean
        get() = alphabetical
        set(value) {
            alphabetical = value
            rebuild()
        }

    /** What is shown, after filtering, sorting and folding. */
    var rows: List<Row> by mutableStateOf(emptyList())
        private set

    /** The row of the caret's function. */
    var marked: Int? by mutableStateOf(null)
        private set

    /** No function matches the filter: the search box turns red, as upstream's does. */
    var hasNoMatch: Boolean by mutableStateOf(false)
        private set

    private var caretLine = 0

    /** Shows a parsed document; null when its language has no parser. [lineOf] gives a position's line. */
    fun show(tree: FunctionTree?, lineOf: (Int) -> Int = { 0 }) {
        this.tree = tree
        lines = tree?.leaves.orEmpty().filter { it.position >= 0 }.associate { it.position to lineOf(it.position) }
        rebuild()
    }

    fun toggleFold(row: Row) {
        if (row.isLeaf) return
        val key = if (row.level == 0) "" else row.title
        if (!folded.remove(key)) folded.add(key)
        rebuild()
    }

    /** Selects the row for the caret's line: the last function starting at or above it (upstream's markEntry). */
    fun mark(line: Int) {
        caretLine = line
        marked = markedRow(line)
    }

    /** The function's row; its class's when that is folded, else the root's. Null for an empty list. */
    fun markedRow(line: Int): Int? {
        val shown = shown ?: return null
        var best: FunctionEntry? = null
        var bestLine = -1
        for (entry in shown.leaves) {
            val at = lines[entry.position] ?: continue
            if (at <= line && at > bestLine) {
                best = entry
                bestLine = at
            }
        }
        if (best == null) return if (rows.isEmpty()) null else 0
        val leaf = rows.indexOfFirst { it.isLeaf && it.position == best.position && it.title == best.name }
        if (leaf >= 0) return leaf
        return rows.indexOfFirst { !it.isLeaf && it.level == 1 && it.title == best.className }.coerceAtLeast(0)
    }

    private fun rebuild() {
        var next = tree
        if (next != null && filterText.isNotEmpty()) next = next.filtered(filterText)
        next = next?.sorted(alphabetical)
        shown = next
        hasNoMatch = filterText.isNotEmpty() && next != null && next.items.isEmpty()
        rows = if (next == null) emptyList() else rowsOf(next)
        marked = markedRow(caretLine)
    }

    private fun rowsOf(tree: FunctionTree): List<Row> = buildList {
        val rootFolded = "" in folded
        add(Row(tree.root, 0, -1, isLeaf = false, isFolded = rootFolded))
        if (rootFolded) return@buildList
        for (item in tree.items) {
            when (item) {
                is FunctionTree.Leaf -> add(Row(item.entry.name, 1, item.entry.position, isLeaf = true))
                is FunctionTree.Node -> {
                    // While filtering the list is flat, so nothing folds then.
                    val isFolded = filterText.isEmpty() && item.name in folded
                    add(Row(item.name, 1, item.position, isLeaf = false, isFolded = isFolded))
                    if (!isFolded) item.leaves.forEach { add(Row(it.name, 2, it.position, isLeaf = true)) }
                }
            }
        }
    }
}
