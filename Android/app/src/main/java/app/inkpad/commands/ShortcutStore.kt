package app.inkpad.commands

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.inkpad.app.KeyValueStore
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

/** The user's changes to menu shortcuts, by command id. upstream keeps these in shortcuts.xml. */
class ShortcutStore(private val values: KeyValueStore) {
    private val serializer = MapSerializer(String.serializer(), Shortcut.serializer())

    var overrides: Map<String, Shortcut> by mutableStateOf(load())
        private set

    private fun load(): Map<String, Shortcut> = values[KEY]?.let {
        try {
            Json.decodeFromString(serializer, it)
        } catch (_: IllegalArgumentException) {
            null
        }
    }.orEmpty()

    operator fun get(id: String): Shortcut? = overrides[id]

    /** [Shortcut.NONE] clears a command's shortcut. */
    operator fun set(id: String, shortcut: Shortcut) = change(overrides + (id to shortcut))

    /** Back to the built-in shortcut. */
    fun reset(id: String) = change(overrides - id)

    private fun change(new: Map<String, Shortcut>) {
        overrides = new
        values[KEY] = if (new.isEmpty()) null else Json.encodeToString(serializer, new)
    }

    private companion object {
        const val KEY = "ShortcutOverrides"
    }
}
