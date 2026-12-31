package app.inkpad.files

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.res.AssetFileDescriptor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import app.inkpad.core.CharsetDetector
import app.inkpad.core.FileLook
import app.inkpad.core.FileSnapshot
import app.inkpad.core.TextFile
import app.inkpad.parquet.BytesSource
import app.inkpad.parquet.ChannelSource
import app.inkpad.parquet.ParquetTable
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.channels.FileChannel
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * A save that failed. [restored] tells whether the file still holds what it held before: false means
 * it was partly written and could not be put back.
 */
class SaveException(val restored: Boolean, cause: Throwable) : IOException(cause)

/** The file could not even be opened for writing, so it is as it was. */
private class NotOpenedException(cause: Throwable?) : IOException(cause)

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
        val name = shown?.takeIf(String::isNotBlank) ?: uri.lastPathSegment?.substringAfterLast('/').orEmpty()
        return name.filterNot(Char::isISOControl).take(LONGEST_NAME).ifBlank { "?" }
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

    /** What a file holds, or, for a Parquet file, its table as text. */
    class Contents(val bytes: ByteArray, val isTable: Boolean) {
        fun decode(detector: CharsetDetector?): TextFile.Loaded = if (isTable) TextFile.table(bytes) else TextFile.decode(bytes, detector)
    }

    /**
     * The whole file, or the table in it. Throws [app.inkpad.core.TooLargeException] for a text that is too large,
     * and [app.inkpad.parquet.ParquetException] for a Parquet file that can't be shown.
     * The file is opened once: its provider may have to fetch it each time, or give it only once.
     */
    fun contents(uri: Uri, name: String, patience: Patience = Patience()): Contents {
        val opened = guarded { resolver.openAssetFileDescriptor(uri, "r") } ?: throw FileNotFoundException()
        return opened.use {
            patience.step()
            // Only the parts it needs are read: a table may be larger than any text the editor takes.
            val file = wholeFile(opened)
            file?.let { ParquetTable.text(ChannelSource(it), name, step = patience::step) }?.let { return Contents(it.toByteArray(), isTable = true) }
            val bytes = guarded { opened.createInputStream().use { readAll(it, patience) } }
            // From a provider that only streams, the file is in memory now.
            val table = if (file == null) ParquetTable.text(BytesSource(bytes), name, step = patience::step) else null
            if (table != null) Contents(table.toByteArray(), isTable = true) else Contents(bytes, isTable = false)
        }
    }

    /** What was opened, to read at any place without moving on in it; null for a pipe, and for a part of a file. */
    private fun wholeFile(opened: AssetFileDescriptor): FileChannel? {
        if (opened.startOffset != 0L || opened.declaredLength != AssetFileDescriptor.UNKNOWN_LENGTH) return null
        val isFile = try {
            OsConstants.S_ISREG(Os.fstat(opened.fileDescriptor).st_mode)
        } catch (_: ErrnoException) {
            false
        }
        return if (isFile) FileInputStream(opened.fileDescriptor).channel else null
    }

    /** Whether a file begins like a Parquet file; false for one that can't be read, such as a new one. */
    fun looksLikeParquet(uri: Uri): Boolean = try {
        guarded {
            resolver.openInputStream(uri)?.use { input ->
                val head = ByteArray(4)
                var count = 0
                while (count < head.size) {
                    val more = input.read(head, count, head.size - count)
                    if (more <= 0) break
                    count += more
                }
                String(head, 0, count, Charsets.ISO_8859_1).let { it == "PAR1" || it == "PARE" }
            }
        } ?: false
    } catch (_: IOException) {
        false
    }

    /** The whole file. Throws [app.inkpad.core.TooLargeException] before reading more than the editor takes. */
    fun read(uri: Uri, patience: Patience = Patience()): ByteArray = guarded {
        val input = resolver.openInputStream(uri) ?: throw FileNotFoundException()
        input.use { readAll(it, patience) }
    }

    /**
     * Replaces the file's contents. The old contents are kept in the app's private folder until the
     * new ones are written, and put back when writing fails (a full disk, a lost connection).
     */
    fun write(uri: Uri, bytes: ByteArray, patience: Patience = Patience()) {
        val copy = File(File(copies, UUID.randomUUID().toString()), safeName(name(uri)))
        inUse += copy
        try {
            val hasCopy = copyTo(copy, uri, patience)
            patience.step()
            try {
                guarded { overwrite(uri, patience) { bytes.inputStream().copyTo(it, patience) } }
            } catch (e: NotOpenedException) {
                forget(copy)
                throw SaveException(restored = true, e)
            } catch (e: IOException) {
                // Given up: the user may have saved again, so the old contents only stay as a copy.
                val restored = hasCopy && !patience.isOver && try {
                    guarded { overwrite(uri, patience) { out -> copy.inputStream().use { it.copyTo(out, patience) } } }
                    true
                } catch (_: IOException) {
                    false
                }
                // The only place that still has the old contents, when they are not back in the file.
                if (restored || !hasCopy) forget(copy)
                throw SaveException(restored, e)
            }
            forget(copy)
        } finally {
            inUse -= copy
        }
    }

    private fun forget(copy: File) {
        copy.delete()
        copy.parentFile?.delete()
    }

    /**
     * Old contents left by a save that the system ended half-way, newest first. The file they belong to
     * may be damaged, so they are offered to the user instead of being deleted.
     */
    fun leftoverCopies(): List<File> = copies.listFiles().orEmpty().flatMap { it.listFiles().orEmpty().toList() }
        .filter { it.isFile && it.length() > 0 && it !in inUse }.sortedByDescending { it.lastModified() }

    /** Keeps access to a picked document after the app closes; not every provider offers it. */
    fun keepAccess(uri: Uri) {
        for (flags in listOf(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION, Intent.FLAG_GRANT_READ_URI_PERMISSION)) {
            try {
                return resolver.takePersistableUriPermission(uri, flags)
            } catch (_: RuntimeException) {
                // Read-only, or lent for now only: the document still works while the app is open.
            }
        }
    }

    /** Gives back access to picked documents, except those to [keep]: Android keeps a limited number. Folders stay. */
    fun releaseAccess(keep: (String) -> Boolean) {
        for (permission in resolver.persistedUriPermissions) {
            if (keep(permission.uri.toString()) || DocumentsContract.isTreeUri(permission.uri)) continue
            val flags = (if (permission.isReadPermission) Intent.FLAG_GRANT_READ_URI_PERMISSION else 0) or
                (if (permission.isWritePermission) Intent.FLAG_GRANT_WRITE_URI_PERMISSION else 0)
            try {
                resolver.releasePersistableUriPermission(permission.uri, flags)
            } catch (_: SecurityException) {
                // Already gone.
            }
        }
    }

    /**
     * Keeps the file's contents in [copy]; false when it can't be opened for reading, for example one
     * that was just created. A copy that can't be finished stops the save before the file is touched.
     */
    private fun copyTo(copy: File, uri: Uri, patience: Patience): Boolean {
        val input = try {
            guarded { resolver.openInputStream(uri) }
        } catch (_: IOException) {
            null
        } ?: return false
        try {
            copy.parentFile?.mkdirs()
            guarded { input.use { copy.outputStream().use { out -> it.copyTo(out, patience, LARGEST_COPY) } } }
            return true
        } catch (e: IOException) {
            forget(copy)
            throw SaveException(restored = true, e)
        }
    }

    private fun overwrite(uri: Uri, patience: Patience, write: (OutputStream) -> Unit) {
        var refused: Exception? = null
        // "w" does not promise to shorten a longer file, and some providers know only that mode.
        for (mode in listOf("rwt", "wt", "w")) {
            val descriptor = try {
                resolver.openFileDescriptor(uri, mode)
            } catch (e: RuntimeException) {
                refused = e
                null
            } catch (e: FileNotFoundException) {
                refused = e
                null
            } ?: continue
            descriptor.use {
                patience.step()   // opening is where a provider hangs, and the next thing is to empty the file
                write(it, write)
            }
            return
        }
        throw NotOpenedException(refused)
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

    private fun readAll(input: InputStream, patience: Patience): ByteArray {
        val out = ByteArrayOutputStream(maxOf(input.available(), 0).coerceAtMost(TextFile.MAXIMUM_OPEN_SIZE.toInt()) + 1)
        val buffer = ByteArray(1 shl 16)
        while (true) {
            val count = input.read(buffer)
            patience.step()
            if (count < 0) return out.toByteArray()
            TextFile.checkSize(out.size().toLong() + count)
            out.write(buffer, 0, count)
        }
    }

    private fun InputStream.copyTo(out: OutputStream, patience: Patience, limit: Long = Long.MAX_VALUE) {
        val buffer = ByteArray(1 shl 16)
        var copied = 0L
        while (true) {
            val count = read(buffer)
            patience.step()
            if (count < 0) return
            copied += count
            if (copied > limit) throw IOException("more than fits")
            out.write(buffer, 0, count)
        }
    }

    /** Providers are other apps' code, and Android hands on what they throw: any fault of theirs is an I/O error here. */
    private inline fun <T> guarded(work: () -> T): T = try {
        work()
    } catch (e: RuntimeException) {
        throw IOException(e)
    }

    companion object {
        private const val LONGEST_NAME = 255

        /** Files too large to open can still be saved over: a text grows, and UTF-16 doubles it. But a provider's file may have no end. */
        private const val LARGEST_COPY = 4 * TextFile.MAXIMUM_OPEN_SIZE

        /** The copies of saves that are under way, of every instance. */
        private val inUse: MutableSet<File> = ConcurrentHashMap.newKeySet()

        /** The one folder for the copies, so that the user is offered what any part of the app left there. */
        fun of(context: Context) = DocumentFiles(context.contentResolver, File(context.noBackupFilesDir, "saving"))
    }
}

/** In bytes; file systems take 255, and " (2)" or a part file's ending must still fit. */
private const val SAFE_NAME = 180

/** A name from another app as a file name of our own: never a path, never hidden, never too long. */
fun safeName(name: String): String {
    val plain = name.filterNot(Char::isISOControl).replace('/', '_').trimStart('.').ifEmpty { "text" }
    if (plain.toByteArray().size <= SAFE_NAME) return plain
    val ending = plain.substringAfterLast('.', "").takeIf { it.length in 1..10 }?.let { ".$it" }.orEmpty()
    val stem = StringBuilder()
    var size = ending.toByteArray().size
    for (point in plain.codePoints()) {
        val character = String(Character.toChars(point))
        size += character.toByteArray().size
        if (size > SAFE_NAME) break
        stem.append(character)
    }
    return "$stem$ending"
}
