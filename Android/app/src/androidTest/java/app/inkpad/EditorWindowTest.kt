package app.inkpad

import android.content.ContentProvider
import android.content.ContentResolver
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import app.inkpad.app.Document
import app.inkpad.app.EditorWindow
import app.inkpad.app.MemoryValues
import app.inkpad.app.WindowHost
import app.inkpad.app.WindowMenus
import app.inkpad.core.LineEnding
import app.inkpad.core.TextEncoding
import app.inkpad.files.DocumentFiles
import app.inkpad.generated.Sci
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Tabs, views, opening, saving and what survives the end of the app, on real files. */
class EditorWindowTest {
    private val folder = File(instrumentation.targetContext.cacheDir, "window-test")
    private val state = File(folder, "state")
    private val asked = mutableListOf<String>()
    private val windows = mutableListOf<EditorWindow>()

    /** The answer to every question. */
    private var answer = 0
    private var picked = mutableListOf<String>()

    @Before fun setUp() {
        folder.deleteRecursively()
        folder.mkdirs()
    }

    @After fun tearDown() {
        onMain {
            windows.forEach {
                it.scope.cancel()
                it.release()
            }
        }
        folder.deleteRecursively()
    }

    private fun file(name: String, bytes: ByteArray) = File(folder, name).apply { writeBytes(bytes) }
    private fun file(name: String, text: String) = file(name, text.toByteArray())
    private fun uri(file: File): Uri = Uri.fromFile(file)

    /** An app start. File work runs in place, so a test is one call on the main thread. */
    private fun start(
        finished: Boolean = true, files: DocumentFiles = DocumentFiles.of(instrumentation.targetContext), io: CoroutineDispatcher = Dispatchers.Unconfined,
    ): EditorWindow {
        val scope = CoroutineScope(SupervisorJob() + if (io == Dispatchers.Unconfined) io else Dispatchers.Main)
        val window = EditorWindow(instrumentation.targetContext, scope, state, values, io = io, files = files)
        windows += window
        window.features = listOf(WindowMenus(window).also { it.register(window.commands) })
        window.host = object : WindowHost {
            override fun pickFiles() = Unit
            override fun pickPlace(name: String) {
                picked += name
            }
            override fun share(file: File) = Unit
            override fun pickFolder(onPicked: (Uri) -> Unit) = Unit
            override fun pickFile(onPicked: (Uri) -> Unit) = Unit
        }
        window.does { restoreLastRun() }
        if (finished) window.finishRestoring()
        return window
    }

    private val values = MemoryValues()

    /** Another app's file; [onOpen] runs while it is read or written, as when the user goes on typing. */
    private class SlowProvider(val file: File) : ContentProvider() {
        var onOpen: (String) -> Unit = {}

        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
            onOpen(mode)
            return ParcelFileDescriptor.open(file, ParcelFileDescriptor.parseMode(mode))
        }

        override fun query(uri: Uri, projection: Array<String>?, selection: String?, args: Array<String>?, order: String?): Cursor =
            MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME)).apply { addRow(arrayOf(file.name)) }

        override fun onCreate() = true
        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, args: Array<String>?) = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<String>?) = 0
    }

    private val lent = Uri.parse("content://app.inkpad.test/lent")
    private fun start(provider: SlowProvider) = start(files = DocumentFiles(ContentResolver.wrap(provider), File(folder, "copies")))

    /** Runs the work and answers what it asks. */
    private fun EditorWindow.does(work: suspend EditorWindow.() -> Unit) {
        scope.launch { work() }
        while (questions.isNotEmpty()) questions.first().let {
            asked += it.title
            answer(it, minOf(answer, it.buttons.lastIndex))
        }
    }

    private fun EditorWindow.opens(file: File): Document {
        does { openFile(uri(file)) }
        return active
    }

    private fun Document.type(text: String) {
        view.send(Sci.SCI_APPENDTEXT, text.toByteArray().size.toLong(), text)
        refresh()
    }

    private val Document.text get() = String(view.utf8())
    private fun EditorWindow.names(view: Int = 0) = panes[view].tabs.items.map { it.name }
    private fun test(work: () -> Unit) = onMain(work)

    // Opening and saving

    @Test fun opensWithTheLanguageEncodingAndLineEndingOfTheFile() = test {
        val window = start()
        assertEquals(listOf("new 1"), window.names())
        val document = window.opens(file("main.cpp", "\uFEFFint main() {\r\n}\r\n"))
        assertEquals("an untouched new document gives its place", listOf("main.cpp"), window.names())
        assertEquals("C++ source file", document.status.language)
        assertEquals("UTF-8-BOM", document.status.encoding)
        assertEquals("Windows (CR LF)", document.status.lineEnding)
        assertEquals(3L, document.status.lines)
        assertFalse(document.isModified || document.canUndo)
        assertEquals("main.cpp", window.recent.files.single().name)
    }

    @Test fun openingAnOpenFileShowsItsTab() = test {
        val window = start()
        val a = window.opens(file("a.txt", "a"))
        window.opens(file("b.txt", "b"))
        assertSame(a, window.opens(File(folder, "a.txt")))
        assertEquals(listOf("a.txt", "b.txt"), window.names())
    }

    @Test fun savesWhatWasNotChangedByteForByte() = test {
        val window = start()
        val samples = mapOf(
            "utf8.txt" to "a\nb\r\nc\rש".toByteArray(),
            "utf16.txt" to byteArrayOf(-1, -2) + "héllo\r\n".toByteArray(Charsets.UTF_16LE),
            "ansi.txt" to byteArrayOf(0x63, 0x61, 0x66, 0xE9.toByte(), 0x0A, 0x81.toByte()),
            "empty.txt" to ByteArray(0),
        )
        for ((name, bytes) in samples) {
            val file = file(name, bytes)
            window.opens(file)
            window.does { assertTrue(save(active)) }
            assertArrayEquals(name, bytes, file.readBytes())
        }
        assertEquals(emptyList<String>(), asked)
    }

    @Test fun savesAChangeInTheFilesEncodingAndUndoPastItIsAChange() = test {
        val file = file("a.txt", byteArrayOf(-1, -2) + "ab".toByteArray(Charsets.UTF_16LE))
        val window = start()
        val document = window.opens(file)
        document.type("ש")
        assertTrue(document.isModified)
        window.does { save(active) }
        assertFalse(document.isModified)
        assertArrayEquals(byteArrayOf(-1, -2) + "abש".toByteArray(Charsets.UTF_16LE), file.readBytes())
        document.view.send(Sci.SCI_UNDO)
        assertTrue(document.isModified)
    }

    @Test fun aCharacterTheEncodingLacksIsAskedAbout() = test {
        val bytes = byteArrayOf(0x63, 0x61, 0x66, 0xE9.toByte())
        val file = file("ansi.txt", bytes)
        val window = start()
        window.opens(file).type("ש")
        answer = 1
        window.does { assertFalse(save(active)) }
        assertArrayEquals(bytes, file.readBytes())
        answer = 0
        window.does { assertTrue(save(active)) }
        assertEquals("caféש", file.readText())
        assertEquals("UTF-8", window.active.status.encoding)
    }

    @Test fun aNewDocumentAsksForItsPlaceAndTakesTheLanguageOfItsName() = test {
        val window = start()
        window.active.type("print(1)\n")
        var saved = false
        window.does { saved = save(active) }
        assertEquals(listOf("new 1.txt"), picked)
        val target = File(folder, "script.py")
        window.onPlaceChosen(uri(target))
        assertTrue(saved)
        assertEquals("print(1)\n", target.readText())
        assertEquals("script.py", window.active.name)
        assertEquals("Python file", window.active.status.language)
        window.does { saved = saveAs(active) }
        window.onPlaceChosen(null)
        assertFalse("cancelled", saved)
    }

    @Test fun saveAsKeepsToTheDocumentItWasChosenFor() = test {
        val window = start()
        window.opens(file("a.txt", "text of a"))
        window.does { saveAs(active) }
        window.opens(file("b.txt", "text of b"))
        val target = File(folder, "copy.txt")
        window.onPlaceChosen(uri(target))
        assertEquals("text of a", target.readText())
        assertEquals(listOf("copy.txt", "b.txt"), window.names())
    }

    @Test fun aPlaceChosenWhileAndroidEndedTheAppIsStillUsed() = test {
        val first = start()
        first.active.type("text")
        first.does { saveAs(active) }
        val waiting = first.savingAs
        first.onLeave()
        val second = start()
        second.savingAs = waiting
        val target = File(folder, "late.txt")
        second.onPlaceChosen(uri(target))
        assertEquals("text", target.readText())
        assertEquals(listOf("late.txt"), second.names())
        assertFalse(second.active.isModified)
    }

    @Test fun aMissingFileIsReportedAndLeavesTheRecentFiles() = test {
        val window = start()
        window.active.type("kept")
        window.does { assertNull(openFile(uri(File(folder, "gone.txt")))) }
        assertEquals(listOf("Can’t open the file"), asked)
        assertEquals("kept", window.active.text)
        val file = file("a.txt", "a")
        window.opens(file)
        file.delete()
        window.does { close(active) }
        window.does { openRecent(recent.files.single()) }
        assertTrue(window.recent.files.isEmpty())
    }

    @Test fun textTypedWhileTheFileIsWrittenIsNotClosedAway() = test {
        val provider = SlowProvider(file("lent.txt", "one"))
        val window = start(provider)
        window.does { openFile(lent) }
        window.active.type("!")
        var more = 1
        provider.onOpen = { mode -> if (mode != "r" && more-- > 0) window.active.type("?") }
        window.does { assertTrue(close(active)) }
        assertEquals("asked again, and saved again", 2, asked.size)
        assertEquals("one!?", provider.file.readText())
    }

    @Test fun textTypedWhileTheFileIsReadAgainIsNotReplaced() = test {
        val provider = SlowProvider(file("lent.txt", "one"))
        val window = start(provider)
        window.does { openFile(lent) }
        provider.onOpen = { window.active.type("?") }
        answer = 1
        window.does { reload(active) }
        assertEquals(listOf("Reload “lent.txt”?"), asked)
        assertEquals("one?", window.active.text)
        provider.onOpen = {}
        answer = 0
        window.does { reload(active) }
        assertEquals("one", window.active.text)
    }

    @Test fun aFileThatNeverArrivesDoesNotKeepOthersFromBeingSaved() {
        val answer = CountDownLatch(1)
        val provider = SlowProvider(file("lent.txt", "one"))
        val window = onMain { start(files = DocumentFiles(ContentResolver.wrap(provider), File(folder, "copies")), io = Dispatchers.IO) }
        fun waitFor(what: () -> Boolean) {
            val end = System.currentTimeMillis() + 10_000
            while (!onMain(what)) check(System.currentTimeMillis() < end) { "Waited in vain; asked: ${onMain { window.questions.map { it.title + it.text } }}" }.also { Thread.sleep(20) }
        }
        val isFirst = AtomicBoolean(true)
        provider.onOpen = { if (isFirst.getAndSet(false)) answer.await() }
        try {
            onMain { window.scope.launch { window.openFile(lent) } }
            Thread.sleep(200)
            onMain {
                window.active.type("typed meanwhile")
                window.scope.launch { window.saveAs(window.active) }
            }
            waitFor { picked.isNotEmpty() }
            onMain { window.onPlaceChosen(Uri.parse("content://app.inkpad.test/mine")) }
            waitFor { !window.active.isModified }
            assertEquals("typed meanwhile", provider.file.readText())
        } finally {
            answer.countDown()
        }
    }

    @Test fun aSaveThatOutlivesTheWindowStillReachesItsFile() {
        val answer = CountDownLatch(1)
        val provider = SlowProvider(file("lent.txt", "one"))
        val window = onMain { start(files = DocumentFiles(ContentResolver.wrap(provider), File(folder, "copies")), io = Dispatchers.IO) }
        onMain { window.scope.launch { window.openFile(lent) } }
        while (onMain { window.active.uri } == null) Thread.sleep(20)
        provider.onOpen = { answer.await() }
        val save = onMain {
            window.active.type(" two")
            window.scope.launch { window.save(window.active) }
        }
        Thread.sleep(200)
        onMain {
            window.scope.cancel()
            window.release()
        }
        answer.countDown()
        runBlocking { save.join() }
        assertEquals("one two", provider.file.readText())
    }

    @Test fun twoTabsNeverHaveTheSameFile() = test {
        val window = start()
        val a = file("a.txt", "a")
        window.opens(a)
        val other = window.newDocument()
        other.type("other")
        var saved = true
        window.does { saved = saveAs(other) }
        window.onPlaceChosen(uri(a))
        while (window.questions.isNotEmpty()) window.answer(window.questions.first(), 0)
        assertFalse(saved)
        assertEquals("a", a.readText())
        assertNull(other.uri)
    }

    @Test fun aPlaceChosenForAnUnchangedFileIsUsedAfterAndroidEndedTheApp() = test {
        val first = start()
        first.opens(file("a.txt", "text of a"))
        first.does { saveAs(active) }
        val waiting = first.savingAs
        first.onLeave()
        val second = start()
        second.savingAs = waiting
        val target = File(folder, "copy.txt")
        second.onPlaceChosen(uri(target))
        assertEquals("text of a", target.readText())
        second.savingAs = "nobody"
        second.does { onPlaceChosen(uri(target)) }
        assertEquals("told when there is nothing to write", listOf("The file wasn’t saved"), asked)
    }

    // Closing

    @Test fun closingAChangedTabAsks() = test {
        val file = file("a.txt", "one")
        val window = start()
        window.opens(file).type("!")
        answer = 2
        window.does { assertFalse(close(active)) }
        assertEquals("cancelled", listOf("a.txt"), window.names())
        answer = 0
        window.does { assertTrue(close(active)) }
        assertEquals("one!", file.readText())
        assertEquals("the last tab leaves a new one", listOf("new 2"), window.names())
        window.active.type("x")
        answer = 1
        window.does { assertTrue(close(active)) }
        assertEquals(listOf("new 3"), window.names())
    }

    @Test fun closeAllStopsAtTheFirstOneKept() = test {
        val window = start()
        window.opens(file("a.txt", "a"))
        window.opens(file("b.txt", "b")).type("!")
        window.opens(file("c.txt", "c"))
        answer = 2
        window.does { close(allDocuments) }
        assertEquals(listOf("b.txt", "c.txt"), window.names())
    }

    // Two views

    @Test fun aCloneSharesTheTextAndClosingItAsksNothing() = test {
        val window = start()
        val original = window.opens(file("a.txt", "one"))
        window.cloneToOtherView()
        val clone = window.active
        assertEquals(1, window.activeView)
        assertTrue(clone.isClone)
        assertEquals("a clone is no document of its own", listOf(original), window.openDocuments)
        clone.type(" two")
        original.refresh()
        assertEquals("one two", original.text)
        assertTrue(original.isModified)
        window.cloneToOtherView()
        assertSame("cloning it again shows its twin", original, window.active)
        window.does { close(clone) }
        assertEquals(emptyList<String>(), asked)
        assertFalse(window.isSplit)
        assertEquals("one two", original.text)
    }

    @Test fun closingTheOriginalLeavesTheCloneAsTheOwner() = test {
        val window = start()
        val original = window.opens(file("a.txt", "one"))
        window.cloneToOtherView()
        val clone = window.active
        window.does { close(original) }
        assertFalse(clone.isClone || window.isSplit)
        assertSame(clone, window.active)
        clone.type("!")
        window.does { save(active) }
        assertEquals("one!", File(folder, "a.txt").readText())
    }

    @Test fun savingAndConvertingAClone() = test {
        val file = file("a.txt", "one\n")
        val window = start()
        val original = window.opens(file)
        window.cloneToOtherView()
        window.convert(window.active, TextEncoding.Utf8Bom)
        window.convert(window.active, LineEnding.CRLF)
        assertTrue(original.isModified && window.active.isModified)
        assertEquals("Windows (CR LF)", original.status.lineEnding)
        window.does { save(active) }
        assertEquals("\uFEFFone\r\n", file.readText())
        assertFalse(original.isModified || window.active.isModified)
        window.active.isReadOnly = true
        assertTrue("the lock is the document's", original.isReadOnly)
    }

    @Test fun movingToTheOtherViewAndBack() = test {
        val window = start()
        window.moveToOtherView()
        assertFalse("the only tab stays", window.isSplit)
        window.opens(file("a.txt", "a"))
        window.opens(file("b.txt", "b"))
        window.moveToOtherView()
        assertEquals(listOf("a.txt") to listOf("b.txt"), window.names(0) to window.names(1))
        window.switchToOtherView()
        assertEquals("a.txt", window.active.name)
        window.moveToOtherView()
        assertEquals("the main view is never the empty one", listOf("b.txt", "a.txt"), window.names(0))
        assertFalse(window.isSplit)
        window.cloneToOtherView()
        window.moveToOtherView()
        assertNull("moving a clone closes it", window.active.twin)
        assertFalse(window.isSplit)
    }

    @Test fun synchronizedScrollingKeepsTheOffset() = test {
        val window = start()
        val text = (1..500).joinToString("\n")
        for (name in listOf("a.txt", "b.txt")) window.opens(file(name, text)).view.let {
            it.measure(android.view.View.MeasureSpec.makeMeasureSpec(600, 1 shl 30), android.view.View.MeasureSpec.makeMeasureSpec(600, 1 shl 30))
            it.layout(0, 0, 600, 600)
        }
        window.moveToOtherView()
        val (main, other) = window.panes.map { it.tabs.active!!.view }
        other.send(Sci.SCI_SETFIRSTVISIBLELINE, 10)
        window.commands.perform("toggleSyncVerticalScrolling:#0")
        other.send(Sci.SCI_SETFIRSTVISIBLELINE, 100)
        other.picture()
        assertEquals(90L, main.send(Sci.SCI_GETFIRSTVISIBLELINE))
    }

    private fun android.view.View.picture() =
        draw(android.graphics.Canvas(android.graphics.Bitmap.createBitmap(width, height, android.graphics.Bitmap.Config.ARGB_8888)))

    // Changes by other programs

    @Test fun aFileChangedElsewhereIsReloadedAfterAsking() = test {
        val file = file("a.txt", "one")
        val window = start()
        window.opens(file)
        window.does { checkDisk() }
        assertEquals(emptyList<String>(), asked)
        file.setLastModified(file.lastModified() + 5000)
        window.does { checkDisk() }
        assertEquals("a new time alone is no change", emptyList<String>(), asked)
        file.writeText("changed")
        window.does { checkDisk() }
        assertEquals(listOf("“a.txt” was changed by another program"), asked)
        assertEquals("changed", window.active.text)
        assertFalse(window.active.isModified)
        window.active.type("!")
        window.does { save(active) }
        window.does { checkDisk() }
        assertEquals("our own save is none", 1, asked.size)
    }

    @Test fun keepingMyTextLeavesItUnsaved() = test {
        val file = file("a.txt", "one")
        val window = start()
        window.opens(file)
        file.writeText("changed")
        answer = 1
        window.does { checkDisk() }
        window.does { checkDisk() }
        assertEquals("asked once", 1, asked.size)
        assertEquals("one", window.active.text)
        assertTrue(window.active.isModified)
    }

    @Test fun aDeletedFileIsKeptOrClosed() = test {
        val file = file("a.txt", "one")
        val window = start()
        window.opens(file)
        file.delete()
        answer = 1
        window.does { checkDisk() }
        window.does { checkDisk() }
        assertEquals("asked once", 1, asked.size)
        assertTrue(window.active.isModified)
        window.does { save(active) }
        assertEquals("one", file.readText())
        file.delete()
        answer = 0
        window.does { checkDisk() }
        assertEquals(listOf("new 2"), window.names())
    }

    // Between launches

    @Test fun tabsComeBackWhereTheyWereLeft() = test {
        val first = start()
        first.opens(file("a.txt", "a\nb\nc")).restoreViewport(2, 0)
        first.active.bookmarks = listOf(1)
        first.active.chooseLanguage(first.data.catalog.language("cpp")!!)
        first.opens(file("b.txt", "b"))
        first.opens(file("c.txt", "c"))
        first.moveToOtherView()
        first.focus(first.panes[0].tabs.items[0])
        first.cloneToOtherView()
        first.focus(first.panes[0].tabs.items[0])
        first.onLeave()
        File(folder, "b.txt").delete()
        val second = start()
        assertEquals(listOf("a.txt") to listOf("c.txt", "a.txt"), second.names(0) to second.names(1))
        assertEquals("a.txt", second.active.name)
        assertEquals(0, second.activeView)
        assertEquals(2L, second.active.caret)
        assertEquals(listOf(1L), second.active.bookmarks)
        assertEquals("cpp", second.active.language.name)
        assertTrue(second.panes[1].tabs.items[1].isClone)
        assertEquals("“b.txt” could not be opened again.", second.statusLine)
    }

    @Test fun unsavedTextComesBackInItsTabs() = test {
        val a = file("a.txt", "on disk")
        val first = start()
        first.opens(a).type(" and more")
        first.newDocument().type("שלום, unsaved")
        first.active.chooseLanguage(first.data.catalog.language("cpp")!!)
        first.active.restoreViewport(4, 0)
        first.opens(file("b.txt", "b"))
        first.select(0, 1)
        first.onLeave()

        val second = start()
        assertEquals("in their places", listOf("a.txt", "new 2", "b.txt"), second.names())
        assertEquals("on disk and more", second.panes[0].tabs.items[0].text)
        assertEquals("the active tab", "new 2", second.active.name)
        assertEquals("שלום, unsaved", second.active.text)
        assertEquals("cpp", second.active.language.name)
        assertEquals(4L, second.active.caret)
        assertEquals("nothing was written to the file", "on disk", a.readText())
        assertEquals("numbers go on", "new 3", second.newDocument().name)
        second.select(0, 0)
        assertTrue(second.active.isModified)
        second.active.view.send(Sci.SCI_UNDO)
        assertEquals("one Undo goes back to the file's text", "on disk", second.active.text)
        assertFalse(second.active.isModified)
        second.active.view.send(Sci.SCI_REDO)
        second.onLeave()
        assertEquals("a second restart", "on disk and more", start().panes[0].tabs.items[0].text)
    }

    @Test fun savedAndDiscardedTextDoesNotComeBack() = test {
        val first = start()
        first.opens(file("a.txt", "one")).type(" two")
        first.newDocument().type("discard me")
        first.onLeave()
        answer = 1
        first.does { close(active) }
        first.does { save(active) }
        first.onLeave()
        assertEquals(listOf("index.json"), File(state, "Unsaved").list()!!.toList())
        val second = start()
        assertEquals(listOf("a.txt"), second.names())
        assertFalse(second.active.isModified)
    }

    @Test fun textOfADeletedFileComesBackAndOfAChangedOneIsAskedAbout() = test {
        val (a, b) = file("a.txt", "one") to file("b.txt", "one")
        val first = start()
        first.opens(a).type(" two")
        first.opens(b).type(" mine")
        first.onLeave()
        a.delete()
        b.writeText("changed elsewhere")
        val second = start()
        assertEquals(listOf("a.txt", "b.txt"), second.names())
        assertNull("nothing was lost, so nothing is said", second.statusLine)
        answer = 1
        second.does { checkDisk() }
        assertEquals(listOf("“b.txt” was changed by another program"), asked)
        assertEquals("one mine", second.active.text)
        second.select(0, 0)
        second.does { save(active) }
        assertEquals("one two", a.readText())
    }

    @Test fun encodingLineEndingAndTheOtherViewComeBackUnsaved() = test {
        val first = start()
        first.opens(file("a.txt", "one"))
        first.convert(first.active, TextEncoding.Utf16LE)
        first.cloneToOtherView()
        first.newDocument().type("x")
        first.convert(first.active, TextEncoding.Utf8Bom)
        first.convert(first.active, LineEnding.CRLF)
        first.onLeave()
        val second = start()
        assertEquals(listOf("a.txt", "new 2"), second.names(1))
        assertEquals("UTF-16 LE BOM", second.panes[0].tabs.active!!.format.encoding.statusName)
        assertTrue("a conversion is unsaved too", second.panes[0].tabs.active!!.isModified)
        assertEquals("UTF-8-BOM", second.active.format.encoding.statusName)
        assertEquals(LineEnding.CRLF, second.active.lineEnding)
    }

    @Test fun anInterruptedStartAsksFirst() = test {
        val first = start()
        first.opens(file("a.txt", "a")).type("!")
        first.onLeave()
        start(finished = false)
        val third = start()
        assertEquals(listOf("Open your last files again?"), asked)
        assertEquals("a!", third.active.text)
        assertEquals("a good start is not asked about", listOf("a.txt"), start().names())
        assertEquals(1, asked.size)
    }

    @Test fun notOpeningAgainKeepsTheTextAsRecovered() = test {
        val first = start()
        first.active.type("precious")
        first.onLeave()
        start(finished = false)
        answer = 1
        val third = start()
        assertEquals("", third.active.text)
        assertEquals(listOf("new 1.txt"), third.recoveredTexts().map { it.name })
        third.does { openRecovered(recoveredTexts().first()) }
        assertEquals("precious", third.active.text)
        assertTrue(third.active.isModified)
        assertTrue(third.recoveredTexts().isEmpty())
        third.onLeave()
        assertEquals("precious", start().active.text)
        assertEquals(1, asked.size)
    }

    @Test fun aTextThatCannotBeReadIsPutAside() = test {
        val first = start()
        first.active.type("one")
        first.newDocument().type("two")
        first.onLeave()
        val text = File(state, "Unsaved/${first.active.unsavedId}.txt")
        text.setReadable(false)
        val second = start()
        assertEquals("one", second.active.text)
        assertEquals(listOf("Recovered Text"), asked)
        assertEquals(listOf("new 2.txt"), second.recoveredTexts().map { it.name })
        second.recoveredTexts().single().let {
            it.setReadable(true)
            assertEquals("two", it.readText())
        }
    }

    @Test fun aTextIsWrittenOnlyWhenItChanged() = test {
        val window = start()
        window.active.type("one")
        window.keepUnsaved()
        val text = File(state, "Unsaved/${window.active.unsavedId}.txt")
        assertEquals("one", text.readText())
        text.writeText("marker")
        window.active.restoreViewport(1, 0)
        window.keepUnsaved()
        assertEquals("only the caret moved", "marker", text.readText())
        window.active.type("!")
        window.keepUnsaved()
        assertEquals("one!", text.readText())
    }
}
