package app.inkpad.search

import androidx.annotation.PluralsRes
import androidx.annotation.StringRes
import app.inkpad.R

/**
 * A user-visible text before it is read from the resources, so the search logic can be tested without
 * them. An argument may be a [Phrase] itself.
 */
data class Phrase(@StringRes val text: Int = 0, val args: List<Any> = emptyList(), @PluralsRes val plural: Int = 0, val count: Int = 0) {
    companion object {
        fun of(@StringRes text: Int, vararg args: Any) = Phrase(text, args.toList())
        fun count(@PluralsRes plural: Int, count: Int, vararg args: Any) = Phrase(args = args.toList(), plural = plural, count = count)
    }
}

/** The colour classes of upstream's Find dialog status line. */
enum class SearchStatusKind { NOT_FOUND, MESSAGE, WRAPPED, WARNING }

data class SearchStatus(val kind: SearchStatusKind, val text: Phrase)

/** Where a search or an "all" operation looked, appended to upstream's messages. */
enum class SearchScope(@StringRes val text: Int) {
    SELECTION(R.string.search_scope_selection),
    ENTIRE_FILE(R.string.search_scope_file),
    START_TO_CARET(R.string.search_scope_start_to_caret),
    CARET_TO_END(R.string.search_scope_caret_to_end),
}

/** upstream's english.xml find-status strings. */
object SearchMessages {
    private fun status(kind: SearchStatusKind, @StringRes text: Int, vararg args: Any) = SearchStatus(kind, Phrase.of(text, *args))

    fun cantFind(text: String, scope: SearchScope) =
        status(SearchStatusKind.NOT_FOUND, R.string.search_cant_find, abbreviated(text), Phrase.of(scope.text))

    val endReached = status(SearchStatusKind.WRAPPED, R.string.search_end_reached)
    val topReached = status(SearchStatusKind.WRAPPED, R.string.search_top_reached)
    val invalidRegex = status(SearchStatusKind.NOT_FOUND, R.string.search_invalid_regex)
    val tooComplex = status(SearchStatusKind.NOT_FOUND, R.string.search_too_complex)
    val replaceAllTooComplex = status(SearchStatusKind.NOT_FOUND, R.string.search_replace_all_too_complex)
    val regexBackward = status(SearchStatusKind.NOT_FOUND, R.string.search_regex_backward)

    private fun counted(plural: Int, n: Int, vararg args: Any) = SearchStatus(SearchStatusKind.MESSAGE, Phrase.count(plural, n, *args))

    fun count(n: Int, scope: SearchScope) = counted(R.plurals.search_count, n, SearchResultsFormat.commafy(n), Phrase.of(scope.text))
    fun marked(n: Int, scope: SearchScope) = counted(R.plurals.search_marked, n, SearchResultsFormat.commafy(n), Phrase.of(scope.text))
    fun replacedAll(n: Int, scope: SearchScope) = counted(R.plurals.search_replaced_all, n, n, Phrase.of(scope.text))
    fun replacedInOpenedFiles(n: Int) = counted(R.plurals.search_replaced_opened, n, n)
    fun replacedInFiles(n: Int) = counted(R.plurals.search_replaced_files, n, n)

    val replaceEndReached = status(SearchStatusKind.WRAPPED, R.string.search_replace_end_reached)
    val replaceTopReached = status(SearchStatusKind.WRAPPED, R.string.search_replace_top_reached)
    val replacedNextFound = status(SearchStatusKind.MESSAGE, R.string.search_replaced_next_found)
    val replacedOnly = status(SearchStatusKind.MESSAGE, R.string.search_replaced_only)
    val replacedNoMore = status(SearchStatusKind.MESSAGE, R.string.search_replaced_no_more)
    fun replaceNotFound(scope: SearchScope) = status(SearchStatusKind.NOT_FOUND, R.string.search_replace_not_found, Phrase.of(scope.text))
    val replaceReadOnly = status(SearchStatusKind.NOT_FOUND, R.string.search_replace_read_only)
    val replaceAllReadOnly = status(SearchStatusKind.NOT_FOUND, R.string.search_replace_all_read_only)

    /** upstream shortens the quoted text beyond 32 characters to 28 plus "...". */
    fun abbreviated(text: String): String {
        if (text.codePointCount(0, text.length) <= 32) return text
        return text.substring(0, text.offsetByCodePoints(0, 28)) + "..."
    }

    /** The tooltip upstream adds to a failed search unless the options were already the widest. */
    fun hint(options: SearchOptions): Phrase? =
        if (options.wrapAround && !options.matchCase && !options.effectiveWholeWord) null else Phrase.of(R.string.search_hint_widen)
}
