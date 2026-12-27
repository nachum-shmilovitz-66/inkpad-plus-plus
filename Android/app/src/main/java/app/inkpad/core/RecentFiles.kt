package app.inkpad.core

import app.inkpad.app.KeyValueStore
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** A file of File › Recent Files. Its name is kept too: asking the file's app for it could take long. */
@Serializable
data class RecentFile(val uri: String, val name: String, val folder: String? = null)

/** The list of recent files: the latest first, each once, of a limited length. */
class RecentFiles(private val values: KeyValueStore, private val capacity: () -> Int) {
    var files: List<RecentFile> = stored()
        private set

    /** Opening or saving a file moves it to the front; the oldest one falls off the end. */
    fun record(file: RecentFile) = keep(listOf(file) + files.filter { it.uri != file.uri })

    fun remove(uri: String) = keep(files.filter { it.uri != uri })

    fun clear() = keep(emptyList())

    /** After the setting for its length changed. */
    fun trim() = keep(files)

    private fun keep(list: List<RecentFile>) {
        files = list.take(capacity().coerceIn(0, MAXIMUM))
        values[KEY] = if (files.isEmpty()) null else Json.encodeToString(files)
    }

    private fun stored(): List<RecentFile> = try {
        values[KEY]?.let { Json.decodeFromString<List<RecentFile>>(it) }.orEmpty().distinctBy { it.uri }.take(capacity().coerceIn(0, MAXIMUM))
    } catch (_: IllegalArgumentException) {
        emptyList()
    }

    companion object {
        const val KEY = "RecentFiles"

        /** upstream keeps 10 by default, at most 30. */
        const val MAXIMUM = 30
    }
}
