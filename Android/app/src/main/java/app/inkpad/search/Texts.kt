package app.inkpad.search

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import app.inkpad.R
import app.inkpad.engine.plainText

/** The words of a [Phrase] from the resources. */
fun Context.resolve(phrase: Phrase): String {
    val args = phrase.args.map { if (it is Phrase) resolve(it) else it }.toTypedArray()
    return if (phrase.plural != 0) resources.getQuantityString(phrase.plural, phrase.count, *args) else getString(phrase.text, *args)
}

/** The results pane's words. */
class ResourceTexts(private val context: Context) : ResultsTexts {
    override fun searchHeader(term: String, hits: Int, files: Int, searched: Int, inSelection: Boolean, mode: String): String {
        val resources = context.resources
        val found = resources.getQuantityString(R.plurals.search_header_hits, hits, SearchResultsFormat.commafy(hits))
        val where = resources.getQuantityString(
            if (inSelection) R.plurals.search_header_selections else R.plurals.search_header_files, files, SearchResultsFormat.commafy(files),
        )
        return context.getString(R.string.search_header, term, found, where, SearchResultsFormat.commafy(searched), mode)
    }

    override fun fileHeader(path: String, hits: Int): String = "  " + context.getString(
        R.string.search_file_header, path, context.resources.getQuantityString(R.plurals.search_header_hits, hits, SearchResultsFormat.commafy(hits)),
    )

    override fun linePrefix(number: String): String = context.getString(R.string.search_line_prefix, number)

    override fun modeLabel(options: SearchOptions): String {
        val name = context.getString(
            when (options.mode) {
                SearchMode.NORMAL -> R.string.search_label_normal
                SearchMode.EXTENDED -> R.string.search_label_extended
                SearchMode.REGEX -> if (options.effectiveDotMatchesNewline) R.string.search_label_regex_dot else R.string.search_label_regex
            },
        )
        val flags = listOfNotNull(
            context.getString(R.string.search_label_case).takeIf { options.matchCase },
            context.getString(R.string.search_label_word).takeIf { options.effectiveWholeWord },
        )
        return if (flags.isEmpty()) "[$name]" else "[$name: ${flags.joinToString("/")}]"
    }

    override fun title(hits: Int?): String = if (hits == null) context.getString(R.string.search_results) else context.resources.getQuantityString(
        R.plurals.search_results_title, hits, SearchResultsFormat.commafy(hits),
    )
}

/** What the search commands put on and take from the clipboard. */
interface SearchClipboard {
    /** False when the text was refused; the user has been told. */
    fun copy(text: String): Boolean
    fun paste(): String?
}

/** The system's clipboard; [refused] hears that a text is too large for it. */
class SystemClipboard(context: Context, private val refused: () -> Unit) : SearchClipboard {
    private val manager = context.getSystemService(ClipboardManager::class.java)

    override fun copy(text: String): Boolean = try {
        manager.setPrimaryClip(ClipData.newPlainText(null, text))
        true
    } catch (_: RuntimeException) {
        refused()
        false
    }

    override fun paste(): String? = manager.primaryClip?.plainText()
}
