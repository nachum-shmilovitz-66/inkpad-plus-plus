package app.inkpad.edit

import app.inkpad.app.KeyValueStore
import app.inkpad.engine.ScintillaView
import app.inkpad.generated.Sci
import kotlin.math.max
import kotlin.math.min
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** upstream's Column Editor settings, stored with the Mac's names. */
@Serializable
data class ColumnEditorSettings(
    val mode: Mode = Mode.NUMBER,
    val text: String = "",
    val initial: Long = 0,
    val increase: Long = 0,
    val repeatCount: Long = 0,
    val format: Format = Format.DEC,
    val leading: Leading = Leading.NONE,
) {
    @Serializable
    enum class Mode { @SerialName("text") TEXT, @SerialName("number") NUMBER }

    @Serializable
    enum class Format(val base: Int) {
        @SerialName("dec") DEC(10),
        @SerialName("hex") HEX(16),
        @SerialName("hexUppercase") HEX_UPPERCASE(16),
        @SerialName("oct") OCT(8),
        @SerialName("bin") BIN(2),
    }

    @Serializable
    enum class Leading { @SerialName("none") NONE, @SerialName("zeros") ZEROS, @SerialName("spaces") SPACES }

    fun save(values: KeyValueStore) {
        values[KEY] = json.encodeToString(serializer(), this)
    }

    companion object {
        private const val KEY = "ColumnEditor"
        private val json = Json {
            encodeDefaults = true
            ignoreUnknownKeys = true
        }

        fun load(values: KeyValueStore): ColumnEditorSettings = values[KEY]?.let {
            try {
                json.decodeFromString(serializer(), it)
            } catch (_: IllegalArgumentException) {
                null
            }
        } ?: ColumnEditorSettings()
    }
}

/**
 * upstream's Column Editor: inserts a text, or a number sequence, in every line of a column selection (or every
 * selection), or from the caret's line to the end at the caret's column.
 */
object ColumnEditor {
    /** Each value [repeat] times (0 counts as 1), stepping by [increase], until [count] values. */
    fun numbers(count: Int, initial: Long, increase: Long, repeat: Long): List<Long> {
        val values = ArrayList<Long>(count)
        var current = initial
        val times = max(repeat, 1)
        while (values.size < count) {
            var i = 0L
            while (i++ < times && values.size < count) values += current
            current += increase
        }
        return values
    }

    fun format(number: Long, format: ColumnEditorSettings.Format): String =
        number.toString(format.base).let { if (format == ColumnEditorSettings.Format.HEX_UPPERCASE) it.uppercase() else it }

    /**
     * The strings to insert: every number as wide as the wider of the first and last, padded with leading zeros or
     * spaces, or, with no leading, left-aligned with trailing spaces.
     */
    fun numberStrings(count: Int, settings: ColumnEditorSettings): List<String> {
        val values = numbers(count, settings.initial, settings.increase, settings.repeatCount)
        val last = values.lastOrNull() ?: return emptyList()
        val width = max(format(settings.initial, settings.format).length, format(last, settings.format).length)
        return values.map { value ->
            val digits = format(value, settings.format)
            when (settings.leading) {
                ColumnEditorSettings.Leading.ZEROS -> digits.padStart(width, '0')
                ColumnEditorSettings.Leading.SPACES -> digits.padStart(width, ' ')
                ColumnEditorSettings.Leading.NONE -> digits.padEnd(width, ' ')
            }
        }
    }

    /** A number field read in the chosen base; null when not one. An empty field is 0, as upstream reads it. */
    fun parse(text: String, base: Int): Long? {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return 0
        return trimmed.toLongOrNull(base)?.takeIf { it >= 0 }
    }

    private fun strings(count: Int, settings: ColumnEditorSettings): List<String> =
        if (settings.mode == ColumnEditorSettings.Mode.TEXT) List(count) { settings.text } else numberStrings(count, settings)

    /** One undo step. */
    fun apply(settings: ColumnEditorSettings, editor: ScintillaView) {
        val rectangular = editor.send(Sci.SCI_SELECTIONISRECTANGLE) != 0L
        val selections = editor.send(Sci.SCI_GETSELECTIONS)
        editor.send(Sci.SCI_BEGINUNDOACTION)
        try {
            if (rectangular || selections > 1) replaceSelections(settings, editor) else insertDownwards(settings, editor)
        } finally {
            editor.send(Sci.SCI_ENDUNDOACTION)
        }
    }

    private class Piece(val index: Int, val left: Long, val right: Long, val anchorVirtual: Long, val caretVirtual: Long, val caretFirst: Boolean)
    private class Result(val index: Int, val start: Long, val end: Long, val caretFirst: Boolean)

    /**
     * Every selection (each line of a rectangle) is replaced by its string, padding lines that end before the column;
     * afterwards each selection spans what was inserted.
     */
    private fun replaceSelections(settings: ColumnEditorSettings, editor: ScintillaView) {
        val count = editor.send(Sci.SCI_GETSELECTIONS).toInt()
        if (count <= 1) return   // a one-line rectangle: upstream does nothing either
        val pieces = (0 until count).map { i ->
            fun get(message: Int) = editor.send(message, i.toLong())
            val anchor = get(Sci.SCI_GETSELECTIONNANCHOR)
            val caret = get(Sci.SCI_GETSELECTIONNCARET)
            val av = get(Sci.SCI_GETSELECTIONNANCHORVIRTUALSPACE)
            val cv = get(Sci.SCI_GETSELECTIONNCARETVIRTUALSPACE)
            Piece(i, min(anchor, caret), max(anchor, caret), av, cv, if (anchor == caret) cv < av else caret < anchor)
        }.sortedBy { it.left }
        val strings = strings(count, settings)
        var offset = 0L
        val results = ArrayList<Result>(count)
        for ((n, piece) in pieces.withIndex()) {
            var left = piece.left + offset
            var right = piece.right + offset
            val va = min(piece.anchorVirtual, piece.caretVirtual)
            val vc = max(piece.anchorVirtual, piece.caretVirtual)
            if (va > 0) {
                editor.send(Sci.SCI_INSERTTEXT, left, " ".repeat(vc.toInt()))
                left += va
                right += vc
                offset += vc
            }
            val bytes = strings[n].toByteArray()
            editor.send(Sci.SCI_SETTARGETRANGE, left, right)
            editor.replaceTarget(bytes)
            offset += bytes.size - (right - left)
            results += Result(piece.index, left, left + bytes.size, piece.caretFirst)
        }
        editor.send(Sci.SCI_SETSELECTIONMODE, Sci.SC_SEL_STREAM.toLong())
        for ((i, r) in results.sortedBy { it.index }.withIndex()) {
            val message = if (i == 0) Sci.SCI_SETSELECTION else Sci.SCI_ADDSELECTION
            editor.send(message, if (r.caretFirst) r.start else r.end, if (r.caretFirst) r.end else r.start)
        }
    }

    /** From the caret's line to the last, the string goes in at the caret's column; a shorter line is padded up to it. */
    private fun insertDownwards(settings: ColumnEditorSettings, editor: ScintillaView) {
        val caret = editor.send(Sci.SCI_GETCURRENTPOS)
        val column = editor.send(Sci.SCI_GETCOLUMN, caret)
        val firstLine = editor.send(Sci.SCI_LINEFROMPOSITION, caret)
        val lastLine = editor.send(Sci.SCI_GETLINECOUNT) - 1
        val strings = strings((lastLine - firstLine + 1).toInt(), settings)
        for ((n, line) in (firstLine..lastLine).withIndex()) {
            val lineStart = editor.send(Sci.SCI_POSITIONFROMLINE, line)
            val lineEnd = editor.send(Sci.SCI_GETLINEENDPOSITION, line)
            val endColumn = editor.send(Sci.SCI_GETCOLUMN, lineEnd)
            if (endColumn < column) {
                editor.send(Sci.SCI_INSERTTEXT, lineEnd, " ".repeat((column - endColumn).toInt()) + strings[n])
            } else {
                val at = editor.send(Sci.SCI_FINDCOLUMN, line, column).coerceAtLeast(lineStart).coerceAtMost(lineEnd)
                editor.send(Sci.SCI_INSERTTEXT, at, strings[n])
            }
        }
    }
}
