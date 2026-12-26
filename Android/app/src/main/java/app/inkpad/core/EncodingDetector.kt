package app.inkpad.core

import app.inkpad.generated.codePageTable

/** Guesses the charset name of a sample, or null when it has no guess. The app passes uchardet through JNI. */
fun interface CharsetDetector {
    fun charsetName(sample: ByteArray): String?
}

/**
 * Encoding detection for files without a BOM, as upstream does it: uchardet guesses a charset
 * name from the start of the file, and EncodingMapper turns the name into a code page.
 */
object EncodingDetector {
    /** upstream runs uchardet on the first block it reads; the same amount is used here. */
    const val SAMPLE_SIZE = 128 * 1024

    /** The detector's guess for `data` as a code page (65001 = UTF-8), or null when it has none. */
    fun detectCodePage(data: ByteArray, detector: CharsetDetector?): Int? {
        if (detector == null || data.isEmpty()) return null
        val sample = if (data.size > SAMPLE_SIZE) data.copyOf(SAMPLE_SIZE) else data
        return detector.charsetName(sample)?.let(::codePage)
    }

    /**
     * Case-insensitive match against each code page's aliases. TIS-620 is ignored, as in upstream
     * (uchardet often reports it wrongly for UTF-8). Two names uchardet reports that upstream's
     * table misses are added: KOI8-R and ISO-8859-8-I (logical-order Hebrew).
     */
    fun codePage(forCharset: String): Int? {
        val key = forCharset.lowercase()
        if (key.isEmpty() || key == "tis-620") return null
        if (key == "utf-8" || key == "utf8") return 65001
        return extraAliases[key]
            ?: codePageTable.firstOrNull { info -> info.aliases.any { it.lowercase() == key } }?.codePage
    }

    private val extraAliases = mapOf("koi8-r" to 20866, "iso-8859-8-i" to 28598)
}
