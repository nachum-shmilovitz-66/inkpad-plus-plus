package app.inkpad.core

/** Content and file-name based language detection. */
object LanguageDetector {
    private val shebangs = listOf(
        "sh" to "bash", "python" to "python", "perl" to "perl", "php" to "php", "ruby" to "ruby", "node" to "javascript.js",
    )
    private val prefixes = listOf("<?xml" to "xml", "<?php" to "php", "<html" to "html", "<!DOCTYPE html" to "html", "<?" to "php")
    private val boms = listOf(intArrayOf(0xEF, 0xBB, 0xBF), intArrayOf(0xFE, 0xFF, 0x00), intArrayOf(0xFF, 0xFE, 0x00))
    private const val BLANK = " \t\r\n"

    /**
     * upstream's detectLanguageFromTextBeginning: after a BOM and leading blank space, at most
     * 40 bytes of the first line. "#!" lines are matched by substring in a fixed order ("sh"
     * first, so any shell wins), others by prefix; all case-sensitive.
     */
    fun fromTextBeginning(data: ByteArray): String? {
        val length = minOf(data.size, 4096)
        if (length <= 3) return null
        var start = if (boms.any { bom -> bom.indices.all { data[it] == bom[it].toByte() } }) 3 else 0
        while (start < length && data[start].toInt().toChar() in BLANK) start++
        var end = start
        while (end < minOf(length, start + 40) && data[end].toInt().toChar() !in "\r\n") end++
        val text = data.decodeToString(start, end)
        if (text.startsWith("#!")) return shebangs.firstOrNull { it.first in text }?.second
        return prefixes.firstOrNull { text.startsWith(it.first) }?.second
    }

    /** File names upstream recognises without an extension, compared ignoring case. */
    val fileNames: Map<String, String> = mapOf(
        "makefile" to "makefile", "gnumakefile" to "makefile", "cmakelists.txt" to "cmake",
        "sconstruct" to "python", "sconscript" to "python", "wscript" to "python",
        "rakefile" to "ruby", "vagrantfile" to "ruby", "crontab" to "bash", "pkgbuild" to "bash", "apkbuild" to "bash",
    )
}
