package app.inkpad

import android.content.ContentProvider
import android.content.ContentResolver
import android.content.ContentValues
import android.content.res.AssetFileDescriptor
import android.database.Cursor
import android.database.MatrixCursor
import android.database.sqlite.SQLiteException
import android.net.Uri
import android.os.OperationCanceledException
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import app.inkpad.files.DocumentFiles
import app.inkpad.files.Patience
import app.inkpad.files.SaveException
import app.inkpad.files.StalledException
import app.inkpad.parquet.BytesSource
import app.inkpad.parquet.ParquetTable
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Reading and saving through another app's provider, well behaved or not. */
class DocumentFilesTest {
    /** One file behind a provider whose habits each test sets. */
    private class Provider(val file: File) : ContentProvider() {
        var modes = setOf("r", "rwt", "wt", "w")
        var fault: RuntimeException? = null
        var brokenPipes = 0
        var onWrite = {}
        var shownName = file.name
        var opened = 0
        var streams = false

        /** Bytes of another file before and after this one, as in an archive. */
        var padding = 0

        override fun openAssetFile(uri: Uri, mode: String): AssetFileDescriptor {
            opened++
            if (streams) {
                val (reading, writing) = ParcelFileDescriptor.createReliablePipe()
                thread { ParcelFileDescriptor.AutoCloseOutputStream(writing).use { it.write(file.readBytes()) } }
                return AssetFileDescriptor(reading, 0, AssetFileDescriptor.UNKNOWN_LENGTH)
            }
            if (padding == 0) return AssetFileDescriptor(openFile(uri, mode), 0, AssetFileDescriptor.UNKNOWN_LENGTH)
            val archive = File(file.path + ".archive").apply { writeBytes(ByteArray(padding) + file.readBytes() + ByteArray(padding)) }
            return AssetFileDescriptor(ParcelFileDescriptor.open(archive, ParcelFileDescriptor.MODE_READ_ONLY), padding.toLong(), file.length())
        }

        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
            fault?.let { throw it }
            if (mode !in modes) throw FileNotFoundException("mode $mode")
            if (mode != "r") onWrite()
            if (mode != "r" && brokenPipes > 0) {
                brokenPipes--
                val (reading, writing) = ParcelFileDescriptor.createReliablePipe()
                file.writeText("half")
                reading.closeWithError("connection lost")
                return writing
            }
            // "w" leaves the old end of a longer file, as some providers do.
            return ParcelFileDescriptor.open(
                file,
                when (mode) {
                    "r" -> ParcelFileDescriptor.MODE_READ_ONLY
                    "w" -> ParcelFileDescriptor.MODE_WRITE_ONLY or ParcelFileDescriptor.MODE_CREATE
                    else -> ParcelFileDescriptor.parseMode(mode)
                },
            )
        }

        override fun query(uri: Uri, projection: Array<String>?, selection: String?, args: Array<String>?, order: String?): Cursor =
            MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME)).apply { addRow(arrayOf(shownName)) }

        override fun onCreate() = true
        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, args: Array<String>?) = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<String>?) = 0
    }

    private val folder = File(instrumentation.targetContext.cacheDir, "files-test")
    private val copies = File(folder, "copies")
    private val uri = Uri.parse("content://app.inkpad.test/document")
    private lateinit var provider: Provider
    private lateinit var files: DocumentFiles

    @Before fun setUp() {
        folder.deleteRecursively()
        folder.mkdirs()
        provider = Provider(File(folder, "main.kt")).apply { file.writeText("the old and longer text") }
        files = DocumentFiles(ContentResolver.wrap(provider), copies)
    }

    @After fun tearDown() {
        folder.deleteRecursively()
    }

    private fun assertNoCopyLeft() = assertTrue(copies.list().orEmpty().isEmpty())

    @Test fun readsTheNameAndTheBytes() {
        assertEquals("main.kt", files.name(uri))
        assertArrayEquals("the old and longer text".toByteArray(), files.read(uri))
    }

    @Test fun aShorterTextLeavesNothingOfTheOld() {
        for (modes in listOf(setOf("r", "rwt"), setOf("r", "wt"), setOf("r", "w"))) {
            provider.file.writeText("the old and longer text")
            provider.modes = modes
            files.write(uri, "new".toByteArray())
            assertEquals("$modes", "new", provider.file.readText())
        }
        assertNoCopyLeft()
    }

    @Test fun aLostConnectionPutsTheOldTextBack() {
        provider.brokenPipes = 1
        val failure = assertThrows(SaveException::class.java) { files.write(uri, "new".toByteArray()) }
        assertTrue(failure.restored)
        assertEquals("the old and longer text", provider.file.readText())
        assertNoCopyLeft()
    }

    @Test fun aFailureThatCannotBeUndoneIsToldApart() {
        provider.brokenPipes = 2
        assertFalse(assertThrows(SaveException::class.java) { files.write(uri, "new".toByteArray()) }.restored)
        val copy = files.leftoverCopies().single()
        assertEquals("the only copy of the old text is kept", "the old and longer text", copy.readText())
        assertEquals("main.kt", copy.name)
    }

    @Test fun aReadOnlyFileStaysAsItIs() {
        provider.modes = setOf("r")
        assertTrue("nothing was touched", assertThrows(SaveException::class.java) { files.write(uri, "new".toByteArray()) }.restored)
        assertEquals("the old and longer text", provider.file.readText())
        assertNoCopyLeft()
    }

    @Test fun withoutRoomForACopyTheFileIsNotTouched() {
        folder.resolve("copies").writeText("a file where the folder should be")
        assertTrue(assertThrows(SaveException::class.java) { files.write(uri, "new".toByteArray()) }.restored)
        assertEquals("the old and longer text", provider.file.readText())
    }

    @Test fun aSaveThatWasGivenUpTouchesTheFileNoMore() {
        val patience = Patience(1)
        assertThrows(StalledException::class.java) { runBlocking { patience.run(Dispatchers.IO) { Thread.sleep(700) } } }
        assertThrows(IOException::class.java) { files.write(uri, "new".toByteArray(), patience) }
        assertEquals("the old and longer text", provider.file.readText())
    }

    @Test fun aSaveThatHangsWhileOpeningKeepsLaterOnesAwayUntilItEnds() {
        val answer = CountDownLatch(1)
        provider.onWrite = { answer.await() }
        fun save(text: String) = runBlocking { Patience(300).run(Dispatchers.IO, "write test") { files.write(uri, text.toByteArray(), it) } }
        try {
            assertThrows(StalledException::class.java) { save("first") }
            assertThrows("it would be emptied when the first one goes on", StalledException::class.java) { save("second") }
        } finally {
            answer.countDown()
        }
        provider.onWrite = {}
        // The first save opens the file now, which may empty it, and ends.
        val end = System.currentTimeMillis() + 10_000
        while (true) {
            try {
                save("third")
                break
            } catch (e: StalledException) {
                if (System.currentTimeMillis() > end) throw e
            }
        }
        assertEquals("third", provider.file.readText())
        Thread.sleep(300)
        assertEquals("third", provider.file.readText())
        assertEquals("the old and longer text", files.leftoverCopies().single().readText())
    }

    @Test fun aProvidersNameIsCutAndPlain() {
        provider.shownName = "a\nb".padEnd(5000, 'x')
        assertEquals(255, files.name(uri).length)
        assertTrue(files.name(uri).startsWith("abx"))
    }

    @Test fun theCopyOfASaveUnderWayIsNotOffered() {
        var offered: List<File>? = null
        provider.onWrite = { offered = files.leftoverCopies() }
        files.write(uri, "new".toByteArray())
        assertEquals(emptyList<File>(), offered)
    }

    /** What the document needs, from each kind of provider: a file, a stream, a part of a file. */
    private fun fromEachKind(check: (String) -> Unit) {
        for ((kind, streams, padding) in listOf(Triple("a file", false, 0), Triple("a stream", true, 0), Triple("a part of a file", false, 7))) {
            provider.streams = streams
            provider.padding = padding
            provider.opened = 0
            check(kind)
            assertEquals("$kind is opened once: its provider may have to fetch it each time, or give it only once", 1, provider.opened)
        }
    }

    @Test fun aTextIsReadWithOneOpening() = fromEachKind { kind ->
        val contents = files.contents(uri, "main.kt")
        assertFalse(kind, contents.isTable)
        assertArrayEquals(kind, "the old and longer text".toByteArray(), contents.bytes)
    }

    @Test fun aTextThatOnlyLooksLikeParquetIsReadWhole() {
        val text = "PAR1 is how such a file begins, and it ends with PAR1"
        provider.file.writeText(text)
        fromEachKind { kind -> assertArrayEquals(kind, text.toByteArray(), files.contents(uri, "main.kt").bytes) }
    }

    @Test fun aTableIsReadWithOneOpening() {
        provider.file.writeBytes(ParquetSamples.people)
        val expected = ParquetTable.text(BytesSource(ParquetSamples.people), "people.parquet")!!
        assertTrue(expected.contains("Dana"))
        fromEachKind { kind ->
            val contents = files.contents(uri, "people.parquet")
            assertTrue(kind, contents.isTable)
            assertEquals(kind, expected, String(contents.bytes))
        }
    }

    @Test fun aProvidersFaultIsAnInputError() {
        for (fault in listOf(SecurityException(), IllegalStateException(), NullPointerException(), SQLiteException(), OperationCanceledException())) {
            provider.fault = fault
            assertThrows(IOException::class.java) { files.read(uri) }
            assertThrows(IOException::class.java) { files.contents(uri, "main.kt") }
        }
    }
}
