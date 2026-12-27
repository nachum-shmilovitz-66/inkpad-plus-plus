package app.inkpad.feedback

/** A picture or file attached to Send Feedback. */
class FeedbackAttachment(val name: String, val data: ByteArray) {
    val isImage: Boolean get() = name.substringAfterLast('.').lowercase() in FeedbackAttachments.IMAGES
}

/** Why a file was left out. */
sealed interface AttachmentRefusal {
    val name: String

    data class NotAllowed(override val name: String) : AttachmentRefusal
    data class TooBig(override val name: String) : AttachmentRefusal

    /** Its app didn't hand it over. */
    data class Unreadable(override val name: String) : AttachmentRefusal
}

/**
 * Send Feedback's attachments: images and text only (the developer never gets programs or archives from strangers), 12 MB in all
 * (the service's zip limit), each named by its bare file name. A list that never changes: adding gives a new one.
 */
class FeedbackAttachments(val items: List<FeedbackAttachment> = emptyList(), private val pasted: Int = 0) {
    val totalBytes: Long get() = items.sumOf { it.data.size.toLong() }

    /** Why a file of this name and size can't be added, or null when it can. */
    fun refusal(name: String, size: Long): AttachmentRefusal? = when {
        extension(name) !in IMAGES + TEXTS -> AttachmentRefusal.NotAllowed(name)
        totalBytes + size > MAX_BYTES -> AttachmentRefusal.TooBig(name)
        else -> null
    }

    /** With the file, by its own name made unique; the caller has asked [refusal] first. */
    fun plus(rawName: String, data: ByteArray): FeedbackAttachments {
        val name = fileName(rawName)
        check(refusal(name, data.size.toLong()) == null) { "refused" }
        val extension = name.substringAfterLast('.')
        // A file name may have 255 bytes at most, also with "-2" added.
        var stem = name.substringBeforeLast('.')
        while (stem.toByteArray().size > 200) stem = Feedback.cut(stem, stem.length - 1)
        val names = sequenceOf("$stem.$extension") + generateSequence(2) { it + 1 }.map { "$stem-$it.$extension" }
        val unique = names.first { candidate -> items.none { it.name.equals(candidate, ignoreCase = true) } }
        return FeedbackAttachments(items + FeedbackAttachment(unique, data), pasted)
    }

    /** The name of the next pasted image: "pasted-1.png", "pasted-2.png", ... */
    fun nextPasted() = "pasted-${pasted + 1}.png"

    fun plusPasted(png: ByteArray) = plus(nextPasted(), png).let { FeedbackAttachments(it.items, pasted + 1) }

    fun minus(attachment: FeedbackAttachment) = FeedbackAttachments(items - attachment, pasted)

    companion object {
        val IMAGES = setOf("png", "jpg", "jpeg", "gif", "bmp", "heic")
        val TEXTS = setOf("csv", "json", "log", "md", "txt", "xml")
        const val MAX_BYTES = FeedbackService.MAX_ZIP_BYTES

        /** For a file whose app gives no name with an extension. */
        private val TYPES = mapOf(
            "image/png" to "png", "image/jpeg" to "jpg", "image/gif" to "gif", "image/bmp" to "bmp",
            "image/x-ms-bmp" to "bmp", "image/heic" to "heic",
            "text/plain" to "txt", "text/csv" to "csv", "text/markdown" to "md", "text/xml" to "xml",
            "application/json" to "json", "application/xml" to "xml",
        )

        private fun extension(name: String) = name.substringAfterLast('.', "").lowercase()

        /** The last part of a name, with no folder: both / and \ end a folder, and "." or ".." is no name. */
        fun fileName(raw: String): String {
            val last = raw.filterNot { it.isISOControl() }.split('/', '\\').lastOrNull { it.isNotEmpty() }.orEmpty()
            return if (last == "." || last == "..") "" else last
        }

        /** The file's own name; without an extension it gets its type's. */
        fun nameFor(displayName: String?, type: String?): String {
            val name = fileName(displayName.orEmpty()).ifEmpty { "file" }
            return if ('.' in name.drop(1)) name else TYPES[type]?.let { "$name.$it" } ?: name
        }
    }
}
