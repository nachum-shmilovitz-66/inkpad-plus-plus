package app.inkpad

import android.content.ContentProvider
import android.content.ContentResolver
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import app.inkpad.files.DocumentFiles
import app.inkpad.files.SaveException
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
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
            MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME)).apply { addRow(arrayOf(file.name)) }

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

    @Test fun theCopyOfASaveUnderWayIsNotOffered() {
        var offered: List<File>? = null
        provider.onWrite = { offered = files.leftoverCopies() }
        files.write(uri, "new".toByteArray())
        assertEquals(emptyList<File>(), offered)
    }

    @Test fun aProvidersFaultIsAnInputError() {
        for (fault in listOf(SecurityException(), IllegalStateException(), NullPointerException())) {
            provider.fault = fault
            assertThrows(IOException::class.java) { files.read(uri) }
        }
    }
}
