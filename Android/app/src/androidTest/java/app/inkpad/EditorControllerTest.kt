package app.inkpad

import android.net.Uri
import app.inkpad.generated.Sci
import app.inkpad.ui.EditorController
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Opening, editing and saving one document, on real files. */
class EditorControllerTest {
    private val folder = File(instrumentation.targetContext.cacheDir, "controller-test")

    @Before fun setUp() {
        folder.deleteRecursively()
        folder.mkdirs()
    }

    @After fun tearDown() {
        folder.deleteRecursively()
    }

    private fun file(name: String, bytes: ByteArray) = File(folder, name).apply { writeBytes(bytes) }

    /** File work runs in place here, so a test is one call on the main thread. */
    private fun controllerTest(work: suspend EditorController.() -> Unit) = onMain {
        val editor = EditorController(instrumentation.targetContext, io = Dispatchers.Unconfined)
        try {
            runBlocking { editor.work() }
        } finally {
            editor.release()
        }
    }

    private fun EditorController.type(text: String) {
        view.send(Sci.SCI_ADDTEXT, text.toByteArray().size.toLong(), text)
    }

    @Test fun startsWithAnEmptyDocument() = controllerTest {
        assertEquals("new 1", name)
        assertFalse(isModified)
        assertEquals("Normal text file", status.language)
        assertEquals("UTF-8", status.encoding)
    }

    @Test fun opensWithTheLanguageEncodingAndLineEndingOfTheFile() = controllerTest {
        val text = "\uFEFFint main() {\r\n}\r\n"
        assertTrue(open(Uri.fromFile(file("main.cpp", text.toByteArray()))))
        assertEquals("main.cpp", name)
        assertEquals("C++ source file", status.language)
        assertEquals("UTF-8-BOM", status.encoding)
        assertEquals("Windows (CR LF)", status.lineEnding)
        assertEquals(3L, status.lines)
        assertFalse(isModified)
        assertFalse(canUndo)
    }

    @Test fun savesWhatWasNotChangedByteForByte() = controllerTest {
        val samples = mapOf(
            "utf8.txt" to "a\nb\r\nc\rש".toByteArray(),
            "utf16.txt" to byteArrayOf(-1, -2) + "héllo\r\n".toByteArray(Charsets.UTF_16LE),
            "ansi.txt" to byteArrayOf(0x63, 0x61, 0x66, 0xE9.toByte(), 0x0A, 0x81.toByte()),
            "empty.txt" to ByteArray(0),
        )
        for ((name, bytes) in samples) {
            val file = file(name, bytes)
            assertTrue(name, open(Uri.fromFile(file)))
            assertTrue(name, save())
            assertArrayEquals(name, bytes, file.readBytes())
        }
    }

    @Test fun savesAChangeInTheFilesEncoding() = controllerTest {
        val file = file("a.txt", byteArrayOf(-1, -2) + "ab".toByteArray(Charsets.UTF_16LE))
        open(Uri.fromFile(file))
        type("ש")
        assertTrue(isModified)
        assertTrue(save())
        assertFalse(isModified)
        assertArrayEquals(byteArrayOf(-1, -2) + "שab".toByteArray(Charsets.UTF_16LE), file.readBytes())
        undo()
        assertTrue("undone past the save", isModified)
    }

    @Test fun aCharacterTheEncodingLacksLeavesTheFileAlone() = controllerTest {
        val bytes = byteArrayOf(0x63, 0x61, 0x66, 0xE9.toByte())
        val file = file("ansi.txt", bytes)
        open(Uri.fromFile(file))
        type("ש")
        assertFalse(save())
        assertTrue(message!!.offersUtf8)
        assertArrayEquals(bytes, file.readBytes())
        convertToUtf8()
        assertTrue(save())
        assertEquals("שcafé", file.readText())
        assertEquals("UTF-8", status.encoding)
    }

    @Test fun saveAsTakesTheNewNameAndItsLanguage() = controllerTest {
        type("print(1)\n")
        assertFalse("no file yet", save())
        val target = File(folder, "script.py")
        assertTrue(saveAs(Uri.fromFile(target)))
        assertEquals("print(1)\n", target.readText())
        assertEquals("script.py", name)
        assertEquals("Python file", status.language)
        assertFalse(isModified)
    }

    @Test fun aMissingFileKeepsTheCurrentText() = controllerTest {
        type("kept")
        assertFalse(open(Uri.fromFile(File(folder, "gone.txt"))))
        assertNotNull(message)
        assertEquals("kept", String(view.utf8()))
        assertNull(uri)
        assertTrue(isModified)
    }
}
