package app.inkpad.panels

import app.inkpad.core.SafeXml
import app.inkpad.core.SafeXmlException
import app.inkpad.core.attribute
import app.inkpad.core.children
import app.inkpad.core.upstreamElements
import java.io.IOException
import java.text.Collator
import org.w3c.dom.Element
import org.xml.sax.SAXException

/**
 * One parser from upstream's functionList/ XML files: a Unit parser (functions), a Zone parser
 * (class ranges) or a Mix of both.
 */
class FunctionParserDefinition(
    val id: String,
    val commentExpr: String?,
    val function: Function?,
    val classRange: ClassRange?,
) {
    class Function(val mainExpr: String, val nameExprs: List<String>, val classNameExprs: List<String>)

    class ClassRange(
        val mainExpr: String,
        val openSymbol: String?,
        val closeSymbol: String?,
        val classNameExprs: List<String>,
        val function: Function,
    )

    companion object {
        /** The XML's file for a langs.model.xml language (embedded JS uses JavaScript's). */
        fun fileName(language: String): String = "functionList/${if (language == "javascript") "javascript.js" else language}.xml"

        /** Parses a functionList XML; only its first parser, as upstream. Null for one that can't be used. */
        fun parse(data: ByteArray): FunctionParserDefinition? {
            val document = try {
                SafeXml.parse(keepingAttributeNewlines(data))
            } catch (_: SafeXmlException) {
                return null
            } catch (_: SAXException) {
                return null
            } catch (_: IOException) {
                return null
            }
            val parser = document.upstreamElements("functionList", "parser").firstOrNull() ?: return null
            val id = parser.attribute("id") ?: return null
            fun Element.text(name: String) = attribute(name)?.ifEmpty { null }
            fun Element.expressions(container: String, item: String) =
                children(container).firstOrNull()?.children(item)?.mapNotNull { it.text("expr") }.orEmpty()

            val function = parser.children("function").firstOrNull()?.let { element ->
                element.text("mainExpr")?.let {
                    Function(it, element.expressions("functionName", "nameExpr"), element.expressions("className", "nameExpr"))
                }
            }
            val classRange = parser.children("classRange").firstOrNull()?.let { element ->
                val main = element.text("mainExpr") ?: return@let null
                val inner = element.children("function").firstOrNull() ?: return@let null
                val innerMain = inner.text("mainExpr") ?: return@let null
                ClassRange(
                    main, element.text("openSymbole"), element.text("closeSymbole"), element.expressions("className", "nameExpr"),
                    Function(innerMain, inner.expressions("functionName", "funcNameExpr"), emptyList()),
                )
            }
            if (function == null && classRange == null) return null
            return FunctionParserDefinition(id, parser.text("commentExpr"), function, classRange)
        }

        private val attributeValue = Regex("=\\s*(\"[^\"]*\"|'[^']*')")

        /**
         * XML turns line breaks inside attribute values into spaces, which would end a `(?x)` regex's
         * `#` comment nowhere and swallow the rest of the expression (pugi, upstream's parser, keeps
         * them). Writing them as character references keeps them through the XML parser.
         */
        fun keepingAttributeNewlines(data: ByteArray): ByteArray =
            attributeValue.replace(String(data, Charsets.UTF_8)) { match ->
                match.value.replace("\r", "&#13;").replace("\n", "&#10;")
            }.toByteArray()
    }
}

data class FunctionEntry(
    val name: String,
    /** The class it belongs to ("" for none). */
    val className: String,
    /** Where the name starts (-1 when only the class name was found). */
    val position: Int,
)

/** The bytes from [start] up to [end]. */
data class Span(val start: Int, val end: Int) {
    val isEmpty: Boolean get() = start >= end
}

/** The engine gave a search up: this text and this expression would hold the main thread for minutes. */
class SearchGaveUpException : Exception()

/** The document as the parser sees it: regex searches as Scintilla does them, and text to read. */
interface SearchText {
    val length: Int

    /** The first match in [from, to), or null. Throws [SearchGaveUpException] when that took too long. */
    fun search(pattern: String, from: Int, to: Int): Span?
    fun text(from: Int, to: Int): String
}

/**
 * upstream's FunctionParser algorithms on a document, quirks included (matching ignores case; a
 * match ending exactly at its range's end is dropped; inverted comment zones lose a character at
 * each edge; class bodies are brace-matched to the end of the document).
 *
 * [pause] is called after every search, so that a long parse can let the screen and the typing go
 * on in between; it ends the parse by throwing when the text has changed.
 */
class FunctionListParser(
    private val document: SearchText,
    private val definition: FunctionParserDefinition,
    private val pause: suspend () -> Unit = {},
) {
    private val length = document.length
    private val entries = mutableListOf<FunctionEntry>()

    /** The engine gave a search up, so [parse] read only the first part of the document. */
    var gaveUp = false
        private set

    private suspend fun search(pattern: String, from: Int, to: Int): Span? {
        if (from >= to) return null
        val found = document.search(pattern, from, to)
        pause()
        return found
    }

    private fun text(span: Span): String = document.text(span.start, minOf(span.end, span.start + NAME_BYTES))

    /** parseSubLevel: each expression searched inside the previous match; the last match wins. */
    private suspend fun subLevel(span: Span, expressions: List<String>): Pair<String, Int> {
        var current = span
        for (expression in expressions) current = search(expression, current.start, current.end) ?: return "" to -1
        return text(current) to current.start
    }

    private suspend fun zones(expression: String?, begin: Int, end: Int): List<Span> {
        if (expression == null) return emptyList()
        val result = mutableListOf<Span>()
        var from = begin
        while (true) {
            val found = search(expression, from, end) ?: return result
            result += found
            from = found.end
            if (found.isEmpty) from++
        }
    }

    /** getInvertZones, with upstream's one-character trims. */
    private fun invert(zones: List<Span>, begin: Int, end: Int): List<Span> {
        if (zones.isEmpty()) return listOf(Span(begin, end))
        val result = mutableListOf<Span>()
        val first = zones.first().start
        if (begin < first && begin < first - 1) result += Span(begin, first - 1)
        for (i in 0 until zones.size - 1) {
            val from = zones[i].end + 1
            val to = zones[i + 1].start - 1
            if (from < to) result += Span(from, to)
        }
        val tail = zones.last().end + 1
        if (tail < end) result += Span(tail, end)
        return result
    }

    /** The comments are in order and apart, so the one that could hold [position] is found by halving. */
    private fun isInComment(position: Int, comments: List<Span>): Boolean {
        if (position < 0) return false
        var low = 0
        var high = comments.size
        while (low < high) {
            val middle = (low + high) / 2
            if (comments[middle].end <= position) low = middle + 1 else high = middle
        }
        return low < comments.size && comments[low].start <= position
    }

    /** funcParse over [begin, end), into [entries]. */
    private suspend fun functions(
        function: FunctionParserDefinition.Function, begin: Int, end: Int, className: String, comments: List<Span>?,
    ) {
        var from = begin
        while (true) {
            val match = search(function.mainExpr, from, end) ?: break
            if (match.end >= end) break   // ending exactly at the range end: dropped, as upstream
            val next = maxOf(match.end, from + 1)
            if (function.nameExprs.isEmpty() && function.classNameExprs.isEmpty()) {
                entries += FunctionEntry(text(match), className, match.start)
            } else {
                val (name, position) = subLevel(match, function.nameExprs)
                var owner = className
                var ownerPosition = -1
                if (className.isEmpty() && function.classNameExprs.isNotEmpty()) {
                    val found = subLevel(match, function.classNameExprs)
                    owner = found.first
                    ownerPosition = found.second
                }
                val found = position != -1 || ownerPosition != -1
                val commented = comments != null && (isInComment(position, comments) || isInComment(ownerPosition, comments))
                if (found && !commented) entries += FunctionEntry(name, owner, position)
            }
            from = next
        }
    }

    /** getBodyClosePos: open / close symbols counted (outside comments) to the end of the document. */
    private suspend fun bodyEnd(from: Int, range: FunctionParserDefinition.ClassRange, comments: List<Span>): Int {
        val open = range.openSymbol ?: return from
        val close = range.closeSymbol ?: return from
        val either = "($open|$close)"
        var count = 1
        var position = from
        var last = from
        while (count > 0) {
            val hit = search(either, position, length) ?: break
            position = maxOf(hit.end, hit.start + 1)
            if (isInComment(hit.start, comments)) continue
            count += if (search(open, hit.start, hit.end) != null) 1 else -1
            last = hit.end
        }
        return if (count == 0) last else from
    }

    /** classParse over [begin, end); [scanned] collects the class ranges. */
    private suspend fun classes(
        range: FunctionParserDefinition.ClassRange, begin: Int, end: Int, comments: List<Span>, scanned: MutableList<Span>,
    ) {
        var from = begin
        while (true) {
            val header = search(range.mainExpr, from, end) ?: break
            val className = subLevel(header, range.classNameExprs).first
            val rangeEnd = if (range.openSymbol != null && range.closeSymbol != null) bodyEnd(header.end, range, comments) else header.end
            if (rangeEnd > end) break
            scanned += Span(header.start, rangeEnd)
            if (rangeEnd == end) break
            if (!isInComment(header.start, comments)) {
                functions(range.function, header.start, rangeEnd, className, comments)
            }
            from = maxOf(rangeEnd, from + 1)
        }
    }

    /** The document's functions, upstream's order: class methods first, then top-level functions. Those found so far when a search gave up. */
    suspend fun parse(): List<FunctionEntry> {
        try {
            read()
        } catch (_: SearchGaveUpException) {
            gaveUp = true
        }
        return entries
    }

    private suspend fun read() {
        val comments = zones(definition.commentExpr, 0, length)
        val classRange = definition.classRange
        val function = definition.function
        if (classRange != null) {
            val scanned = mutableListOf<Span>()
            classes(classRange, 0, length, comments, scanned)
            if (function != null) {   // Mix: functions outside the classes
                for (gap in invert(scanned, 0, length)) functions(function, gap.start, gap.end, "", comments)
            }
        } else if (function != null) {
            for (gap in invert(comments, 0, length)) functions(function, gap.start, gap.end, "", null)
        }
    }

    private companion object {
        /** upstream reads a name into a buffer of 1024. */
        const val NAME_BYTES = 1023
    }
}

/** The Function List tree: root (the file name), class nodes, function leaves. */
data class FunctionTree(
    val root: String,
    /** Root level, in insertion order: a class node or a function leaf. */
    val items: List<Item>,
) {
    sealed interface Item

    data class Node(val name: String, val position: Int, val leaves: List<FunctionEntry>) : Item

    data class Leaf(val entry: FunctionEntry) : Item

    /** Every function, in the order shown. */
    val leaves: List<FunctionEntry>
        get() = items.flatMap { item ->
            when (item) {
                is Leaf -> listOf(item.entry)
                is Node -> item.leaves
            }
        }

    /** Sort on: alphabetical ignoring case (nodes and leaves mixed); off: by position. */
    fun sorted(alphabetically: Boolean): FunctionTree {
        val collator = Collator.getInstance().apply { strength = Collator.SECONDARY }
        val byName = Comparator<String> { a, b -> collator.compare(a, b) }
        fun name(item: Item) = when (item) {
            is Leaf -> item.entry.name
            is Node -> item.name
        }
        fun position(item: Item) = when (item) {
            is Leaf -> item.entry.position
            is Node -> item.leaves.firstOrNull()?.position ?: item.position
        }
        val inner = items.map { item ->
            if (item !is Node) return@map item
            val leaves = if (alphabetically) item.leaves.sortedWith(compareBy(byName) { it.name }) else item.leaves.sortedBy { it.position }
            item.copy(leaves = leaves)
        }
        val outer = if (alphabetically) inner.sortedWith(compareBy(byName, ::name)) else inner.sortedBy(::position)
        return copy(items = outer)
    }

    /** The search box: every function containing the text (ignoring case), flat under the root. */
    fun filtered(text: String): FunctionTree = copy(items = leaves.filter { it.name.contains(text, ignoreCase = true) }.map(::Leaf))

    companion object {
        /** addEntry: a function with a class goes under that class's node (made on first use). */
        fun from(root: String, entries: List<FunctionEntry>): FunctionTree {
            val classes = entries.filter { it.className.isNotEmpty() }.groupBy { it.className }
            val added = HashSet<String>()
            val items = entries.mapNotNull { entry ->
                if (entry.className.isEmpty()) return@mapNotNull Leaf(entry)
                if (!added.add(entry.className)) return@mapNotNull null
                val leaves = classes.getValue(entry.className)
                Node(entry.className, leaves.first().position, leaves)
            }
            return FunctionTree(root, items)
        }
    }
}
