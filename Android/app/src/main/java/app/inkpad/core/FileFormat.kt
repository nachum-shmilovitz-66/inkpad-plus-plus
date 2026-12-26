package app.inkpad.core

/**
 * The encoding a document will be saved in, and the one it was last loaded or saved in.
 * A conversion only changes the target; the buffer (UTF-8 in Scintilla) is untouched, so the
 * document is dirty exactly when the target differs from what is on disk.
 */
class FileFormat(encoding: TextEncoding) {
    var encoding: TextEncoding = encoding
        private set
    var savedEncoding: TextEncoding = encoding
        private set

    val isEncodingChanged: Boolean get() = encoding != savedEncoding

    /**
     * upstream's "Convert to …". Throws [UnrepresentableException], leaving the format unchanged,
     * when the save path could not write the text in `target`.
     */
    fun convert(utf8: ByteArray, target: TextEncoding) {
        TextFile.encode(utf8, target)
        encoding = target
    }

    /** The document was written to disk in `encoding`. */
    fun markSaved() {
        savedEncoding = encoding
    }

    companion object {
        /** upstream's Encoding menu order. */
        val menuOrder: List<TextEncoding> =
            listOf(TextEncoding.Ansi, TextEncoding.Utf8, TextEncoding.Utf8Bom, TextEncoding.Utf16BE, TextEncoding.Utf16LE)

        /**
         * The encodings the status bar offers: upstream's five, plus the document's detected legacy
         * code page, so that it can be converted back to after a change.
         */
        fun choices(current: TextEncoding): List<TextEncoding> = if (current in menuOrder) menuOrder else menuOrder + current
    }
}
