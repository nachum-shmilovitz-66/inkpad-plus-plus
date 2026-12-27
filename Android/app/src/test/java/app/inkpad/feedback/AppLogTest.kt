package app.inkpad.feedback

import app.inkpad.help.temporaryFolder
import java.io.File
import java.time.ZoneOffset
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppLogTest {
    private val folder = temporaryFolder()

    @After
    fun delete() {
        folder.deleteRecursively()
    }

    private fun writer(maxFile: Long = 1000, all: Long = 10_000) = LogWriter(folder, maxFile, all, ZoneOffset.UTC)

    @Test
    fun aLineHasATimeAndStaysOneLine() {
        assertEquals("2027-01-15 08:00:00 +00:00  a b\n", LogWriter.line("a\r\n\nb", 1_800_000_000_000L, ZoneOffset.UTC))
    }

    @Test
    fun whatShouldNotBeThereIsTakenOut() {
        val line = LogWriter.line("Open content://x/secret.txt or /storage/emulated/0/secret.txt for pat@example.com, 1/2 done", 0, ZoneOffset.UTC)
        assertEquals("Open <address> or <path> for <email>, 1/2 done\n", line.substringAfter("  "))
    }

    @Test
    fun aCrashHasNoMessage() {
        writer().writeCrash(IllegalStateException("secret text", IllegalArgumentException("another secret")))
        val text = File(folder, LogWriter.FILE_NAME).readText()
        assertFalse(text, "secret" in text)
        assertTrue(text, "java.lang.IllegalStateException" in text && "caused by java.lang.IllegalArgumentException" in text)
        assertTrue(text, "at app.inkpad.feedback.AppLogTest.aCrashHasNoMessage:" in text)
        assertFalse("only the app's own frames", "org.junit" in text)
    }

    @Test
    fun aNewFileStartsAtTheLimit() {
        val log = writer(maxFile = 100)
        log.write("a".repeat(50), 1000)
        log.write("b".repeat(50), 2000)
        assertEquals(2, folder.list()!!.size)
        assertTrue("b" in log.file.readText() && "a" !in log.file.readText().drop(28))
    }

    @Test
    fun theOldestLogsGoAndOtherFilesStay() {
        for ((index, name) in listOf("a.log", "b.log", "c.log", "a.txt").withIndex()) {
            File(folder, name).apply { writeBytes(ByteArray(100)) }.setLastModified(1_000_000L * (index + 1))
        }
        LogFolder.prune(folder, 200)
        assertEquals(setOf("b.log", "c.log", "a.txt"), folder.list()!!.toSet())
        LogFolder.prune(folder, 0, keep = File(folder, "b.log"))
        assertEquals(setOf("b.log", "a.txt"), folder.list()!!.toSet())
    }

    @Test
    fun aFolderThatCantBeWrittenStopsNothing() {
        val blocked = File(folder, "file").apply { writeText("x") }
        LogWriter(blocked).write("a")
        assertEquals("x", blocked.readText())
    }
}
