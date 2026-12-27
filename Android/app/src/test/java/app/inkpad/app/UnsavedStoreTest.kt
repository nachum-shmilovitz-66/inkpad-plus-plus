package app.inkpad.app

import java.io.File
import java.util.UUID
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class UnsavedStoreTest {
    @get:Rule val temporary = TemporaryFolder()
    private val folder get() = File(temporary.root, "store")
    private fun id() = UUID.randomUUID().toString()
    private fun document(id: String) = UnsavedDocument(id = id, encoding = "UTF-8", lineEnding = 2, language = "normal")
    private fun UnsavedStore.texts() = load().map { String(text(it)) }

    @Test fun keepsExactlyWhatItIsGiven() {
        val store = UnsavedStore(folder)
        val (one, two) = id() to id()
        assertEquals(true, store.save(1, listOf(document(one), document(two)), mapOf(one to "one".toByteArray(), two to "two".toByteArray())))
        assertEquals(listOf("one", "two"), store.texts())
        assertEquals("an unchanged text isn't given again", true, store.save(2, listOf(document(two)), emptyMap()))
        assertEquals(listOf("two"), UnsavedStore(folder).texts())
        assertEquals(setOf("index.json", "$two.txt"), folder.list()!!.toSet())
    }

    @Test fun nothingToKeepMakesNoFolder() {
        assertEquals(true, UnsavedStore(folder).save(1, emptyList(), emptyMap()))
        assertFalse(folder.exists())
        assertTrue(UnsavedStore(folder).load().isEmpty())
    }

    @Test fun aStateThatWasOvertakenIsNotWritten() {
        val store = UnsavedStore(folder)
        val one = id()
        store.save(5, listOf(document(one)), mapOf(one to "new".toByteArray()))
        assertNull("overtaken is no failure", store.save(4, listOf(document(one)), mapOf(one to "old".toByteArray())))
        assertEquals(listOf("new"), store.texts())
    }

    @Test fun aFailedWriteKeepsWhatWasThere() {
        val store = UnsavedStore(folder)
        val (one, two) = id() to id()
        store.save(1, listOf(document(one)), mapOf(one to "one".toByteArray()))
        // Its text's place is taken by a folder, so it can't be written.
        File(folder, "$two.txt/x").mkdirs()
        assertEquals(false, store.save(2, listOf(document(two)), mapOf(two to "two".toByteArray())))
        assertEquals(listOf("one"), store.texts())
    }

    @Test fun anIndexCannotNameFilesOutsideTheFolder() {
        File(temporary.root, "secret.txt").writeText("secret")
        val store = UnsavedStore(folder)
        val one = id()
        store.save(1, listOf(document(one)), mapOf(one to "x".toByteArray()))
        val index = File(folder, "index.json")
        index.writeText(index.readText().replace(one, "../secret"))
        assertTrue(store.load().isEmpty())
        index.writeText("not json")
        assertTrue(store.load().isEmpty())
    }

    @Test fun aTextIsHandedOverWithoutReadingIt() {
        val store = UnsavedStore(folder)
        val one = id()
        store.save(1, listOf(document(one)), mapOf(one to "one".toByteArray()))
        val place = File(temporary.root, "aside/one.txt")
        store.move(store.load().single(), place)
        assertEquals("one", place.readText())
        assertTrue(store.load().isEmpty())
    }

    @Test fun anAtomicWriteLeavesNoPartsBehind() {
        val file = File(folder, "a.txt")
        file.writeAtomically("one".toByteArray())
        file.writeAtomically("two".toByteArray())
        assertArrayEquals("two".toByteArray(), file.readBytes())
        assertEquals(listOf("a.txt"), folder.list()!!.toList())
    }

    @Test fun recoveredTextsNeverReplaceOneAnotherOrLeaveTheirFolder() {
        folder.mkdirs()
        assertEquals("a.txt", EditorWindow.unusedFile(folder, "a.txt").name)
        File(folder, "a.txt").writeText("x")
        assertEquals("a (2).txt", EditorWindow.unusedFile(folder, "a.txt").name)
        for (name in listOf("../../x", "/etc/x", "..", "")) assertEquals(folder, EditorWindow.unusedFile(folder, name).parentFile)
    }
}
