package app.inkpad.app

import app.inkpad.core.FileSnapshot
import java.io.File
import java.io.IOException
import java.util.UUID
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * A document with changes that are not in its file, as kept between launches. Android ends apps in the
 * background without asking them, so the text the user has not saved comes back as an unsaved tab.
 */
@Serializable
data class UnsavedDocument(
    /** Names the text's file; new in every run. */
    val id: String,
    /** The document's file; null for a "new N". */
    val uri: String? = null,
    val name: String? = null,
    val untitledNumber: Int = 1,
    val encoding: String,
    val lineEnding: Int,
    val language: String,
    val caretPosition: Long = 0,
    val firstVisibleLine: Long = 0,
    /** The view (0 or 1) and the place among its tabs. */
    val view: Int = 0,
    val position: Int = 0,
    /** The active tab of its view, and whether that view had the focus. */
    val isActive: Boolean = false,
    val hasFocus: Boolean = false,
    /** The file as last read or written, so that a change made elsewhere meanwhile is still noticed. */
    val disk: FileSnapshot? = null,
)

/**
 * The folder with the unsaved texts: `index.json` and one UTF-8 file per document. A text is on disk
 * before the index names it, and an old one goes only after the index has stopped naming it, so being
 * ended half-way leaves the previous state whole.
 */
class UnsavedStore(private val folder: File) {
    private val index = File(folder, "index.json")
    private var latest = 0L

    private fun textFile(id: String) = File(folder, "$id.txt")

    /** What was kept; the texts themselves are read one by one, as together they may not fit in memory. */
    @Synchronized
    fun load(): List<UnsavedDocument> {
        val list = try {
            json.decodeFromString<List<UnsavedDocument>>(index.readText())
        } catch (_: IOException) {
            return emptyList()
        } catch (_: IllegalArgumentException) {
            return emptyList()
        }
        // The names come from a file: only ones this class writes may become a path.
        return list.filter { isId(it.id) && textFile(it.id).isFile }
    }

    @Throws(IOException::class)
    fun text(document: UnsavedDocument): ByteArray = textFile(document.id).readBytes()

    /** Hands the text's file over to [place], without reading it. */
    @Throws(IOException::class)
    fun move(document: UnsavedDocument, place: File) {
        place.parentFile?.mkdirs()
        if (!textFile(document.id).renameTo(place)) throw IOException("not moved")
    }

    /**
     * Keeps exactly [documents]; [texts] has the ones that changed. [revision] grows with every call: one
     * that was overtaken by a later state writes nothing and gives null. False when something could not
     * be written, and then what was kept before stays.
     */
    @Synchronized
    fun save(revision: Long, documents: List<UnsavedDocument>, texts: Map<String, ByteArray>): Boolean? {
        if (revision < latest) return null
        if (documents.isEmpty() && !folder.exists()) return true
        try {
            for (document in documents) texts[document.id]?.let { textFile(document.id).writeAtomically(it) }
            index.writeAtomically(json.encodeToString(documents).toByteArray())
        } catch (_: IOException) {
            return false
        }
        latest = revision
        val kept = documents.mapTo(mutableSetOf(index.name)) { "${it.id}.txt" }
        folder.listFiles().orEmpty().filter { it.name !in kept }.forEach(File::delete)
        return true
    }

    private companion object {
        val json = Json { ignoreUnknownKeys = true }

        fun isId(text: String): Boolean = try {
            UUID.fromString(text).toString() == text
        } catch (_: IllegalArgumentException) {
            false
        }
    }
}
