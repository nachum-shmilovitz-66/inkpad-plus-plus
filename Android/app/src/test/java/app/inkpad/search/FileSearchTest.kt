package app.inkpad.search

import android.net.Uri
import app.inkpad.files.Patience
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** A folder tree given as paths; a path ending in "/" is a folder of its own. */
private class PathTree(vararg paths: String, val unreadable: Set<String> = emptySet()) : FileTree {
    private val all = paths.toList()
    override val rootId = ""
    override fun name() = "root"
    override fun children(id: String): List<FileTree.Entry> {
        if (id in unreadable) throw IOException("denied")
        return all.filter { it.startsWith(id) && it != id }.map { it.removePrefix(id) }
            .map { if ('/' in it) it.substringBefore('/') + "/" else it }.distinct()
            .map { FileTree.Entry(id + it, it.removeSuffix("/"), isDirectory = it.endsWith("/")) }
    }
    override fun read(id: String, patience: Patience) = ByteArray(0)
    override fun write(id: String, bytes: ByteArray, patience: Patience) = Unit
    override fun uri(id: String): Uri = throw UnsupportedOperationException()
    override fun isSame(uri: Uri, id: String) = false
    override fun canIdentify(uri: Uri) = false
}

class FileSearchTest {
    private fun found(tree: FileTree, filter: String = "", recursive: Boolean = true, hidden: Boolean = false) =
        FileCollector.files(tree, FileFilter(filter), recursive, hidden)!!.map { it.path }

    @Test fun anEmptyFilterIsEverything() {
        val filter = FileFilter("  ")
        assertEquals("*.*", filter.text)
        assertTrue(filter.matchesFile("Makefile"))
    }

    @Test fun includesAndExclusions() {
        val filter = FileFilter("*.kt;*.TXT !Test*")
        assertTrue(filter.matchesFile("a.KT"))
        assertTrue(filter.matchesFile("a.txt"))
        assertFalse(filter.matchesFile("TestA.kt"))
        assertFalse(filter.matchesFile("a.md"))
        assertTrue(FileFilter("!*.log").matchesFile("a.md"))
        assertFalse(FileFilter("!*.log").matchesFile("a.log"))
    }

    @Test fun wildcards() {
        assertTrue(FileFilter("a?c.[ch]").matchesFile("abc.h"))
        assertFalse(FileFilter("a?c.[!ch]").matchesFile("abc.h"))
        assertFalse(FileFilter("a+b(1).txt").matchesFile("aab1.txt"))
        assertTrue(FileFilter("a+b(1).txt").matchesFile("a+b(1).txt"))
    }

    @Test fun folderExclusions() {
        val tree = PathTree("build/a.txt", "src/build/b.txt", "out/c.txt", "src/out/d.txt", "e.txt")
        assertEquals(listOf("e.txt", "src/build/b.txt"), found(tree, "!\\build !+/out"))
    }

    @Test fun walksInNaturalOrderDepthFirst() {
        val tree = PathTree("b.txt", "A2.txt", "A10.txt", "a/z.txt", "a/c.txt")
        assertEquals(listOf("a/c.txt", "a/z.txt", "A2.txt", "A10.txt", "b.txt"), found(tree))
    }

    @Test fun hiddenFoldersOnlyWhenAskedHiddenFilesAlways() {
        val tree = PathTree(".git/config", ".env", "a.txt")
        assertEquals(listOf(".env", "a.txt"), found(tree))
        assertEquals(listOf(".env", ".git/config", "a.txt"), found(tree, hidden = true))
    }

    @Test fun withoutSubfolders() = assertEquals(listOf("a.txt"), found(PathTree("sub/b.txt", "a.txt"), recursive = false))

    @Test fun anUnreadableSubfolderIsSkippedAndAnUnreadableRootReported() {
        assertEquals(listOf("a.txt"), found(PathTree("sub/b.txt", "a.txt", unreadable = setOf("sub/"))))
        assertThrows(IOException::class.java) { found(PathTree("a.txt", unreadable = setOf(""))) }
    }

    @Test fun cancelledIsNull() = assertNull(FileCollector.files(PathTree("a.txt"), FileFilter(""), true, false) { true })
}
