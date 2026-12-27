package app.inkpad.panels

import java.io.IOException
import java.text.Collator

/** A folder or file of a workspace folder; [id] is its provider's document id. */
data class WorkspaceEntry(val id: String, val name: String, val isDirectory: Boolean)

/** A folder's entries; partial while its provider is still fetching them. */
class Listing(val entries: List<WorkspaceEntry>, val isPartial: Boolean = false)

/** The app may no longer read the folder; choosing it again gives the right back. */
class AccessLostException(cause: Throwable? = null) : IOException(cause)

/**
 * The files behind Folder as Workspace. A root is the URI of a folder the user chose, as text.
 * Reading is done off the main thread.
 */
interface WorkspaceFiles {
    /** Keeps the right to the folder over launches. */
    fun keepAccess(root: String)

    /** The folder's own document id, as its URI says it. */
    fun rootId(root: String): String

    /** The folder itself. */
    @Throws(IOException::class)
    fun rootEntry(root: String): WorkspaceEntry

    @Throws(IOException::class)
    fun list(root: String, folder: String): Listing

    /** The URI a file opens with. */
    fun documentUri(root: String, id: String): String

    /** What Copy Path copies. */
    fun path(root: String, id: String): String

    /** The ids from the root down to the document, both included; null when it is not under the root. */
    fun ancestors(root: String, document: String): List<String>?
}

/** Names as a file manager orders them: case does not matter, and numbers count by value (file2, file10). */
class NaturalOrder : Comparator<String> {
    private val collator = Collator.getInstance().apply { strength = Collator.SECONDARY }

    override fun compare(a: String, b: String): Int {
        var i = 0
        var j = 0
        while (i < a.length && j < b.length) {
            val digits = a[i].isDigit()
            if (digits != b[j].isDigit()) break
            val x = run(a, i, digits)
            val y = run(b, j, digits)
            val result = if (digits) numbers(x, y) else collator.compare(x, y)
            if (result != 0) return result
            i += x.length
            j += y.length
        }
        val rest = collator.compare(a.substring(i), b.substring(j))
        return if (rest != 0) rest else a.compareTo(b)
    }

    private fun run(text: String, from: Int, digits: Boolean): String {
        var end = from
        while (end < text.length && text[end].isDigit() == digits) end++
        return text.substring(from, end)
    }

    private fun numbers(a: String, b: String): Int {
        val x = a.trimStart('0')
        val y = b.trimStart('0')
        return if (x.length != y.length) x.length - y.length else x.compareTo(y)
    }
}

/** Folders first, then files, by name; hidden ones left out. */
fun workspaceOrder(entries: List<WorkspaceEntry>): List<WorkspaceEntry> {
    val order = NaturalOrder()
    return entries.filterNot { it.name.startsWith(".") }
        .sortedWith(compareByDescending<WorkspaceEntry> { it.isDirectory }.thenBy(order) { it.name })
}

/** A file system path for documents of the device's own storage; null for those of other providers. */
fun storagePath(authority: String?, documentId: String): String? {
    if (authority != "com.android.externalstorage.documents") return null
    val volume = documentId.substringBefore(':', "")
    if (volume.isEmpty()) return null
    val path = documentId.substringAfter(':')
    val top = if (volume == "primary") "/storage/emulated/0" else "/storage/$volume"
    return if (path.isEmpty()) top else "$top/$path"
}

/** The ids from [root] to [document] for providers whose ids are paths ("primary:a/b"); null otherwise. */
fun pathAncestors(root: String, document: String): List<String>? {
    if (document == root) return listOf(root)
    val prefix = if (root.endsWith(":") || root.endsWith("/")) root else "$root/"
    if (!document.startsWith(prefix)) return null
    val result = mutableListOf(root)
    var id = prefix
    for (part in document.substring(prefix.length).split('/')) {
        id += part
        result += id
        id += "/"
    }
    return result
}
