package app.inkpad.settings

import app.inkpad.app.KeyValueStore
import app.inkpad.app.writeAtomically
import app.inkpad.core.SafeXml
import app.inkpad.core.SafeXmlException
import app.inkpad.core.StyleTheme
import java.io.File
import java.io.IOException
import org.xml.sax.SAXException

/** The themes that come with the app. */
interface ThemeSource {
    fun themeNames(): List<String>
    fun themeData(name: String): ByteArray?

    /** upstream's stylers.model.xml, the Default theme until the user changes it. */
    fun stylersModel(): ByteArray?
}

sealed interface ImportResult {
    data class Imported(val name: String) : ImportResult
    data object TooLarge : ImportResult
    data object NotATheme : ImportResult
    data object NotWritten : ImportResult
}

/**
 * upstream's theme selection: "Default (stylers.xml)" plus every theme that comes with the app and
 * every theme in the user's own folder (upstream themes import as they are). The choice is remembered;
 * a change is announced so that every editor and panel repaints.
 */
class ThemeManager(
    private val values: KeyValueStore,
    folder: File,
    private val source: ThemeSource,
    private val preferredDefault: String = PREFERRED_NAME,
) {
    class Entry(val name: String, val isUser: Boolean)

    private val userDirectory = File(folder, "themes")
    private val userStylers = File(folder, "stylers.xml")
    private val cache = HashMap<String, StyleTheme>()
    private val bundled by lazy { source.themeNames() }
    private val listeners = mutableListOf<() -> Unit>()

    fun addListener(listener: () -> Unit) {
        listeners += listener
    }

    private fun announce() = listeners.forEach { it() }

    private fun userFiles(): Map<String, File> =
        userDirectory.listFiles().orEmpty().filter { it.isFile && it.extension.equals("xml", ignoreCase = true) && !it.name.startsWith(".") }
            .associateBy { it.nameWithoutExtension }

    /** Default first, then the themes by name; a user theme replaces a bundled one of the same name. */
    val available: List<Entry>
        get() {
            val user = userFiles().keys
            val names = (bundled + user).distinct().filter { it != DEFAULT_NAME }.sortedWith(String.CASE_INSENSITIVE_ORDER)
            return listOf(Entry(DEFAULT_NAME, false)) + names.map { Entry(it, it in user) }
        }

    /** The user chose a theme, even the one that was preselected. */
    val hasPicked: Boolean get() = values[SELECTION_KEY] != null

    /** The chosen theme's name. Never picked: the preferred theme. Picked but gone (a deleted user theme): Default. */
    val selectedName: String
        get() {
            val name = values[SELECTION_KEY] ?: preferredDefault
            return if (available.any { it.name == name }) name else DEFAULT_NAME
        }

    /** The Style Configurator's unsaved edits, shown live everywhere until Save or Cancel. */
    var previewTheme: StyleTheme? = null
        private set

    val current: StyleTheme get() = previewTheme ?: theme(selectedName).takeIf { it.isLoaded } ?: theme(DEFAULT_NAME)

    fun preview(theme: StyleTheme?) {
        previewTheme = theme
        announce()
    }

    /** The theme file's bytes; null when it is gone or cannot be read. */
    fun data(name: String): ByteArray? = try {
        if (name == DEFAULT_NAME) {
            if (userStylers.isFile) read(userStylers) else source.stylersModel()
        } else {
            userFiles()[name]?.let(::read) ?: source.themeData(name)
        }
    } catch (_: IOException) {
        null
    }

    /** At most one byte more than [SafeXml] takes, so that a huge file is refused and not loaded. */
    private fun read(file: File): ByteArray? = if (file.length() > SafeXml.MAXIMUM_SIZE) null else file.readBytes()

    fun theme(name: String): StyleTheme = cache.getOrPut(name) {
        val theme = StyleTheme(data(name))
        // A broken stylers.xml of the user's must not leave the Default theme empty.
        if (!theme.isLoaded && name == DEFAULT_NAME) StyleTheme(source.stylersModel()) else theme
    }

    fun select(name: String) {
        // MAC-60: a theme that cannot be read is never remembered, so it cannot break the next launch.
        if (!theme(name).isLoaded) return
        val changed = name != selectedName
        values[SELECTION_KEY] = name
        if (changed) announce()
    }

    /** A theme file changed on disk: read it again. */
    fun reload() {
        cache.clear()
        announce()
    }

    /**
     * Where the Style Configurator saves a theme: Default in the user's stylers.xml, any other theme
     * in the user's themes folder (a bundled theme is copied there, never edited in place).
     */
    fun savePath(name: String): File = if (name == DEFAULT_NAME) userStylers else userFiles()[name] ?: File(userDirectory, "$name.xml")

    /**
     * Copies a theme file the user picked into the user's folder. A theme of the same name that is
     * already there with other contents keeps its name, and the new one gets a number. Reads and
     * writes files only: the caller calls [reload] on the main thread.
     */
    fun importTheme(fileName: String, data: ByteArray): ImportResult {
        if (data.size > SafeXml.MAXIMUM_SIZE) return ImportResult.TooLarge
        if (!isTheme(data)) return ImportResult.NotATheme
        val base = safeName(fileName)
        val files = userFiles()
        var name = base
        var number = 2
        while (true) {
            val existing = files.entries.firstOrNull { it.key.equals(name, ignoreCase = true) } ?: break
            if (existing.value.length() == data.size.toLong() && existing.value.readBytes().contentEquals(data)) {
                return ImportResult.Imported(existing.key)
            }
            name = "$base ${number++}"
        }
        return try {
            File(userDirectory, "$name.xml").writeAtomically(data)
            ImportResult.Imported(name)
        } catch (_: IOException) {
            ImportResult.NotWritten
        }
    }

    private fun isTheme(data: ByteArray): Boolean = try {
        val theme = StyleTheme(SafeXml.parse(data))
        theme.global("Default Style") != null || theme.lexerStyles.isNotEmpty()
    } catch (_: SafeXmlException) {
        false
    } catch (_: SAXException) {
        false
    } catch (_: IOException) {
        false
    }

    /** Only user themes can be deleted; a bundled one of the same name then comes back. */
    fun delete(name: String): Boolean {
        val file = userFiles()[name] ?: return false
        if (!file.delete()) return false
        reload()
        return true
    }

    companion object {
        const val DEFAULT_NAME = "Default (stylers.xml)"

        /** MAC-80: the theme for anyone who has not picked one. */
        const val PREFERRED_NAME = "Inkpad Light"

        /** The bundled theme offered when the app is dark. */
        const val DARK_NAME = "DarkModeDefault"
        private const val SELECTION_KEY = "SelectedTheme"
        private const val LONGEST_NAME = 60

        /** A theme's name from a picked file's: no folders, no hidden file, nothing a file system refuses. */
        fun safeName(fileName: String): String {
            var name = fileName.substringAfterLast('/').substringAfterLast('\\')
            if (name.endsWith(".xml", ignoreCase = true)) name = name.dropLast(4)
            name = name.filter { !it.isISOControl() && !it.isSurrogate() && it !in "<>:\"|?*" }.trim().trimStart('.').trim()
            name = name.take(LONGEST_NAME).trim()
            return if (name.isEmpty() || name.equals(DEFAULT_NAME, ignoreCase = true)) "Theme" else name
        }
    }
}
