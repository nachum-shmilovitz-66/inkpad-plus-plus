package app.inkpad.core

import kotlinx.serialization.SerializationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** The tabs that were open last time, so that a start reopens them where they were left. The shape is the other platforms'. */
@Serializable
data class SessionState(
    val version: Int = VERSION,
    /** The main view's documents (upstream's mainView). */
    val documents: List<Document> = emptyList(),
    val activeIndex: Int = 0,
    /** The other view's (upstream's subView). A document in both is a clone. */
    val subDocuments: List<Document> = emptyList(),
    val subActiveIndex: Int = 0,
    /** 0 = the main view had the focus, 1 = the other view. */
    val activeView: Int = 0,
) {
    @Serializable
    data class Document(
        /** The document's address; the other platforms keep a path here. */
        val path: String,
        val caretPosition: Long = 0,
        val firstVisibleLine: Long = 0,
        /** Bookmarked lines, from 0. */
        val bookmarks: List<Long> = emptyList(),
        val language: String? = null,
    )

    val isEmpty: Boolean get() = documents.isEmpty() && subDocuments.isEmpty()

    fun encoded(): String = json.encodeToString(this)

    companion object {
        /** Bumped when the stored shape changes; an unknown version is ignored rather than guessed at. */
        const val VERSION = 1
        private val json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }

        /** Null for anything this version does not understand: a damaged file costs the tabs, never the start. */
        fun decoded(text: String): SessionState? = try {
            json.decodeFromString<SessionState>(text).takeIf { it.version == VERSION }
        } catch (_: SerializationException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }
}
