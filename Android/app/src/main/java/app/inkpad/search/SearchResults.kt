package app.inkpad.search

import java.text.NumberFormat
import java.util.Locale

/** A half-open byte range. */
data class Span(val start: Long, val end: Long)

/** One results-pane line for a document line with at least one hit; several hits on a line are its segments. */
data class SearchResultHit(
    /** How the pane names the document: its name, or its path below the searched folder. */
    val path: String,
    /** The document's address; null for one without a file. */
    val address: String?,
    /** 0-based line in the document. */
    val line: Long,
    /** The hits in the document, in order. */
    val ranges: List<Span>,
    /** The pane line without its line ending: "\tLine 12: …". */
    val text: String,
    /** Where each hit sits in [text] (byte offsets), index-aligned with [ranges]. */
    val segments: List<Span>,
)

/** [header] ("  path (2 hits)") is fixed when the search ran, as in upstream. */
data class SearchResultsFile(val path: String, val address: String?, val header: String, val hits: List<SearchResultHit>)

/** One Find All: its header and the files it found something in. */
data class SearchResultsBlock(val header: String, val files: List<SearchResultsFile>, val hitCount: Int)

/** What a pane line is, so a tap, Enter or Delete knows what it acts on. */
sealed interface PaneLine {
    data class SearchHeader(val block: Int) : PaneLine
    data class FileHeader(val block: Int, val file: Int) : PaneLine
    data class Hit(val block: Int, val file: Int, val hit: Int) : PaneLine
    data object End : PaneLine
}

/** The words of the pane, from the resources. */
interface ResultsTexts {
    /** `Search "foo" (3 hits in 2 files of 5 searched) [Normal: Case/Word]`; [mode] is the bracketed label. */
    fun searchHeader(term: String, hits: Int, files: Int, searched: Int, inSelection: Boolean, mode: String): String
    fun fileHeader(path: String, hits: Int): String

    /** "Line 12: ", [number] already padded. */
    fun linePrefix(number: String): String
    fun modeLabel(options: SearchOptions): String
    fun title(hits: Int?): String
}

object SearchResultsFormat {
    /** upstream cuts a long line: over 2044 characters, and pane text of 2048 bytes or more (to 2041 bytes, then " ..."). */
    const val LINE_CHARACTER_LIMIT = 2044
    const val BYTE_LIMIT = 2048
    const val CUT_BYTES = 2041

    /** The bytes of a line that can ever show: a longer line is not copied out of the document whole. */
    const val LINE_BYTES_USED = LINE_CHARACTER_LIMIT * 4 + 4

    fun searchHeader(
        texts: ResultsTexts, term: String, hits: Int, files: Int, searched: Int, inSelection: Boolean, options: SearchOptions,
    ): String = texts.searchHeader(term.replace("\r", "").replace("\n", ""), hits, files, searched, inSelection, texts.modeLabel(options))

    /** The number right-aligned to the document's widest line number. */
    fun hitPrefix(texts: ResultsTexts, line: Long, lineCount: Long): String {
        val number = (line + 1).toString()
        return "\t" + texts.linePrefix(number.padStart(lineCount.toString().length))
    }

    /** The pane line for [lineText] (UTF-8, no line ending), with upstream's length limits. */
    fun hitText(prefix: String, lineText: ByteArray): String {
        var text = String(lineText, Charsets.UTF_8)
        if (text.codePointCount(0, text.length) > LINE_CHARACTER_LIMIT) text = text.substring(0, text.offsetByCodePoints(0, LINE_CHARACTER_LIMIT))
        var bytes = (prefix + text).toByteArray()
        if (bytes.size >= BYTE_LIMIT) {
            var cut = CUT_BYTES
            while (cut > 0 && bytes[cut].toInt() and 0xC0 == 0x80) cut--   // not inside a UTF-8 sequence
            bytes = bytes.copyOf(cut) + " ...".toByteArray()
        }
        return String(bytes, Charsets.UTF_8)
    }

    fun commafy(n: Int, locale: Locale = Locale.getDefault()): String = NumberFormat.getIntegerInstance(locale).format(n)
}

/** Every search in the pane, newest first, as upstream keeps them. */
class SearchResultsModel {
    var blocks: List<SearchResultsBlock> = emptyList()
        private set

    fun add(block: SearchResultsBlock, purge: Boolean) {
        blocks = if (purge) listOf(block) else listOf(block) + blocks
    }

    fun clear() {
        blocks = emptyList()
    }

    /** The pane's text (CR LF endings, a final empty line) and what each line is. */
    fun render(): Pair<String, List<PaneLine>> {
        val text = StringBuilder()
        val lines = mutableListOf<PaneLine>()
        blocks.forEachIndexed { b, block ->
            text.append(block.header).append("\r\n")
            lines += PaneLine.SearchHeader(b)
            block.files.forEachIndexed { f, file ->
                text.append(file.header).append("\r\n")
                lines += PaneLine.FileHeader(b, f)
                file.hits.forEachIndexed { h, hit ->
                    text.append(hit.text).append("\r\n")
                    lines += PaneLine.Hit(b, f, h)
                }
            }
        }
        lines += PaneLine.End
        return text.toString() to lines
    }

    fun hit(line: PaneLine): SearchResultHit? = (line as? PaneLine.Hit)?.let { blocks[it.block].files[it.file].hits[it.hit] }

    /** Delete in the pane: a hit line, a whole file, or a whole search. */
    fun remove(line: PaneLine) {
        fun <T> List<T>.without(index: Int) = filterIndexed { i, _ -> i != index }
        fun changeFiles(block: Int, change: (List<SearchResultsFile>) -> List<SearchResultsFile>) {
            blocks = blocks.mapIndexed { i, b -> if (i == block) b.copy(files = change(b.files)) else b }
        }
        when (line) {
            is PaneLine.SearchHeader -> blocks = blocks.without(line.block)
            is PaneLine.FileHeader -> changeFiles(line.block) { it.without(line.file) }
            is PaneLine.Hit -> changeFiles(line.block) { files ->
                val file = files[line.file].let { it.copy(hits = it.hits.without(line.hit)) }
                if (file.hits.isEmpty()) files.without(line.file) else files.mapIndexed { i, f -> if (i == line.file) file else f }
            }
            PaneLine.End -> {}
        }
    }

    /**
     * Copy Selected Line(s): the document text of the hit lines in [lines] (a header stands for all its
     * hits), consecutive duplicates dropped, joined with CR LF.
     */
    fun copiedLines(lines: List<PaneLine>): String {
        val out = mutableListOf<String>()
        for (hit in hits(lines)) {
            // The first ": " ends the pane's own prefix.
            val text = hit.text.substringAfter(": ", hit.text)
            if (out.lastOrNull() != text) out += text
        }
        return out.joinToString("\r\n")
    }

    /** Copy / Open Selected Pathname(s): each document once, in pane order, as (path, address). */
    fun documents(lines: List<PaneLine>): List<Pair<String, String?>> = lines.flatMap { line ->
        when (line) {
            is PaneLine.SearchHeader -> blocks[line.block].files.map { it.path to it.address }
            is PaneLine.FileHeader -> listOf(blocks[line.block].files[line.file].let { it.path to it.address })
            is PaneLine.Hit -> listOfNotNull(hit(line)?.let { it.path to it.address })
            PaneLine.End -> emptyList()
        }
    }.distinct()

    private fun hits(lines: List<PaneLine>): List<SearchResultHit> {
        val covered = LinkedHashSet<PaneLine.Hit>()
        fun all(b: Int, f: Int) = blocks[b].files[f].hits.indices.forEach { covered += PaneLine.Hit(b, f, it) }
        for (line in lines) {
            when (line) {
                is PaneLine.SearchHeader -> blocks[line.block].files.indices.forEach { all(line.block, it) }
                is PaneLine.FileHeader -> all(line.block, line.file)
                is PaneLine.Hit -> covered += line
                PaneLine.End -> {}
            }
        }
        return covered.map { blocks[it.block].files[it.file].hits[it.hit] }
    }
}
