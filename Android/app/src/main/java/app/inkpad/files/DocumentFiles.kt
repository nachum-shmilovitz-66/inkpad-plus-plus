package app.inkpad.files

import android.content.ContentResolver
import android.content.Intent
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.system.ErrnoException
import android.system.Os
import app.inkpad.core.FileLook
import app.inkpad.core.FileSnapshot
import app.inkpad.core.TextFile
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID

/**
 * A save that failed. [restored] tells whether the file still holds what it held before: false means
 * it was partly written and could not be put back.
 */
class SaveException(val restored: Boolean, cause: Throwable) : IOException(cause)

/**
 * Reads and writes the documents Android's file picker or another app hands over (Storage Access
 * Framework). Blocking: call it off the main thread.
 */
class DocumentFiles(
    private val resolver: ContentResolver,
    /** A private folder for the old contents of a file that is being saved. */
    private val copies: File,
) {
    /** The name to show for a document; the last part of its address when its app gives none. */
    fun name(uri: Uri): String {
        val shown = try {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
        } catch (_: RuntimeException) {
            null   // another app's provider may do anything
        }
        return shown?.takeIf(String::isNotBlank) ?: uri.lastPathSegment?.substringAfterLast('/').orEmpty().ifEmpty { "?" }
    }

    /** Size and time of a file, to notice a change made by another program. Asks its provider: call it off the main thread. */
    fun look(uri: Uri): FileLook {
        if (uri.scheme == ContentResolver.SCHEME_FILE) {
            val file = File(uri.path.orEmpty())
            return if (file.exists()) FileLook.Found(FileSnapshot(file.length(), file.lastModified())) else FileLook.Gone
        }
        try {
            resolver.query(uri, null, null, null, null)?.use { row ->
                if (!row.moveToFirst()) return FileLook.Gone
                fun number(column: String): Long = row.getColumnIndex(column).let { if (it < 0 || row.isNull(it)) -1 else row.getLong(it) }
                return FileLook.Found(FileSnapshot(number(OpenableColumns.SIZE), number(DocumentsContract.Document.COLUMN_LAST_MODIFIED)))
            }
        } catch (_: RuntimeException) {
            // A deleted document also loses its permission; opening it tells more.
        }
        return try {
            guarded { resolver.openFileDescriptor(uri, "r")?.close() }
            FileLook.Unknown
        } catch (e: IOException) {
            if (e is FileNotFoundException || e.cause is SecurityException) FileLook.Gone else FileLook.Unknown
        }
    }

    /** The whole file. Throws [app.inkpad.core.TooLargeException] before reading more than the editor takes. */
    fun read(uri: Uri): ByteArray = guarded {
        val input = resolver.openInputStream(uri) ?: throw FileNotFoundException()
        input.use { readAll(it) }
    }

    /**
     * Replaces the file's contents. The old contents are kept in the app's private folder until the
     * new ones are written, and put back when writing fails (a full disk, a lost connection).
     */
    fun write(uri: Uri, bytes: ByteArray) {
        val copy = copyOf(uri)
        try {
            guarded { overwrite(uri) { it.write(bytes) } }
        } catch (e: IOException) {
            val restored = copy != null && try {
                guarded { overwrite(uri) { out -> copy.inputStream().use { it.copyTo(out) } } }
                true
            } catch (_: IOException) {
                false
            }
            copy?.delete()
            throw SaveException(restored, e)
        }
        copy?.delete()
    }

    /**
     * Old contents left by a save that the system ended half-way, newest first. The file they belong to
     * may be damaged, so they are offered to the user instead of being deleted.
     */
    fun leftoverCopies(): List<File> = copies.listFiles().orEmpty().filter { it.isFile && it.length() > 0 }.sortedByDescending { it.lastModified() }

    /** Keeps access to a picked document after the app closes; not every provider offers it. */
    fun keepAccess(uri: Uri) {
        try {
            resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        } catch (_: SecurityException) {
            // Read-only, or lent for now only: the document still works while the app is open.
        }
    }

    /** Gives back access to picked documents that nothing lists any more: Android keeps a limited number. Folders stay. */
    fun releaseAccess(keep: Set<String>) {
        for (permission in resolver.persistedUriPermissions) {
            if (permission.uri.toString() in keep || DocumentsContract.isTreeUri(permission.uri)) continue
            val flags = (if (permission.isReadPermission) Intent.FLAG_GRANT_READ_URI_PERMISSION else 0) or
                (if (permission.isWritePermission) Intent.FLAG_GRANT_WRITE_URI_PERMISSION else 0)
            try {
                resolver.releasePersistableUriPermission(permission.uri, flags)
            } catch (_: SecurityException) {
                // Already gone.
            }
        }
    }

    /** Null when the file cannot be read, for example one that was just created. */
    private fun copyOf(uri: Uri): File? {
        val copy = File(copies, UUID.randomUUID().toString())
        return try {
            copies.mkdirs()
            guarded { (resolver.openInputStream(uri) ?: throw FileNotFoundException()).use { input -> copy.outputStream().use(input::copyTo) } }
            copy
        } catch (_: IOException) {
            copy.delete()
            null
        }
    }

    private fun overwrite(uri: Uri, write: (OutputStream) -> Unit) {
        var refused: Exception? = null
        // "w" does not promise to shorten a longer file, and some providers know only that mode.
        for (mode in listOf("rwt", "wt", "w")) {
            val descriptor = try {
                resolver.openFileDescriptor(uri, mode)
            } catch (e: IllegalArgumentException) {
                refused = e
                null
            } catch (e: UnsupportedOperationException) {
                refused = e
                null
            } catch (e: FileNotFoundException) {
                refused = e
                null
            } ?: continue
            descriptor.use { write(it, write) }
            return
        }
        throw IOException(refused)
    }

    private fun write(descriptor: ParcelFileDescriptor, write: (OutputStream) -> Unit) {
        // The descriptor is closed by its owner, which also reports what a provider at the other end of a pipe says.
        val out = FileOutputStream(descriptor.fileDescriptor)
        try {
            Os.ftruncate(descriptor.fileDescriptor, 0)
        } catch (_: ErrnoException) {
            // A pipe has no length.
        }
        write(out)
        out.flush()
        try {
            Os.fsync(descriptor.fileDescriptor)
        } catch (_: ErrnoException) {
            // Nor can it be synced.
        }
        if (descriptor.canDetectErrors()) {
            descriptor.close()
            descriptor.checkError()
        }
    }

    private fun readAll(input: InputStream): ByteArray {
        val out = ByteArrayOutputStream(maxOf(input.available(), 0).coerceAtMost(TextFile.MAXIMUM_OPEN_SIZE.toInt()) + 1)
        val buffer = ByteArray(1 shl 16)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) return out.toByteArray()
            TextFile.checkSize(out.size().toLong() + count)
            out.write(buffer, 0, count)
        }
    }

    /** Providers are other apps' code: a refusal or a fault of theirs is an I/O error here. */
    private inline fun <T> guarded(work: () -> T): T = try {
        work()
    } catch (e: SecurityException) {
        throw IOException(e)
    } catch (e: IllegalArgumentException) {
        throw IOException(e)
    } catch (e: IllegalStateException) {
        throw IOException(e)
    } catch (e: UnsupportedOperationException) {
        throw IOException(e)
    } catch (e: NullPointerException) {
        throw IOException(e)
    }
}
