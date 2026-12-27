package app.inkpad.panels

import android.content.ContentProvider
import android.content.ContentResolver
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** The Storage Access Framework's queries, against a documents provider of the test's own. */
class SafWorkspaceFilesTest {
    private class Provider : ContentProvider() {
        var fault: RuntimeException? = null
        var loading = false
        var silent = false

        /** id to name and whether it is a folder. */
        val documents = linkedMapOf(
            "primary:top" to ("top" to true), "primary:top/b.txt" to ("b.txt" to false), "primary:top/src" to ("src" to true),
        )

        override fun query(uri: Uri, projection: Array<String>?, selection: String?, args: Array<String>?, order: String?): Cursor? {
            fault?.let { throw it }
            if (silent) return null
            val id = DocumentsContract.getDocumentId(uri)
            val rows = if (uri.lastPathSegment == "children") documents.keys.filter { it.substringBeforeLast('/') == id && it != id }
            else listOf(id).filter { it in documents }
            val columns = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE)
            val cursor = MatrixCursor(columns)
            for (row in rows) {
                val (name, folder) = documents.getValue(row)
                cursor.addRow(arrayOf(row, name, if (folder) Document.MIME_TYPE_DIR else "text/plain"))
            }
            if (loading) cursor.extras = Bundle().apply { putBoolean(DocumentsContract.EXTRA_LOADING, true) }
            return cursor
        }

        override fun onCreate() = true
        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, args: Array<String>?) = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<String>?) = 0
    }

    private val provider = Provider()
    private val files = SafWorkspaceFiles(ContentResolver.wrap(provider))
    private val root = DocumentsContract.buildTreeDocumentUri("app.inkpad.test.documents", "primary:top").toString()

    @Test fun readsTheFolderAndItsEntries() {
        assertEquals("primary:top", files.rootId(root))
        assertEquals("top", files.rootEntry(root).name)
        val listing = files.list(root, "primary:top")
        assertEquals(listOf("b.txt" to false, "src" to true), listing.entries.map { it.name to it.isDirectory })
        assertEquals(false, listing.isPartial)
        provider.loading = true
        assertTrue(files.list(root, "primary:top").isPartial)
    }

    @Test fun aFileOpensThroughTheFoldersRight() {
        val uri = Uri.parse(files.documentUri(root, "primary:top/b.txt"))
        assertEquals("primary:top/b.txt", DocumentsContract.getDocumentId(uri))
        assertEquals("primary:top", DocumentsContract.getTreeDocumentId(uri))
        assertEquals(listOf("primary:top", "primary:top/b.txt"), files.ancestors(root, uri.toString()))
        assertNull(files.ancestors(root, "content://other.authority/document/primary%3Atop%2Fb.txt"))
        assertNull(files.ancestors(root, "content://app.inkpad.test.documents/document/primary%3Aelsewhere"))
    }

    @Test fun aLostRightIsToldApartFromAnUnreadableFolder() {
        provider.fault = SecurityException()
        assertThrows(AccessLostException::class.java) { files.list(root, "primary:top") }
        provider.fault = IllegalStateException()
        assertThrows(IOException::class.java) { files.list(root, "primary:top") }
        provider.fault = null
        provider.silent = true
        assertThrows(IOException::class.java) { files.rootEntry(root) }
    }

    @Test fun whatIsNotAFolderDoesNotCrash() {
        assertEquals("", files.rootId("content://x/document/1"))
        files.keepAccess(root)
    }
}
