package app.inkpad.panels

import android.content.ContentResolver
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import java.io.FileNotFoundException
import java.io.IOException
import androidx.core.net.toUri

/** Workspace folders through Android's Storage Access Framework (folders chosen with its picker). */
class SafWorkspaceFiles(private val resolver: ContentResolver) : WorkspaceFiles {
    override fun keepAccess(root: String) {
        try {
            resolver.takePersistableUriPermission(root.toUri(), Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        } catch (_: SecurityException) {
            // Not offered for good (or read only): it works until the app ends, then it is asked for again.
        }
    }

    override fun rootId(root: String): String = try {
        DocumentsContract.getTreeDocumentId(root.toUri())
    } catch (_: IllegalArgumentException) {
        ""   // not a folder's URI: listing it then fails and says so
    }

    override fun rootEntry(root: String): WorkspaceEntry {
        val tree = root.toUri()
        val id = treeId(tree)
        return query(DocumentsContract.buildDocumentUriUsingTree(tree, id)).entries.firstOrNull()
            ?: throw FileNotFoundException()
    }

    override fun list(root: String, folder: String): Listing =
        query(DocumentsContract.buildChildDocumentsUriUsingTree(root.toUri(), folder))

    override fun documentUri(root: String, id: String): String = DocumentsContract.buildDocumentUriUsingTree(root.toUri(), id).toString()

    override fun path(root: String, id: String): String =
        storagePath(root.toUri().authority, id) ?: documentUri(root, id)

    override fun ancestors(root: String, document: String): List<String>? {
        val tree = root.toUri()
        val uri = document.toUri()
        if (uri.authority != tree.authority) return null
        return try {
            val top = treeId(tree)
            val id = DocumentsContract.getDocumentId(uri)
            pathAncestors(top, id) ?: found(tree, id, top)
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: IOException) {
            null
        }
    }

    /** Providers whose ids say nothing of the folders may still tell the way (findDocumentPath). */
    private fun found(tree: Uri, id: String, top: String): List<String>? = guard {
        val path = DocumentsContract.findDocumentPath(resolver, DocumentsContract.buildDocumentUriUsingTree(tree, id))?.path
        val from = path?.indexOf(top) ?: -1
        if (path == null || from < 0) null else path.drop(from)
    }

    private fun treeId(tree: Uri): String = try {
        DocumentsContract.getTreeDocumentId(tree)
    } catch (e: IllegalArgumentException) {
        throw IOException(e)
    }

    private fun query(uri: Uri): Listing = guard {
        val columns = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE)
        val cursor = resolver.query(uri, columns, null, null, null) ?: throw IOException("no answer")
        cursor.use {
            val entries = buildList {
                while (cursor.moveToNext()) {
                    val id = cursor.getString(0) ?: continue
                    add(WorkspaceEntry(id, cursor.getString(1) ?: id, cursor.getString(2) == Document.MIME_TYPE_DIR))
                }
            }
            Listing(entries, cursor.extras?.getBoolean(DocumentsContract.EXTRA_LOADING) == true)
        }
    }

    /** Another app answers these calls: whatever it throws is an input error here. */
    private fun <T> guard(work: () -> T): T = try {
        work()
    } catch (e: SecurityException) {
        throw AccessLostException(e)
    } catch (e: RuntimeException) {
        throw IOException(e)
    }
}
