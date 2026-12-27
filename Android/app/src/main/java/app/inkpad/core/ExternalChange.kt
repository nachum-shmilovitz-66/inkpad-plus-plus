package app.inkpad.core

import kotlinx.serialization.Serializable

/** What a file looked like when it was last read or written. A provider that tells neither gives -1. */
@Serializable
data class FileSnapshot(val size: Long, val modified: Long)

/** A look at a file that is open. */
sealed interface FileLook {
    data class Found(val snapshot: FileSnapshot) : FileLook

    /** Deleted, moved, or its access was taken back. */
    data object Gone : FileLook

    /** Its provider doesn't answer now: nothing is concluded from that. */
    data object Unknown : FileLook
}

/** What to do about a file that another program changed or deleted (upstream's File Status Auto-Detection). */
enum class ExternalChange {
    NONE,

    /** upstream's "Update silently": nothing would be lost. */
    RELOAD_SILENTLY,
    ASK_TO_RELOAD,

    /** As above, and the reload would lose what was typed. */
    ASK_TO_RELOAD_OVER_EDITS,
    ASK_TO_KEEP;

    companion object {
        /** [changed]: the file's contents differ from the ones last read or written. */
        fun of(look: FileLook, changed: Boolean, isModified: Boolean, updateSilently: Boolean): ExternalChange = when {
            look is FileLook.Gone -> ASK_TO_KEEP
            look !is FileLook.Found || !changed -> NONE
            isModified -> ASK_TO_RELOAD_OVER_EDITS
            updateSilently -> RELOAD_SILENTLY
            else -> ASK_TO_RELOAD
        }
    }
}
