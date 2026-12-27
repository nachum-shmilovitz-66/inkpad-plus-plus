package app.inkpad.files

import android.net.Uri
import android.provider.DocumentsContract

/**
 * What names a document whichever way it was reached: picked by itself or found in a picked folder, the
 * same file has different addresses with the same document id.
 */
val Uri.documentKey: String
    get() {
        val segments = pathSegments
        val id = when {
            scheme != "content" -> null
            segments.size == 2 && segments[0] == "document" -> segments[1]
            segments.size == 4 && segments[0] == "tree" && segments[2] == "document" -> segments[3]
            else -> null
        }
        return if (id == null) toString() else "$authority/$id"
    }

/** The folder to show with a file's name, when its address tells: "Documents/notes" on the device's own storage. */
val Uri.folderLabel: String?
    get() {
        if (scheme == "file") return path?.substringBeforeLast('/', "")?.ifEmpty { null }
        if (authority != "com.android.externalstorage.documents") return null
        val id = try {
            DocumentsContract.getDocumentId(this)
        } catch (_: IllegalArgumentException) {
            return null
        }
        return id.substringAfter(':').substringBeforeLast('/', "").ifEmpty { null }
    }
