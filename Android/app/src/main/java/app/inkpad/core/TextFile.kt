package app.inkpad.core

import app.inkpad.generated.codePageTable

/** File encodings, named as in upstream's Encoding menu and status bar. */
sealed interface TextEncoding {
    val statusName: String

    data object Utf8 : TextEncoding {
        override val statusName = "UTF-8"
    }

    data object Utf8Bom : TextEncoding {
        override val statusName = "UTF-8-BOM"
    }

    data object Utf16LE : TextEncoding {
        override val statusName = "UTF-16 LE BOM"
    }

    data object Utf16BE : TextEncoding {
        override val statusName = "UTF-16 BE BOM"
    }

    /** "ANSI": Windows-1252 (upstream's ANSI is the system code page; 1252 is the Western one). */
    data object Ansi : TextEncoding {
        override val statusName = "ANSI"
    }

    /** A legacy code page from upstream's Character sets, found by encoding detection. Always one listed in `codePageTable`. */
    data class CodePage(val codePage: Int) : TextEncoding {
        override val statusName: String
            get() = codePageTable.firstOrNull { it.codePage == codePage }?.name ?: "Code page $codePage"
    }
}

/** Line endings; `eolMode` is Scintilla's SC_EOL_* value. */
enum class LineEnding(val eolMode: Int) {
    CRLF(0),
    CR(1),
    LF(2);

    val statusName: String
        get() = when (this) {
            CRLF -> "Windows (CR LF)"
            CR -> "Macintosh (CR)"
            LF -> "Unix (LF)"
        }

    val bytes: ByteArray
        get() = when (this) {
            CRLF -> byteArrayOf(0x0D, 0x0A)
            CR -> byteArrayOf(0x0D)
            LF -> byteArrayOf(0x0A)
        }

    companion object {
        /** upstream's Edit › EOL Conversion order. */
        val menuOrder = listOf(CRLF, LF, CR)

        /** The first line ending in the text decides, as in upstream. */
        fun detect(utf8: ByteArray): LineEnding? {
            var previousCR = false
            for (byte in utf8) {
                if (previousCR) return if (byte == LINE_FEED) CRLF else CR
                if (byte == CARRIAGE_RETURN) previousCR = true else if (byte == LINE_FEED) return LF
            }
            return if (previousCR) CR else null
        }

        /**
         * Rewrites every line ending in UTF-8 text (CR LF, lone CR and lone LF alike) as `target`.
         * The number of lines never changes, so line-based positions stay valid.
         */
        fun convert(utf8: ByteArray, target: LineEnding): ByteArray {
            val eol = target.bytes
            // Sized first, so that a large document is never copied while the result grows.
            var size = 0
            forEachByte(utf8, eol) { size = Math.addExact(size, 1) }
            val out = ByteArray(size)
            var at = 0
            forEachByte(utf8, eol) { out[at++] = it }
            return out
        }

        private inline fun forEachByte(utf8: ByteArray, eol: ByteArray, emit: (Byte) -> Unit) {
            var index = 0
            while (index < utf8.size) {
                val byte = utf8[index++]
                if (byte == CARRIAGE_RETURN || byte == LINE_FEED) {
                    for (b in eol) emit(b)
                    if (byte == CARRIAGE_RETURN && index < utf8.size && utf8[index] == LINE_FEED) index++
                } else {
                    emit(byte)
                }
            }
        }

        private const val CARRIAGE_RETURN: Byte = 0x0D
        private const val LINE_FEED: Byte = 0x0A
    }
}

/** The text holds characters that cannot be saved as `encoding`. */
class UnrepresentableException(val encoding: TextEncoding) : Exception()

/** The file, of `size` bytes, is too big to be opened. */
class TooLargeException(val size: Long) : Exception()

/** Decodes file bytes into the UTF-8 buffer Scintilla edits, and encodes them back on save. */
object TextFile {
    /**
     * upstream and the desktop ports refuse files over 2 GB; Android gives an app a small heap and
     * the whole file is held in memory more than once, so the limit here is 256 MB.
     * The app checks the size before it reads a byte.
     */
    const val MAXIMUM_OPEN_SIZE: Long = 256L * 1024 * 1024

    private val utf8Bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())
    private val utf16LEBom = byteArrayOf(0xFF.toByte(), 0xFE.toByte())
    private val utf16BEBom = byteArrayOf(0xFE.toByte(), 0xFF.toByte())

    /** `utf8` may be the very array that was decoded (plain UTF-8 needs no copy). */
    class Loaded(
        val utf8: ByteArray, val encoding: TextEncoding, val lineEnding: LineEnding?,
        /** A Parquet file, shown as text (#23): read-only, and never written into its file. */
        val isTable: Boolean = false,
    )

    /** [text]: what `ParquetTable` made of the file. */
    fun table(text: ByteArray) = Loaded(text, TextEncoding.Utf8, LineEnding.LF, isTable = true)

    /** The name proposed for a table's text: "orders.parquet" gives "orders.txt". */
    fun tableName(name: String): String = name.substringBeforeLast('.').ifEmpty { name } + ".txt"

    fun checkSize(size: Long) {
        if (size > MAXIMUM_OPEN_SIZE) throw TooLargeException(size)
    }

    /** `detector` is null when the user turned "Autodetect character encoding" off. */
    fun decode(bytes: ByteArray, detector: CharsetDetector?): Loaded {
        checkSize(bytes.size.toLong())
        return when {
            bytes.startsWith(utf8Bom) -> loaded(bytes.copyOfRange(utf8Bom.size, bytes.size), TextEncoding.Utf8Bom)
            bytes.startsWith(utf16LEBom) -> decodeUtf16(bytes, TextEncoding.Utf16LE)
            bytes.startsWith(utf16BEBom) -> decodeUtf16(bytes, TextEncoding.Utf16BE)
            // Valid UTF-8 first: multi-byte UTF-8 sequences almost never occur by chance in a
            // legacy code page, while uchardet can misread short UTF-8 text.
            isValidUtf8(bytes) -> loaded(bytes, TextEncoding.Utf8)
            else -> EncodingDetector.detectCodePage(bytes, detector)?.let { decodeCodePage(bytes, it) } ?: decodeAnsi(bytes)
        }
    }

    /**
     * The bytes to write. Never loses or replaces a character: what cannot be represented throws
     * [UnrepresentableException]. For UTF-8 the result is `utf8` itself.
     */
    fun encode(utf8: ByteArray, encoding: TextEncoding): ByteArray {
        val body = when (encoding) {
            TextEncoding.Utf8 -> utf8
            TextEncoding.Utf8Bom -> ByteArray(Math.addExact(utf8.size, utf8Bom.size)).also {
                utf8Bom.copyInto(it)
                utf8.copyInto(it, utf8Bom.size)
            }
            TextEncoding.Utf16LE -> transcode(utf8, Charsets.UTF_8, Charsets.UTF_16LE, prefix = utf16LEBom)
            TextEncoding.Utf16BE -> transcode(utf8, Charsets.UTF_8, Charsets.UTF_16BE, prefix = utf16BEBom)
            TextEncoding.Ansi -> CodePageCoding.fromUtf8(utf8, 1252)
            is TextEncoding.CodePage -> CodePageCoding.fromUtf8(utf8, encoding.codePage)
        }
        return body ?: throw UnrepresentableException(encoding)
    }

    /**
     * Decodes with a detected code page. 1252 and ISO 8859-1 are reported as ANSI (that is what
     * ANSI means here). A code page this system cannot convert, bytes it rejects, or bytes that
     * would not be saved back as they were (some double-byte code pages have two codes for one
     * character) give null.
     */
    fun decodeCodePage(bytes: ByteArray, codePage: Int): Loaded? {
        if (codePage == 1252 || codePage == 28591) return decodeAnsi(bytes)
        if (codePageTable.none { it.codePage == codePage }) return null
        val utf8 = CodePageCoding.toUtf8(bytes, codePage) ?: return null
        return loaded(utf8, TextEncoding.CodePage(codePage))
    }

    private fun loaded(utf8: ByteArray, encoding: TextEncoding) = Loaded(utf8, encoding, LineEnding.detect(utf8))

    /** Every byte has a character in our Windows-1252, so this never fails and always saves back exactly. */
    private fun decodeAnsi(bytes: ByteArray): Loaded =
        loaded(checkNotNull(transcode(bytes, Windows1252, Charsets.UTF_8)), TextEncoding.Ansi)

    /**
     * A broken UTF-16 file (odd length, unpaired surrogate) is opened as ANSI, BOM and all:
     * decoding it with replacement characters would change its bytes on the next save.
     */
    private fun decodeUtf16(bytes: ByteArray, encoding: TextEncoding): Loaded {
        val charset = if (encoding == TextEncoding.Utf16LE) Charsets.UTF_16LE else Charsets.UTF_16BE
        val utf8 = transcode(bytes, charset, Charsets.UTF_8, offset = 2) ?: return decodeAnsi(bytes)
        return loaded(utf8, encoding)
    }

    private fun ByteArray.startsWith(prefix: ByteArray): Boolean = size >= prefix.size && prefix.indices.all { this[it] == prefix[it] }
}
