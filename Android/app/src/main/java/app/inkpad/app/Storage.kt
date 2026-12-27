package app.inkpad.app

import android.content.Context
import java.io.File
import java.io.IOException
import java.util.UUID
import kotlinx.serialization.json.Json

/** Small settings by name, kept between launches; tests use [MemoryValues]. The names are the Mac app's preference keys. */
interface KeyValueStore {
    operator fun get(key: String): String?

    /** Null removes the setting. */
    operator fun set(key: String, value: String?)
}

fun KeyValueStore.bool(key: String, default: Boolean): Boolean = this[key]?.toBooleanStrictOrNull() ?: default
fun KeyValueStore.int(key: String, default: Int): Int = this[key]?.toIntOrNull() ?: default
fun KeyValueStore.long(key: String, default: Long): Long = this[key]?.toLongOrNull() ?: default

fun KeyValueStore.list(key: String): List<String> = this[key]?.let {
    try {
        Json.decodeFromString<List<String>>(it)
    } catch (_: IllegalArgumentException) {
        null
    }
}.orEmpty()

fun KeyValueStore.setList(key: String, values: List<String>) {
    this[key] = if (values.isEmpty()) null else Json.encodeToString(values)
}

class MemoryValues : KeyValueStore {
    private val values = mutableMapOf<String, String>()
    override fun get(key: String): String? = values[key]
    override fun set(key: String, value: String?) {
        if (value == null) values.remove(key) else values[key] = value
    }
}

class StoredValues(context: Context, name: String = "settings") : KeyValueStore {
    private val preferences = context.getSharedPreferences(name, Context.MODE_PRIVATE)
    override fun get(key: String): String? = preferences.getString(key, null)
    override fun set(key: String, value: String?) = preferences.edit().run { if (value == null) remove(key) else putString(key, value) }.apply()
}

/** Writes the file whole or not at all: a full disk or an ended app leaves the old contents. */
@Throws(IOException::class)
fun File.writeAtomically(bytes: ByteArray) {
    val folder = parentFile ?: throw IOException("no folder")
    if (!folder.isDirectory && !folder.mkdirs() && !folder.isDirectory) throw IOException("no folder")
    val part = File(folder, ".$name.${UUID.randomUUID()}")
    try {
        part.outputStream().use {
            it.write(bytes)
            it.fd.sync()
        }
        if (!part.renameTo(this)) throw IOException("not renamed")
    } finally {
        part.delete()
    }
}
