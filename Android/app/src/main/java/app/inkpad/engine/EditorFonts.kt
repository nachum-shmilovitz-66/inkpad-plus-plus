package app.inkpad.engine

/**
 * Font names from upstream's and Inkpad's themes, mapped to what Android has: generic families only.
 * Themes name fonts of Windows and the Mac, nearly all of them code fonts, so an unknown name is
 * monospaced too: a proportional fallback would break every column.
 */
object EditorFonts {
    const val MONOSPACE = "monospace"

    private val proportional = mapOf(
        "arial" to "sans-serif", "helvetica" to "sans-serif", "helvetica neue" to "sans-serif", "verdana" to "sans-serif",
        "tahoma" to "sans-serif", "segoe ui" to "sans-serif", "trebuchet ms" to "sans-serif", "calibri" to "sans-serif",
        "microsoft sans serif" to "sans-serif", "ms sans serif" to "sans-serif", "roboto" to "sans-serif", "sans-serif" to "sans-serif",
        "times" to "serif", "times new roman" to "serif", "georgia" to "serif", "cambria" to "serif", "serif" to "serif",
        "comic sans ms" to "casual", "casual" to "casual",
    )

    fun family(name: String): String = proportional[name.trim().lowercase()] ?: MONOSPACE
}
