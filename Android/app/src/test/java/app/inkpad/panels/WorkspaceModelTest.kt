package app.inkpad.panels

import app.inkpad.app.MemoryValues
import app.inkpad.app.list
import java.io.FileNotFoundException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Folders in memory: ids are paths under a root named like a tree's id. */
private class MemoryFiles : WorkspaceFiles {
    val folders = mutableMapOf<String, MutableList<String>>()
    val lost = mutableSetOf<String>()
    val partial = mutableSetOf<String>()
    val kept = mutableListOf<String>()
    var listed = 0

    fun put(vararg paths: String) {
        for (path in paths) {
            val parts = path.removeSuffix("/").split('/')
            for (i in 1 until parts.size) {
                val children = folders.getOrPut(parts.take(i).joinToString("/")) { mutableListOf() }
                val name = if (i < parts.size - 1 || path.endsWith("/")) "${parts[i]}/" else parts[i]
                if (name !in children) children += name
            }
            if (path.endsWith("/")) folders.putIfAbsent(path.removeSuffix("/"), mutableListOf())
        }
    }

    override fun keepAccess(root: String) {
        kept += root
    }

    override fun rootId(root: String) = root.removePrefix("tree:")

    override fun rootEntry(root: String): WorkspaceEntry {
        if (root in lost) throw AccessLostException()
        if (rootId(root) !in folders) throw FileNotFoundException()
        return WorkspaceEntry(rootId(root), rootId(root).uppercase(), true)
    }

    override fun list(root: String, folder: String): Listing {
        if (root in lost) throw AccessLostException()
        listed++
        val children = folders[folder] ?: throw FileNotFoundException()
        val entries = children.map { WorkspaceEntry("$folder/${it.removeSuffix("/")}", it.removeSuffix("/"), it.endsWith("/")) }
        return Listing(entries, folder in partial)
    }

    override fun documentUri(root: String, id: String) = "doc:$id"
    override fun path(root: String, id: String) = "/$id"
    override fun ancestors(root: String, document: String) =
        if (document.startsWith("doc:")) pathAncestors(rootId(root), document.removePrefix("doc:")) else null
}

class WorkspaceModelTest {
    private val values = MemoryValues()
    private val files = MemoryFiles().apply {
        put("top/src/main.c", "top/src/deep/x.h", "top/readme.txt", "top/.hidden", "top/file10", "top/file2", "top/Zeta/", "other/a")
    }

    private fun model() = WorkspaceModel(values, files, CoroutineScope(Dispatchers.Unconfined), Dispatchers.Unconfined)

    private fun WorkspaceModel.tree() = rows.map { row ->
        "  ".repeat(row.level) + when (row) {
            is WorkspaceModel.Item -> row.node.name
            is WorkspaceModel.Note -> "(${row.kind})"
        }
    }

    private fun WorkspaceModel.node(name: String) = rows.first { it is WorkspaceModel.Item && it.node.name == name }.node

    @Test
    fun rootsOpenWithFoldersFirstInNaturalOrderAndPersist() {
        val model = model()
        model.add("tree:top")
        model.add("tree:top")
        assertEquals(listOf("TOP", "  src", "  Zeta", "  file2", "  file10", "  readme.txt"), model.tree())
        assertEquals(listOf("tree:top"), values.list(WorkspaceModel.KEY))
        assertTrue("tree:top" in files.kept)
        model.toggle(model.node("src"))
        assertEquals(listOf("TOP", "  src", "    deep", "    main.c", "  Zeta"), model.tree().take(5))
        model.toggle(model.node("Zeta"))
        assertTrue("    (EMPTY)" in model.tree())
        model.toggle(model.node("src"))
        assertTrue("    main.c" !in model.tree())

        val again = model()
        assertEquals("the roots come back", "TOP", again.tree().first())
        again.removeAll()
        assertTrue(model().isEmpty)
    }

    @Test
    fun foldersAreReadOnlyWhenOpened() {
        val model = model()
        model.add("tree:top")
        assertEquals(1, files.listed)
        model.toggle(model.node("src"))
        assertEquals(2, files.listed)
        model.toggle(model.node("src"))
        model.toggle(model.node("src"))
        assertEquals("not read again", 2, files.listed)
    }

    @Test
    fun refreshSeesNewFilesAndKeepsFoldersOpen() {
        val model = model()
        model.add("tree:top")
        model.toggle(model.node("src"))
        model.toggle(model.node("deep"))
        files.put("top/src/new.c", "top/src/deep/y.h")
        model.refresh()
        assertTrue("    new.c" in model.tree())
        assertTrue("      y.h" in model.tree())
        model.collapseAll()
        assertEquals(listOf("TOP"), model.tree())
        files.put("top/late.txt")
        model.refresh()
        model.toggle(model.roots.first())
        assertTrue("a closed folder is read again when opened", "  late.txt" in model.tree())
    }

    @Test
    fun removingOneRootLeavesTheOthers() {
        val model = model()
        model.add("tree:top")
        model.add("tree:other")
        model.remove(model.roots.first())
        assertEquals(listOf("OTHER", "  a"), model.tree())
        assertEquals(listOf("tree:other"), values.list(WorkspaceModel.KEY))
    }

    @Test
    fun aFolderWhoseRightIsGoneSaysSoAndCanBeChosenAgain() {
        val model = model()
        model.add("tree:top")
        model.add("tree:other")
        files.lost += "tree:top"
        val again = model()
        assertEquals(listOf("top", "  (ACCESS_LOST)", "OTHER", "  a"), again.tree())
        files.lost.clear()
        again.replace(again.roots.first(), "tree:top")
        assertEquals("in its old place", "TOP", again.tree().first())
        assertEquals(2, again.roots.size)
    }

    @Test
    fun aMissingFolderIsUnreadableAndAPartialOneSaysSo() {
        val model = model()
        model.add("tree:gone")
        assertEquals(listOf("gone", "  (UNREADABLE)"), model.tree())
        model.removeAll()
        files.partial += "other"
        model.add("tree:other")
        assertEquals(listOf("OTHER", "  a", "  (PARTIAL)"), model.tree())
    }

    @Test
    fun locateOpensTheFoldersDownToTheFile() {
        val model = model()
        model.add("tree:top")
        var found: Int? = -2
        model.locate("doc:top/src/deep/x.h") { found = it }
        val row = model.rows[found!!]
        assertEquals("x.h", row.node.name)
        assertEquals(3, row.level)
        model.locate("doc:elsewhere/file.txt") { found = it }
        assertNull(found)
        model.locate("doc:top/src/absent") { found = it }
        assertNull(found)
    }

    @Test
    fun naturalOrder() {
        val names = listOf("b10", "B9", "a", "A1", "a01b", "x2.txt", "x10.txt")
        assertEquals(listOf("a", "a01b", "A1", "B9", "b10", "x2.txt", "x10.txt").size, names.sortedWith(NaturalOrder()).size)
        val sorted = names.sortedWith(NaturalOrder())
        assertEquals("a", sorted.first())
        assertTrue(sorted.indexOf("B9") < sorted.indexOf("b10"))
        assertTrue(sorted.indexOf("x2.txt") < sorted.indexOf("x10.txt"))
        assertEquals(0, NaturalOrder().compare("same", "same"))
    }

    @Test
    fun pathsOfTheDevicesStorage() {
        val storage = "com.android.externalstorage.documents"
        assertEquals("/storage/emulated/0/Documents/a.txt", storagePath(storage, "primary:Documents/a.txt"))
        assertEquals("/storage/1234-ABCD", storagePath(storage, "1234-ABCD:"))
        assertNull(storagePath("com.example.cloud", "primary:a"))
        assertNull(storagePath(storage, "noColon"))
        assertEquals(listOf("primary:", "primary:a", "primary:a/b"), pathAncestors("primary:", "primary:a/b"))
        assertEquals(listOf("primary:a", "primary:a/b"), pathAncestors("primary:a", "primary:a/b"))
        assertNull(pathAncestors("primary:a", "primary:ab/c"))
        assertEquals("Documents", WorkspaceModel.folderName("content://auth/tree/primary%3AWork%2FDocuments"))
    }
}
