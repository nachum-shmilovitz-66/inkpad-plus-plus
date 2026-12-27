package app.inkpad.search

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import app.inkpad.files.DocumentFiles
import app.inkpad.files.Patience
import java.io.IOException

/**
 * A folder picked with the system's folder picker (ACTION_OPEN_DOCUMENT_TREE), read with
 * DocumentsContract queries. Blocking: call it off the main thread.
 */
class DocumentsTree(private val resolver: ContentResolver, private val tree: Uri, private val files: DocumentFiles) : FileTree {
    override val rootId: String = DocumentsContract.getTreeDocumentId(tree)

    override fun name(): String = treeName(tree)

    override fun children(id: String): List<FileTree.Entry> {
        val address = DocumentsContract.buildChildDocumentsUriUsingTree(tree, id)
        val columns = arrayOf(
            Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE, Document.COLUMN_FLAGS,
        )
        return try {
            val cursor = resolver.query(address, columns, null, null, null) ?: throw IOException("no listing")
            cursor.use {
                val entries = ArrayList<FileTree.Entry>(cursor.count)
                while (cursor.moveToNext()) {
                    val child = cursor.getString(0) ?: continue
                    val name = cursor.getString(1) ?: continue
                    entries += FileTree.Entry(
                        child, name, isDirectory = cursor.getString(2) == Document.MIME_TYPE_DIR,
                        size = if (cursor.isNull(3)) null else cursor.getLong(3),
                        isWritable = cursor.getInt(4) and Document.FLAG_SUPPORTS_WRITE != 0,
                    )
                }
                entries
            }
        } catch (e: IOException) {
            throw e
        } catch (e: RuntimeException) {
            throw IOException(e)   // another app's provider may do anything, and access may be gone
        }
    }

    override fun read(id: String, patience: Patience): ByteArray = files.read(uri(id), patience)

    override fun write(id: String, bytes: ByteArray, patience: Patience) = files.write(uri(id), bytes, patience)

    override fun uri(id: String): Uri = DocumentsContract.buildDocumentUriUsingTree(tree, id)

    override fun isSame(uri: Uri, id: String): Boolean = documentId(uri) == id

    override fun canIdentify(uri: Uri): Boolean = documentId(uri) != null

    private fun documentId(uri: Uri): String? = if (uri.authority != tree.authority) null else try {
        DocumentsContract.getDocumentId(uri)
    } catch (_: IllegalArgumentException) {
        null
    }

    companion object {
        /** The folder's name as far as its address tells it: the last part of the tree's document id. */
        fun treeName(tree: Uri): String {
            val id = try {
                DocumentsContract.getTreeDocumentId(tree)
            } catch (_: IllegalArgumentException) {
                tree.lastPathSegment.orEmpty()
            }
            return id.trimEnd('/').substringAfterLast('/').substringAfterLast(':').ifEmpty { id }
        }
    }
}
