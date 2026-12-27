package app.inkpad.panels

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.inkpad.app.KeyValueStore
import app.inkpad.app.list
import app.inkpad.app.setList
import java.io.IOException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** A folder or file in the tree; folders are read when first opened. */
class WorkspaceNode(val root: String, val id: String, name: String, val isDirectory: Boolean, val parent: WorkspaceNode?) {
    var name: String = name
        internal set
    val isRoot: Boolean get() = parent == null

    /** Null until read. */
    var children: List<WorkspaceNode>? = null
        internal set
    var failure: Failure? = null
        internal set
    var isPartial = false
        internal set
    internal var loading: Job? = null

    enum class Failure { ACCESS_LOST, UNREADABLE }

    /** Tells folders and files apart over every root. */
    val key: String get() = "$root\n$id"
}

/**
 * upstream's Folder as Workspace, its logic without a screen: the chosen folders as a lazy tree,
 * flattened into rows as folders open. The roots are remembered. Main thread only.
 */
class WorkspaceModel(
    private val values: KeyValueStore,
    private val files: WorkspaceFiles,
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher,
) {
    sealed interface Row {
        val node: WorkspaceNode
        val level: Int
    }

    data class Item(override val node: WorkspaceNode, override val level: Int, val isExpanded: Boolean) : Row {
        /** Part of the row, so that a renamed folder or file is drawn again. */
        val name: String = node.name
        override fun equals(other: Any?) =
            other is Item && node === other.node && level == other.level && isExpanded == other.isExpanded && name == other.name
        override fun hashCode() = node.hashCode()
    }

    /** A line about a folder, under its row. */
    data class Note(override val node: WorkspaceNode, override val level: Int, val kind: Kind) : Row {
        enum class Kind { LOADING, EMPTY, UNREADABLE, ACCESS_LOST, PARTIAL }
    }

    var roots: List<WorkspaceNode> = emptyList()
        private set
    var rows: List<Row> by mutableStateOf(emptyList())
        private set
    private val expanded = HashSet<String>()

    init {
        roots = values.list(KEY).distinct().map(::rootNode)
        roots.forEach(::open)
        rebuild()
    }

    val isEmpty: Boolean get() = roots.isEmpty()

    /** Adds a folder as a root; one already there is opened instead. */
    fun add(root: String) {
        files.keepAccess(root)
        val known = roots.firstOrNull { it.root == root }
        if (known != null) {
            reload(known)
            open(known)
        } else {
            val node = rootNode(root)
            roots = roots + node
            save()
            open(node)
        }
        rebuild()
    }

    /** A root whose access was lost, chosen again: the new choice takes its place. */
    fun replace(old: WorkspaceNode, root: String) {
        if (old !in roots) return add(root)
        files.keepAccess(root)
        forget(old)
        val node = rootNode(root)
        roots = roots.map { if (it === old) node else it }.distinctBy { it.root }
        save()
        open(roots.first { it.root == root })
        rebuild()
    }

    // The right to the folder is kept: open tabs, the session and Recent Files may still use it.
    fun remove(root: WorkspaceNode) {
        forget(root)
        roots = roots - root
        save()
        rebuild()
    }

    fun removeAll() {
        roots.forEach(::forget)
        roots = emptyList()
        save()
        rebuild()
    }

    fun isExpanded(node: WorkspaceNode): Boolean = node.isDirectory && node.key in expanded

    fun toggle(node: WorkspaceNode) {
        if (!node.isDirectory) return
        if (!expanded.remove(node.key)) open(node)
        rebuild()
    }

    fun collapseAll() {
        expanded.clear()
        rebuild()
    }

    /** Reads every open folder again (files added or removed outside); closed ones are read when opened. */
    fun refresh() {
        fun refresh(node: WorkspaceNode) {
            if (!node.isDirectory) return
            if (node.key in expanded) {
                reload(node)
                node.children?.forEach(::refresh)
            } else {
                forget(node)
                node.children = null
                node.failure = null
            }
        }
        roots.forEach(::refresh)
        rebuild()
    }

    fun documentUri(node: WorkspaceNode): String = files.documentUri(node.root, node.id)

    fun path(node: WorkspaceNode): String = files.path(node.root, node.id)

    /** Locate current file: opens the folders down to the document; [found] gets its row, or null. */
    fun locate(document: String, found: (Int?) -> Unit): Job = scope.launch {
        for (root in roots) {
            val ids = withContext(io) { files.ancestors(root.root, document) } ?: continue
            var node = root
            for (id in ids.drop(1)) {
                expanded.add(node.key)
                if (node.children == null) reload(node)
                node.loading?.join()
                node = node.children?.firstOrNull { it.id == id } ?: break
            }
            rebuild()
            if (node.id == ids.last()) {
                found(rows.indexOfFirst { it is Item && it.node === node })
                return@launch
            }
        }
        found(null)
    }

    private fun rootNode(root: String) = WorkspaceNode(root, files.rootId(root), folderName(root), true, null)

    private fun open(node: WorkspaceNode) {
        expanded.add(node.key)
        if (node.children == null && node.loading == null) reload(node)
    }

    private fun forget(node: WorkspaceNode) {
        node.loading?.cancel()
        node.loading = null
        expanded.remove(node.key)
        node.children?.forEach(::forget)
    }

    private fun reload(node: WorkspaceNode) {
        node.loading?.cancel()
        var finished = false
        val job = scope.launch {
            var name: String? = null
            var listing: Listing? = null
            var failure: WorkspaceNode.Failure? = null
            withContext(io) {
                try {
                    if (node.isRoot) name = files.rootEntry(node.root).name
                    listing = files.list(node.root, node.id).let { Listing(workspaceOrder(it.entries), it.isPartial) }
                } catch (_: AccessLostException) {
                    failure = WorkspaceNode.Failure.ACCESS_LOST
                } catch (_: IOException) {
                    failure = WorkspaceNode.Failure.UNREADABLE
                }
            }
            finished = true
            node.loading = null
            name?.let { node.name = it }
            node.failure = failure
            node.isPartial = listing?.isPartial == true
            // What was already open below stays as it is.
            val old = node.children.orEmpty().associateBy { it.id }
            node.children = listing?.entries?.map { entry ->
                old[entry.id]?.takeIf { it.isDirectory == entry.isDirectory }?.also { it.name = entry.name }
                    ?: WorkspaceNode(node.root, entry.id, entry.name, entry.isDirectory, node)
            }
            rebuild()
        }
        if (!finished) node.loading = job
    }

    private fun save() = values.setList(KEY, roots.map { it.root })

    private fun rebuild() {
        rows = buildList {
            fun add(node: WorkspaceNode, level: Int) {
                val isExpanded = isExpanded(node)
                add(Item(node, level, isExpanded))
                if (!isExpanded) return
                val failure = node.failure
                val children = node.children
                when {
                    failure == WorkspaceNode.Failure.ACCESS_LOST -> add(Note(node, level + 1, Note.Kind.ACCESS_LOST))
                    failure != null -> add(Note(node, level + 1, Note.Kind.UNREADABLE))
                    children == null -> add(Note(node, level + 1, Note.Kind.LOADING))
                    children.isEmpty() && !node.isPartial -> add(Note(node, level + 1, Note.Kind.EMPTY))
                    else -> children.forEach { add(it, level + 1) }
                }
                if (node.isPartial) add(Note(node, level + 1, Note.Kind.PARTIAL))
            }
            roots.forEach { add(it, 0) }
        }
    }

    companion object {
        /** The Mac's and Linux's key: the same setting. */
        const val KEY = "WorkspaceFolders"

        /** A name before the provider gave one: the last part of the URI. */
        fun folderName(root: String): String {
            val last = root.trimEnd('/').substringAfterLast('/')
            val text = last.replace("%3A", ":").replace("%3a", ":").replace("%2F", "/").replace("%2f", "/").replace("%20", " ")
            return text.substringAfterLast('/').substringAfterLast(':').ifEmpty { text }
        }
    }
}
