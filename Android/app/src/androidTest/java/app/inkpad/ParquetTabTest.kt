package app.inkpad

import android.content.Intent
import android.net.Uri
import android.util.Base64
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Small Parquet files; the reader's own tests write theirs with ParquetBuilder. */
object ParquetSamples {
    /** Columns id and name; the names are Dana, none and שלום. */
    val people: ByteArray get() = Base64.decode(PEOPLE, Base64.DEFAULT)

    /** One column "only" with one number. */
    val only: ByteArray get() = Base64.decode(ONLY, Base64.DEFAULT)
    private const val PEOPLE = "UEFSMQYCAAYEMAYGMAwKBgIGBgQABgYGBggGAAAHAAAAAAAAAAgAAAAAAAAAsAQAAAAAAAAGAgAGBDQGBjQMCgYCBgYEAAYGBgYIBgAAAgAAAA" +
        "MFBAAAAERhbmEIAAAA16nXnNeV150GAgIJBDwGBgAICAZzY2hlbWEGCgQABgIEBgYACAgCaWQABgIMBgYCCAgEbmFtZQYMAAAGBgYJCBwJAiwG" +
        "BAgMBgYCAAYIAAYKBgYMYgYOYgYSCAAABgRqDAYGAgAGCAAGCgYGDGYGDmYGEmoAAAYEAAYGBgAIDAV0ZXN0cwB+AAAAUEFSMQ=="
    private const val ONLY = "UEFSMQYCAAYECAYGCAwKBgICBgQABgYGBggGAAAFAAAABgICCQQsBgYACAgGc2NoZW1hBgoCAAYCAgYGAAgIBG9ubHkABgYCCQgcCQIcBgQIDA" +
        "YGAgAGCAAGCgIGDDoGDjoGEggAAAYEAAYGAgAIDAV0ZXN0cwBWAAAAUEFSMQ=="
}

/** #23: a Parquet file in a tab: its table, read-only, never written into the file. */
class ParquetTabTest {
    private val context = instrumentation.targetContext
    private val folder = File(context.cacheDir, "parquet-test")
    private val file = File(folder, "people.parquet")
    private val windows = mutableListOf<EditorWindow>()
    private val told = mutableListOf<String>()
    private val picked = mutableListOf<String>()
    private var answer = 0

    @Before fun setUp() {
        folder.deleteRecursively()
        folder.mkdirs()
        file.writeBytes(ParquetSamples.people)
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

    private fun start(): EditorWindow {
        val window = EditorWindow(
            context, CoroutineScope(SupervisorJob() + Dispatchers.Unconfined), File(folder, "state"), MemoryValues(),
            io = Dispatchers.Unconfined, files = DocumentFiles.of(context),
        )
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
        window.finishRestoring()
        return window
    }

    private fun EditorWindow.does(work: suspend EditorWindow.() -> Unit) {
        scope.launch { work() }
        while (questions.isNotEmpty()) questions.first().let {
            told += it.text
            answer(it, minOf(answer, it.buttons.lastIndex))
        }
    }

    private fun EditorWindow.opens(file: File): Document {
        does { openFile(Uri.fromFile(file)) }
        return active
    }

    private val Document.text get() = String(view.utf8())
    private val Document.isLocked get() = view.send(Sci.SCI_GETREADONLY) == 1L

    @Test fun aTableIsReadOnlyWhateverTheUserToggles() = onMain {
        val document = start().opens(file)
        assertTrue(document.text, "Dana" in document.text && "שלום" in document.text)
        assertTrue(document.isTable && document.isReadOnly && document.isLocked && !document.isModified)
        document.isReadOnly = true
        document.isReadOnly = false
        document.convertEncoding(TextEncoding.Utf16LE)
        document.convertLineEndings(LineEnding.CRLF)
        assertTrue(document.isReadOnly && document.isLocked && !document.isModified)
        assertEquals(TextEncoding.Utf8, document.format.encoding)
    }

    @Test fun savingAsksForAnotherFileAndLeavesTheTable() = onMain {
        val window = start()
        val document = window.opens(file)
        window.does { save(document) }
        assertEquals(listOf("people.txt"), picked)
        window.does { onPlaceChosen(Uri.fromFile(file)) }
        assertTrue(told.toString(), told.last().contains("only its text is shown"))
        assertArrayEquals(ParquetSamples.people, file.readBytes())
        assertTrue(document.isTable)

        // The same bytes under an address that doesn't give the file away, as another app's picker has it.
        val alias = File(folder, "alias").apply { writeBytes(ParquetSamples.people) }
        window.does { save(document) }
        window.does { onPlaceChosen(Uri.fromFile(alias)) }
        assertTrue(told.toString(), told.last().contains("only its text is shown"))
        assertArrayEquals(ParquetSamples.people, alias.readBytes())
        assertTrue(document.isTable)

        val copy = File(folder, "people.txt")
        window.does { save(document) }
        window.does { onPlaceChosen(Uri.fromFile(copy)) }
        assertEquals(document.text, copy.readText())
        assertEquals("people.txt", document.name)
        assertFalse(document.isTable || document.isReadOnly || document.isLocked || document.isModified)
        assertArrayEquals(ParquetSamples.people, file.readBytes())
    }

    @Test fun aCloneIsReadOnlyToo() = onMain {
        val window = start()
        val document = window.opens(file)
        window.cloneToOtherView()
        val clone = checkNotNull(document.twin)
        assertTrue(clone.isTable && clone.isReadOnly && document.isLocked)
        window.does { save(clone) }
        window.does { onPlaceChosen(Uri.fromFile(File(folder, "people.txt"))) }
        assertFalse(clone.isTable || clone.isReadOnly || document.isReadOnly)
    }

    @Test fun reloadFollowsTheFile() = onMain {
        val window = start()
        val document = window.opens(file)
        file.writeBytes(ParquetSamples.only)
        window.does { reload(document) }
        assertTrue(document.isTable && "only" in document.text && "Dana" !in document.text)
        file.writeText("plain")
        window.does { reload(document) }
        assertEquals("plain", document.text)
        assertFalse(document.isTable || document.isReadOnly || document.isLocked)
    }

    @Test fun aChangeElsewhereIsToldAndADeletedFileLeavesItsText() = onMain {
        val window = start()
        val document = window.opens(file)
        file.setLastModified(file.lastModified() + 5_000)
        window.does { checkDisk() }
        assertEquals("a new time alone is no change", emptyList<String>(), told)
        file.writeBytes(ParquetSamples.only)
        file.setLastModified(file.lastModified() + 9_000)
        answer = 1
        window.does { checkDisk() }
        assertEquals(1, told.size)
        assertTrue("not reloaded, and still the table", document.isTable && !document.isModified && "Dana" in document.text)

        file.delete()
        window.does { checkDisk() }
        assertTrue(document.isModified)
        assertFalse(document.isTable || document.isReadOnly)
        assertEquals("without the address of the Parquet file", null, document.uri)
        assertEquals("people.txt", window.suggestedName(document))
    }

    @Test fun aTableComesBackAsATable() = onMain {
        start().apply {
            opens(file)
            onLeave()
        }
        val document = start().active
        assertEquals("people.parquet", document.name)
        assertTrue(document.isTable && "Dana" in document.text)
    }

    @Test fun aDamagedFileSaysWhy() = onMain {
        val window = start()
        val broken = File(folder, "broken.parquet").apply { writeBytes("PAR1".toByteArray() + ByteArray(50) { 0xEE.toByte() } + "PAR1".toByteArray()) }
        window.opens(broken)
        assertTrue(told.toString(), told.single().startsWith("The Parquet file “broken.parquet” is damaged or cut off"))
        window.opens(File(folder, "secret.parquet").apply { writeBytes("PARE".toByteArray() + ByteArray(50) + "PARE".toByteArray()) })
        assertTrue(told.toString(), "is encrypted" in told.last())
    }

    /** Whatever type another app gives, the app is offered for a Parquet file, and not for a photo. */
    @Test fun otherAppsOfferInkpadForParquetFiles() {
        fun offers(action: String, address: String, type: String?): Boolean {
            val intent = Intent(action).setPackage(context.packageName).addCategory(Intent.CATEGORY_DEFAULT)
            if (action == Intent.ACTION_VIEW) intent.setDataAndType(Uri.parse(address), type) else intent.type = type
            return context.packageManager.queryIntentActivities(intent, 0).isNotEmpty()
        }
        val types = listOf(
            "application/octet-stream", "application/vnd.apache.parquet", "application/x-parquet", "application/parquet", "application/unknown",
            "binary/octet-stream",
        )
        for (type in types) {
            assertTrue(type, offers(Intent.ACTION_VIEW, "content://com.chat.files/attachment/17", type))
            assertTrue(type, offers(Intent.ACTION_SEND, "", type))
        }
        for (name in listOf("orders.parquet", "part-0.snappy.parquet", "a.b.c.parquet")) {
            assertTrue(name, offers(Intent.ACTION_VIEW, "content://com.chat.files/x/$name", "chemical/x-unheard-of"))
            assertTrue("$name without a type", offers(Intent.ACTION_VIEW, "content://com.chat.files/x/$name", null))
        }
        assertFalse(offers(Intent.ACTION_VIEW, "content://com.chat.files/x/photo.jpg", "image/jpeg"))
    }
}
