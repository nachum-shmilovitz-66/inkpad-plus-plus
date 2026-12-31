package app.inkpad.search

import android.content.ContentProvider
import android.content.ContentResolver
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.inkpad.ParquetSamples
import app.inkpad.TestWorkbench
import app.inkpad.app.OpenDocument
import app.inkpad.files.DocumentFiles
import app.inkpad.files.Patience
import app.inkpad.generated.Sci
import app.inkpad.instrumentation
import app.inkpad.onMain
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import kotlin.system.measureTimeMillis
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** A folder held in memory: ids are paths, a folder's ends in "/". */
class MemoryTree(files: Map<String, ByteArray>) : FileTree {
    val files = LinkedHashMap(files)
    val failing = mutableSetOf<String>()
    val readOnly = mutableSetOf<String>()
    val writes = mutableListOf<String>()

    /** Reading or writing these stands still until [answer] is opened. */
    val silent = mutableSetOf<String>()
    val answer = CountDownLatch(1)
    override val rootId = ""
    override fun name() = "folder"

    override fun children(id: String): List<FileTree.Entry> = files.keys.filter { it.startsWith(id) }.map { it.removePrefix(id) }
        .map { if ('/' in it) it.substringBefore('/') + "/" else it }.distinct().map {
            val child = id + it
            FileTree.Entry(child, it.removeSuffix("/"), it.endsWith("/"), files[child]?.size?.toLong(), child !in readOnly)
        }

    override fun read(id: String, patience: Patience): ByteArray {
        if (id in silent) answer.await()
        return files[id] ?: throw IOException("gone")
    }

    override fun write(id: String, bytes: ByteArray, patience: Patience) {
        if ("$id:write" in silent) answer.await()
        patience.step()
        if (id in failing) throw IOException("full")
        writes += id
        files[id] = bytes
    }

    override fun uri(id: String): Uri = Uri.parse("content://app.inkpad.memory/${Uri.encode(id)}")
    override fun isSame(uri: Uri, id: String) = uri == uri(id)
    override fun canIdentify(uri: Uri) = uri.authority == "app.inkpad.memory"
    fun text(id: String) = String(files.getValue(id), Charsets.UTF_8)
}

@RunWith(AndroidJUnit4::class)
class FindInFilesTest {
    private lateinit var bench: TestWorkbench
    private val saved = mutableListOf<OpenDocument>()
    private var canSave = true

    @Before fun setUp() {
        bench = onMain { TestWorkbench() }
    }

    @After fun tearDown() = onMain { bench.close() }

    private fun tree(vararg files: Pair<String, String>) = MemoryTree(files.associate { it.first to it.second.toByteArray() })

    private fun run(
        tree: FileTree, text: String, replacement: String? = null, options: SearchOptions = SearchOptions(), cancelled: Job = Job(),
        patience: Pair<Long, Long> = 300L to 100L, progress: (Int) -> Unit = {},
    ): FindInFilesJob.Outcome = runBlocking(Dispatchers.Main) {
        val files = FileCollector.files(tree, FileFilter(""), true, false)!!
        val save: suspend (OpenDocument) -> Boolean = {
            saved += it
            canSave
        }
        FindInFilesJob(bench, tree, "folder", files, text, replacement, options, ResourceTexts(bench.context), save, cancelled, patience)
            .run { index, _, _ -> progress(index) }
    }

    private fun open(tree: MemoryTree, id: String, text: String) = onMain { bench.add(id, text).apply { uri = tree.uri(id) } }

    @Test fun findsInEveryFileAndSearchesAnOpenOneAsEdited() {
        val tree = tree("a.txt" to "x\ny x\n", "sub/b.txt" to "none", "c.txt" to "nothing on disk")
        open(tree, "c.txt", "x typed")
        val block = (run(tree, "x") as FindInFilesJob.Outcome.Found).block
        assertEquals(3, block.hitCount)
        assertEquals(listOf("folder/a.txt", "folder/c.txt"), block.files.map { it.path })
        assertEquals("Search \"x\" (3 hits in 2 files of 3 searched) [Normal]", block.header)
        assertEquals("  folder/a.txt (2 hits)", block.files[0].header)
    }

    @Test fun replaceKeepsEachFilesEncodingByteForByte() {
        val bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())
        val utf16 = byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + "old é\r\n".toByteArray(Charsets.UTF_16LE)
        val tree = MemoryTree(mapOf("bom.txt" to bom + "old\r\n".toByteArray(), "wide.txt" to utf16, "keep.txt" to "as is".toByteArray()))
        val outcome = run(tree, "old", "new") as FindInFilesJob.Outcome.Replaced
        assertEquals(2, outcome.count)
        assertArrayEquals(bom + "new\r\n".toByteArray(), tree.files["bom.txt"])
        assertArrayEquals(byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + "new é\r\n".toByteArray(Charsets.UTF_16LE), tree.files["wide.txt"])
        assertEquals(listOf("bom.txt", "wide.txt"), tree.writes)
    }

    @Test fun aParquetFileIsSearchedAsItsTableAndNeverReplaced() {
        val tree = MemoryTree(mapOf("people.parquet" to ParquetSamples.people))
        assertEquals(1, (run(tree, "Dana") as FindInFilesJob.Outcome.Found).block.hitCount)
        assertEquals(0, (run(tree, "Dana", "Tali") as FindInFilesJob.Outcome.Replaced).count)
        assertTrue(tree.writes.isEmpty())
    }

    @Test fun anOpenDocumentIsReplacedInItsEditorAndSaved() {
        val tree = tree("a.txt" to "old on disk")
        val document = open(tree, "a.txt", "old, edited")
        val outcome = run(tree, "old", "new") as FindInFilesJob.Outcome.Replaced
        assertEquals(1, outcome.count)
        assertEquals("new, edited", onMain { document.text })
        assertEquals(listOf<OpenDocument>(document), saved)
        assertTrue("the save function writes it, not the job", tree.writes.isEmpty())
        canSave = false
        val again = run(tree, "new", "newer") as FindInFilesJob.Outcome.Replaced
        assertEquals(listOf("folder/a.txt"), again.unsaved)
        assertEquals("old on disk", tree.text("a.txt"))
    }

    @Test fun aModifiedDocumentUnderAnotherAddressIsNotOverwritten() {
        val tree = tree("a.txt" to "old")
        onMain {
            val document = bench.add("a.txt", "")
            document.uri = Uri.parse("content://another.app/a")
            document.view.send(Sci.SCI_ADDTEXT, 4, "mine")
        }
        val outcome = run(tree, "old", "new") as FindInFilesJob.Outcome.Replaced
        assertEquals(listOf("folder/a.txt"), outcome.failed)
        assertEquals("old", tree.text("a.txt"))
    }

    @Test fun failuresReadOnlyFilesAndUnrepresentableTextAreLeftAlone() {
        val ansi = byteArrayOf('o'.code.toByte(), 'l'.code.toByte(), 'd'.code.toByte(), ' '.code.toByte(), 0xE9.toByte())
        val tree = MemoryTree(mapOf("ansi.txt" to ansi, "full.txt" to "old".toByteArray(), "locked.txt" to "old".toByteArray()))
        tree.failing += "full.txt"
        tree.readOnly += "locked.txt"
        val outcome = run(tree, "old", "😀") as FindInFilesJob.Outcome.Replaced
        assertEquals(0, outcome.count)
        assertEquals(listOf("folder/ansi.txt", "folder/full.txt"), outcome.failed)
        assertArrayEquals(ansi, tree.files["ansi.txt"])
        assertEquals("old", tree.text("locked.txt"))
    }

    @Test fun anInvalidRegexStopsAndCancelKeepsWhatWasDone() {
        val tree = tree("a.txt" to "x", "b.txt" to "x")
        assertEquals(FindInFilesJob.Outcome.InvalidRegex, run(tree, "(", options = SearchOptions(mode = SearchMode.REGEX)))
        val cancelled = Job()
        val outcome = run(tree, "x", "y", cancelled = cancelled, progress = { if (it == 1) cancelled.cancel() }) as FindInFilesJob.Outcome.Replaced
        assertEquals(1, outcome.count)
        assertEquals(listOf("y", "x"), listOf(tree.text("a.txt"), tree.text("b.txt")))
    }

    @Test fun aFileTheExpressionTakesTooLongForIsListedAndNotWritten() {
        val hard = "x x " + "a".repeat(60)
        val tree = tree("a.txt" to hard, "b.txt" to "x", "open.txt" to hard)
        val document = open(tree, "open.txt", hard)
        val regex = SearchOptions(mode = SearchMode.REGEX)
        val outcome = run(tree, "x|(a+)+b", "y", regex) as FindInFilesJob.Outcome.Replaced
        assertEquals(listOf("folder/a.txt", "folder/open.txt"), outcome.left.givenUp)
        assertEquals(1, outcome.count)
        assertEquals(listOf("b.txt"), tree.writes)
        assertEquals(hard, onMain { document.text })
        assertTrue(saved.isEmpty())
        val found = run(tree, "x|(a+)+b", options = regex) as FindInFilesJob.Outcome.Found
        assertEquals(outcome.left, found.left)
    }

    @Test fun silentFilesAreListedAndTooManyInARowEndTheRun() {
        val names = ('a'..'i').map { "$it.txt" }
        val tree = tree(*names.map { it to "x" }.toTypedArray())
        tree.silent += listOf("a.txt", "b.txt", "c.txt:write", "e.txt", "f.txt", "g.txt")
        try {
            val found = run(tree, "x") as FindInFilesJob.Outcome.Found
            assertEquals(listOf("a", "b", "e", "f", "g").map { "folder/$it.txt" }, found.left.silent)
            assertTrue("h.txt is not tried any more", found.left.isStopped)
            assertEquals(2, found.block.hitCount)
            val replaced = run(tree, "x", "y") as FindInFilesJob.Outcome.Replaced
            assertEquals("a write counts too", listOf("a", "b", "c").map { "folder/$it.txt" }, replaced.left.silent)
            assertEquals(0, replaced.count)
        } finally {
            tree.answer.countDown()
        }
    }

    @Test fun cancelDoesNotWaitForASilentFile() {
        val tree = tree("a.txt" to "x", "b.txt" to "x")
        for (silent in listOf("a.txt", "a.txt:write")) {
            tree.silent.clear()
            tree.silent += silent
            val cancelled = Job()
            Handler(Looper.getMainLooper()).postDelayed({ cancelled.cancel() }, 100)
            val time = measureTimeMillis {
                val outcome = run(tree, "x", "y", cancelled = cancelled, patience = 60_000L to 60_000L) as FindInFilesJob.Outcome.Replaced
                assertEquals(if (silent == "a.txt") emptyList<String>() else listOf("folder/a.txt"), outcome.left.silent)
            }
            assertTrue("$time ms", time < 5_000)
        }
        tree.answer.countDown()
        assertEquals("x", tree.text("b.txt"))
    }
}

/** A tree behind a provider, asked as the system's picker hands folders out. */
@RunWith(AndroidJUnit4::class)
class DocumentsTreeTest {
    private class Provider(val root: File) : ContentProvider() {
        var fault: RuntimeException? = null

        private fun file(uri: Uri) = File(root, DocumentsContract.getDocumentId(uri).removePrefix("top").trimStart('/'))

        override fun query(uri: Uri, projection: Array<String>?, selection: String?, args: Array<String>?, order: String?): Cursor {
            fault?.let { throw it }
            val columns = requireNotNull(projection)
            val cursor = MatrixCursor(columns)
            val parent = DocumentsContract.getDocumentId(uri)
            val children = uri.lastPathSegment == "children"
            for (child in if (children) file(uri).listFiles().orEmpty().sorted() else listOf(file(uri))) {
                val values = mapOf(
                    Document.COLUMN_DOCUMENT_ID to if (children) "$parent/${child.name}" else parent,
                    Document.COLUMN_DISPLAY_NAME to child.name,
                    Document.COLUMN_MIME_TYPE to if (child.isDirectory) Document.MIME_TYPE_DIR else "text/plain",
                    Document.COLUMN_SIZE to child.length(),
                    Document.COLUMN_FLAGS to if (child.name.startsWith("locked")) 0 else Document.FLAG_SUPPORTS_WRITE,
                )
                cursor.addRow(columns.map { values[it] })
            }
            return cursor
        }

        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor =
            ParcelFileDescriptor.open(file(uri), ParcelFileDescriptor.parseMode(if (mode == "w") "wt" else mode))

        override fun onCreate() = true
        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, args: Array<String>?) = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<String>?) = 0
    }

    private val folder = File(instrumentation.targetContext.cacheDir, "tree-test")
    private val address = DocumentsContract.buildTreeDocumentUri("app.inkpad.tree", "top")
    private lateinit var provider: Provider
    private lateinit var tree: DocumentsTree

    @Before fun setUp() {
        folder.deleteRecursively()
        File(folder, "top/sub").mkdirs()
        File(folder, "top/a.txt").writeText("old and longer")
        File(folder, "top/locked.txt").writeText("x")
        File(folder, "top/sub/b.txt").writeText("b")
        provider = Provider(File(folder, "top"))
        val resolver = ContentResolver.wrap(provider)
        tree = DocumentsTree(resolver, address, DocumentFiles(resolver, File(folder, "copies")))
    }

    @After fun tearDown() {
        folder.deleteRecursively()
    }

    @Test fun walksReadsAndWrites() {
        val files = FileCollector.files(tree, FileFilter(""), true, false)!!
        assertEquals(listOf("a.txt", "locked.txt", "sub/b.txt"), files.map { it.path })
        assertEquals(listOf(true, false, true), files.map { it.entry.isWritable })
        val first = files[0].entry
        assertEquals("old and longer", String(tree.read(first.id, Patience())))
        tree.write(first.id, "new".toByteArray(), Patience())
        assertEquals("new", File(folder, "top/a.txt").readText())
        assertTrue(tree.isSame(tree.uri(first.id), first.id))
        assertTrue(tree.canIdentify(tree.uri(first.id)))
        assertEquals(false, tree.canIdentify(Uri.parse("content://another.app/a")))
        assertEquals("top", tree.name())
        assertEquals("Notes", DocumentsTree.treeName(DocumentsContract.buildTreeDocumentUri("a", "primary:Documents/Notes")))
    }

    @Test fun aProvidersFailureIsAnIoError() {
        provider.fault = SecurityException("access gone")
        assertThrows(IOException::class.java) { tree.children("top") }
    }
}
