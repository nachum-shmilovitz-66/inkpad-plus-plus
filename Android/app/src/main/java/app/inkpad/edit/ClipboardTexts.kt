package app.inkpad.edit

/** A document as Copy to Clipboard sees it: its name, and its folder when its address tells one. */
data class NamedDocument(val name: String, val folder: String?) {
    val path: String get() = folder?.let { "${it.removeSuffix("/")}/$name" } ?: name
}

/** Copy Current Full File path / Filename / Dir. Path, Copy All Filenames / File Paths. */
object ClipboardTexts {
    const val PATH = 0
    const val NAME = 1
    const val FOLDER = 2
    const val ALL_NAMES = 3
    const val ALL_PATHS = 4

    fun text(tag: Int, active: NamedDocument, all: List<NamedDocument>): String? = when (tag) {
        PATH -> active.path
        NAME -> active.name
        FOLDER -> active.folder
        ALL_NAMES -> all.joinToString("") { it.name + "\n" }
        ALL_PATHS -> all.joinToString("") { it.path + "\n" }
        else -> null
    }

    /**
     * The folder a document's address names: a file's own, or the one in the storage provider's document id
     * ("primary:Documents/a.txt"). Null for providers whose ids are not paths (cloud storage, Downloads).
     * [segments] are the address's decoded path segments.
     */
    fun folder(scheme: String?, authority: String?, segments: List<String>): String? {
        if (scheme == "file") return "/" + segments.dropLast(1).joinToString("/")
        if (scheme != "content" || authority != "com.android.externalstorage.documents") return null
        val marker = segments.lastIndexOf("document")
        val id = segments.getOrNull(marker + 1)?.takeIf { marker >= 0 } ?: return null
        val volume = id.substringBefore(':', "")
        val root = when (volume) {
            "" -> return null
            "primary" -> "/storage/emulated/0"
            "home" -> "/storage/emulated/0/Documents"
            else -> "/storage/$volume"
        }
        val parent = id.substringAfter(':').substringBeforeLast('/', "")
        return if (parent.isEmpty()) root else "$root/$parent"
    }
}
