package app.inkpad.search

import android.net.Uri
import app.inkpad.files.Patience
import java.io.IOException

/**
 * upstream's Filters field: space- or semicolon-separated wildcards matched against the file name,
 * ignoring case. "!pattern" excludes files, "!\folder" excludes top-level folders and "!+\folder"
 * folders at any depth ("/" works as well as "\"). Empty means "*.*", which matches every name.
 */
class FileFilter(raw: String) {
    /** What the field shows once validated: empty becomes "*.*". */
    val text: String = raw.trim().ifEmpty { "*.*" }

    private val includes = mutableListOf<Regex?>()
    private val excludes = mutableListOf<Regex?>()
    private val topLevelFolderExcludes = mutableListOf<Regex?>()
    private val anyDepthFolderExcludes = mutableListOf<Regex?>()

    init {
        for (token in text.split(Regex("[\\s;]+")).filter(String::isNotEmpty)) {
            when {
                token.length > 3 && (token.startsWith("!+\\") || token.startsWith("!+/")) -> anyDepthFolderExcludes += wildcard(token.substring(3))
                token.length > 2 && (token.startsWith("!\\") || token.startsWith("!/")) -> topLevelFolderExcludes += wildcard(token.substring(2))
                token.length > 1 && token.startsWith("!") -> excludes += wildcard(token.substring(1))
                else -> includes += wildcard(token)
            }
        }
        if (includes.isEmpty()) includes += null   // only exclusions: everything else is in
    }

    fun matchesFile(name: String): Boolean = excludes.none { matches(it, name) } && includes.any { matches(it, name) }

    /** [level] 1 is a folder directly inside the searched directory. */
    fun excludesFolder(name: String, level: Int): Boolean =
        anyDepthFolderExcludes.any { matches(it, name) } || (level == 1 && topLevelFolderExcludes.any { matches(it, name) })

    private fun matches(pattern: Regex?, name: String) = pattern == null || pattern.matches(name)

    companion object {
        /** PathMatchSpec: `*`, `?` and `[..]`, ignoring case; null (everything) for "*.*", which matches names without a dot too. */
        fun wildcard(pattern: String): Regex? {
            if (pattern == "*.*" || pattern == "*") return null
            val out = StringBuilder()
            var i = 0
            while (i < pattern.length) {
                val c = pattern[i]
                val close = if (c == '[') pattern.indexOf(']', i + 2) else -1
                when {
                    c == '*' -> out.append(".*")
                    c == '?' -> out.append('.')
                    close > 0 -> {
                        val set = pattern.substring(i + 1, close)
                        val negated = set.startsWith("!") || set.startsWith("^")
                        out.append('[').append(if (negated) "^" else "")
                        for (s in if (negated) set.substring(1) else set) {
                            if (s == '-') out.append('-') else out.append(Regex.escapeSet(s))
                        }
                        out.append(']')
                        i = close
                    }
                    else -> out.append(Regex.escape(c.toString()))
                }
                i++
            }
            return Regex(out.toString(), setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
        }

        private fun Regex.Companion.escapeSet(c: Char): String = if (c.isLetterOrDigit()) c.toString() else "\\$c"
    }
}

/** Names in the order a person expects: ignoring case, and runs of digits by their value. */
object NaturalOrder : Comparator<String> {
    override fun compare(a: String, b: String): Int {
        var i = 0
        var j = 0
        while (i < a.length && j < b.length) {
            if (a[i].isDigit() && b[j].isDigit()) {
                val endA = digitsEnd(a, i)
                val endB = digitsEnd(b, j)
                val first = a.substring(i, endA).trimStart('0')
                val second = b.substring(j, endB).trimStart('0')
                val result = if (first.length != second.length) first.length - second.length else first.compareTo(second)
                if (result != 0) return result
                i = endA
                j = endB
            } else {
                val result = a[i].uppercaseChar().lowercaseChar().compareTo(b[j].uppercaseChar().lowercaseChar())
                if (result != 0) return result
                i++
                j++
            }
        }
        val rest = (a.length - i) - (b.length - j)
        return if (rest != 0) rest else a.compareTo(b)
    }

    private fun digitsEnd(text: String, from: Int): Int {
        var end = from
        while (end < text.length && text[end].isDigit()) end++
        return end
    }
}

/**
 * The folder Find in Files searches. The app's is a Storage Access Framework tree ([DocumentsTree]);
 * entries are known by an id of the tree's own. Blocking: call it off the main thread.
 */
interface FileTree {
    data class Entry(val id: String, val name: String, val isDirectory: Boolean, val size: Long? = null, val isWritable: Boolean = true)

    val rootId: String

    /** The folder's name, shown in the results. */
    fun name(): String

    @Throws(IOException::class)
    fun children(id: String): List<Entry>

    /** Tells [patience] of each piece, so that a file that takes long is told from one that never comes. */
    @Throws(IOException::class)
    fun read(id: String, patience: Patience): ByteArray

    /** Replaces the contents; on failure the old contents stay (see [app.inkpad.files.SaveException]). */
    @Throws(IOException::class)
    fun write(id: String, bytes: ByteArray, patience: Patience)

    /** The address the file opens by. */
    fun uri(id: String): Uri

    /** Whether [uri] names the file [id]. */
    fun isSame(uri: Uri, id: String): Boolean

    /** Whether this tree can tell which of its files [uri] is, if any: another app's address of the same file can't be matched. */
    fun canIdentify(uri: Uri): Boolean
}

/** A file the walk found: its id and its path below the searched folder. */
data class FoundFile(val entry: FileTree.Entry, val path: String)

/** The folder walk: depth-first, entries in name order, hidden folders only when asked, hidden files always. */
object FileCollector {
    /** Null when cancelled. A folder below the root that can't be listed is skipped; the root's failure is thrown. */
    @Throws(IOException::class)
    fun files(
        tree: FileTree, filter: FileFilter, recursive: Boolean, includeHiddenFolders: Boolean, isCancelled: () -> Boolean = { false },
    ): List<FoundFile>? {
        val result = mutableListOf<FoundFile>()
        val visited = HashSet<String>()

        fun walk(id: String, prefix: String, level: Int): Boolean {
            if (isCancelled()) return false
            if (!visited.add(id)) return true   // a loop
            val entries = try {
                tree.children(id)
            } catch (e: IOException) {
                if (level == 1) throw e
                emptyList()
            }
            for (entry in entries.sortedWith(compareBy(NaturalOrder) { it.name })) {
                val path = prefix + entry.name
                if (entry.isDirectory) {
                    if (entry.name.startsWith(".") && !includeHiddenFolders) continue
                    if (!recursive || filter.excludesFolder(entry.name, level)) continue
                    if (!walk(entry.id, "$path/", level + 1)) return false
                } else if (filter.matchesFile(entry.name)) {
                    result += FoundFile(entry, path)
                }
            }
            return true
        }

        return if (walk(tree.rootId, "", 1)) result else null
    }
}
