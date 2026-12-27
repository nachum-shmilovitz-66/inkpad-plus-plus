package app.inkpad.search

import app.inkpad.generated.Sci
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** The extra search flags of upstream's Boost regex engine (BoostRegexSearch.h). */
object BoostFlags {
    const val DOT_MATCHES_NEWLINE = 0x10000000L
    const val EMPTY_MATCH_MASK = 0xE0000000L
    const val EMPTY_MATCH_NOT_AFTER_MATCH = 0x20000000L
    const val EMPTY_MATCH_ALL = 0x40000000L
    const val EMPTY_MATCH_ALLOW_AT_START = 0x80000000L
    const val SKIP_CRLF_AS_ONE = 0x08000000L
}

@Serializable
enum class SearchMode {
    @SerialName("normal") NORMAL,
    @SerialName("extended") EXTENDED,
    @SerialName("regex") REGEX,
}

/** upstream's FindOption, with the defaults its FindHistory gives a new user. The JSON keys are the desktop's. */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class SearchOptions(
    @EncodeDefault val mode: SearchMode = SearchMode.NORMAL,
    @EncodeDefault val matchCase: Boolean = false,
    @EncodeDefault val wholeWord: Boolean = false,
    @EncodeDefault val wrapAround: Boolean = true,
    @EncodeDefault val backward: Boolean = false,
    @EncodeDefault val inSelection: Boolean = false,
    @EncodeDefault val dotMatchesNewline: Boolean = false,
    /** Mark tab: bookmark the lines of the matches, and clear earlier marks first. */
    @EncodeDefault val bookmarkLine: Boolean = false,
    @EncodeDefault val purge: Boolean = false,
    /** Find in Files tab. */
    @EncodeDefault val inAllSubfolders: Boolean = true,
    @EncodeDefault val inHiddenFolders: Boolean = false,
) {
    /** Whole word and backward are off in Regex mode, ". matches newline" is on only there (upstream's defaults). */
    val effectiveWholeWord: Boolean get() = wholeWord && mode != SearchMode.REGEX
    val effectiveBackward: Boolean get() = backward && mode != SearchMode.REGEX
    val effectiveDotMatchesNewline: Boolean get() = dotMatchesNewline && mode == SearchMode.REGEX

    /** Searching::buildSearchFlags. */
    val searchFlags: Long
        get() {
            var flags = 0L
            if (effectiveWholeWord) flags = flags or Sci.SCFIND_WHOLEWORD.toLong()
            if (matchCase) flags = flags or Sci.SCFIND_MATCHCASE.toLong()
            if (mode == SearchMode.REGEX) flags = flags or Sci.SCFIND_REGEXP.toLong() or Sci.SCFIND_POSIX.toLong()
            if (effectiveDotMatchesNewline) flags = flags or BoostFlags.DOT_MATCHES_NEWLINE
            return flags
        }

    /** The text Scintilla is given for the find or replace field (Extended mode resolves escapes). */
    fun prepared(text: String): String = if (mode == SearchMode.EXTENDED) ExtendedEscapes.convert(text) else text
}

/**
 * Searching::convertExtendedToString: \n \r \t \0 \\ and the fixed-width numeric escapes \bNNNNNNNN
 * (binary), \oNNN (octal), \dNNN (decimal), \xNN and \uNNNN (hex). An unknown or malformed escape stays
 * as written, backslash included.
 */
object ExtendedEscapes {
    fun convert(text: String): String {
        val out = StringBuilder(text.length)
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (c != '\\' || i + 1 >= text.length) {
                out.append(c)
                i++
                continue
            }
            val code = text[i + 1]
            i += 2
            when (code) {
                'r' -> out.append('\r')
                'n' -> out.append('\n')
                't' -> out.append('\t')
                '0' -> out.append('\u0000')
                '\\' -> out.append('\\')
                'b', 'o', 'd', 'x', 'u' -> {
                    val (base, size) = when (code) {
                        'b' -> 2 to 8
                        'o' -> 8 to 3
                        'd' -> 10 to 3
                        'x' -> 16 to 2
                        else -> 16 to 4
                    }
                    val value = readBase(text, i, size, base)
                    if (value != null) {
                        out.append(value.toChar())
                        i += size
                    } else {
                        out.append('\\').append(code)
                    }
                }
                else -> out.append('\\').append(code)
            }
        }
        return out.toString()
    }

    /** upstream's readBase: exactly [count] digits of [base]; letters count from A = 10. */
    private fun readBase(text: String, start: Int, count: Int, base: Int): Int? {
        if (start + count > text.length) return null
        var value = 0
        for (i in start until start + count) {
            val c = text[i]
            val digit = if (c.code < 0x80) Character.digit(c, 16) else -1
            if (digit < 0 || digit >= base) return null
            value = value * base + digit
        }
        return value
    }
}

/** The Find what / Replace with lists: most recent first, no empty entries, no duplicates ignoring case, as upstream's. */
data class FindHistory(val items: List<String> = emptyList()) {
    fun adding(text: String): FindHistory =
        if (text.isEmpty()) this else FindHistory(listOf(text) + items.filterNot { it.equals(text, ignoreCase = true) })

    /** What survives a restart: the 10 most recent entries shorter than 2048 characters. */
    val saved: List<String> get() = items.filter { it.length < SAVED_LENGTH_LIMIT }.take(SAVED_LIMIT)

    companion object {
        const val SAVED_LIMIT = 10
        const val SAVED_LENGTH_LIMIT = 2048
    }
}
