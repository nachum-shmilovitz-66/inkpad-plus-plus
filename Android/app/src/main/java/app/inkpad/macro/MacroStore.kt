package app.inkpad.macro

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.inkpad.app.writeAtomically
import java.io.File
import java.io.IOException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

/**
 * The saved macros (upstream keeps them in shortcuts.xml), in the Mac's macros.json. A file that cannot be read is
 * renamed and kept, never written over.
 */
class MacroStore(private val file: File, defaults: List<Macro>) {
    private val serializer = ListSerializer(Macro.serializer())
    private val json = Json {
        encodeDefaults = true
        explicitNulls = false
        ignoreUnknownKeys = true
    }

    /** The name the unreadable file was given, when there was one. */
    var setAside: String? = null
        private set

    /** An unreadable file that could not be renamed either is left alone: nothing is saved. */
    private var mayWrite = true

    var macros: List<Macro> by mutableStateOf(load(defaults))
        private set

    private fun load(defaults: List<Macro>): List<Macro> {
        if (!file.exists()) return defaults
        try {
            return json.decodeFromString(serializer, file.readText())
        } catch (_: IOException) {
            keep()
        } catch (_: IllegalArgumentException) {
            keep()
        }
        return defaults
    }

    private fun keep() {
        val kept = File(file.parentFile, "${file.name}.unreadable-${System.currentTimeMillis()}")
        if (file.renameTo(kept)) setAside = kept.name else mayWrite = false
    }

    /** Each change answers false when it could not be saved; it then holds until the app closes. */
    fun add(macro: Macro): Boolean = save(macros + macro)

    fun replace(index: Int, macro: Macro): Boolean =
        if (index !in macros.indices) true else save(macros.toMutableList().also { it[index] = macro })

    fun remove(index: Int): Boolean = if (index !in macros.indices) true else save(macros.toMutableList().also { it.removeAt(index) })

    private fun save(new: List<Macro>): Boolean {
        macros = new
        if (!mayWrite) return false
        return try {
            file.writeAtomically(json.encodeToString(serializer, new).toByteArray())
            true
        } catch (_: IOException) {
            false
        }
    }
}
