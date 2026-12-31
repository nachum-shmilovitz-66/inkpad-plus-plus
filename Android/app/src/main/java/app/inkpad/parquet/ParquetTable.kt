package app.inkpad.parquet

import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** #23: a Parquet file as the text the editor shows: what the file is, its columns, its first rows; a port of ParquetTable.swift. */
object ParquetTable {
    /**
     * Null when the file isn't Parquet; throws a ParquetException when it is, but can't be shown. [step] is called before every
     * read and while rows are put together, from several threads at once; what it throws ends the work and comes out as it is.
     */
    fun text(source: ParquetSource, name: String, limits: ParquetLimits = ParquetLimits(), step: () -> Unit = {}): String? {
        val stepping = SteppingSource(source, step)
        if (!ParquetMetadata.isParquet(stepping)) return null
        try {
            return table(stepping, name, limits, step)
        } catch (e: ParquetException) {
            // A text that happens to begin and end with Parquet's mark is still a text.
            if (source.size <= 1 shl 20) {
                val bytes = stepping.read(0, source.size.toInt())
                if (ParquetFormat.isText(bytes, 0, bytes.size)) return null
            }
            throw e
        }
    }

    private fun table(source: ParquetSource, name: String, limits: ParquetLimits, step: () -> Unit): String {
        val file = ParquetMetadata(source, limits.rows)
        // Whole fields, as many as the limit allows; at least one.
        val fields = file.fields.take(1) + file.fields.drop(1).takeWhile { it.endLeaf <= limits.columns }
        val leafCount = fields.lastOrNull()?.endLeaf ?: 0
        val available = minOf(file.rows, file.rowGroups.sumOf { it.rows })
        val wanted = minOf(available, limits.rows.toLong(), maxOf(limits.cells / maxOf(leafCount, 1), 100).toLong()).toInt()

        val columns = read(file, source, file.leaves.subList(0, leafCount), wanted, limits, step)
        // A column with very many values per row may have fewer rows: then all of them show as many.
        var rows = columns.minOfOrNull { it.getOrNull()?.rows ?: wanted } ?: wanted

        val problems = arrayOfNulls<String>(fields.size)
        val cells = fields.mapIndexed { i, field ->
            try {
                // A field's columns aren't needed any more when its cells are there.
                val own = List(field.leafCount) { leaf -> columns[field.firstLeaf + leaf].also { columns[field.firstLeaf + leaf] = NONE }.getOrThrow() }
                ParquetCells(field, limits.cell, step).cells(own, rows)
            } catch (e: ParquetException) {
                problems[i] = e.reason
                emptyList()
            }
        }

        val titles = fields.map { ParquetFormat.clean(it.name, limits.cell) }
        val widths = IntArray(fields.size) { i -> cells[i].fold(maxOf(width(titles[i]), 1)) { most, cell -> maxOf(most, width(cell)) } }
        // Padding can make a small file's text very long.
        val line = widths.fold(1) { sum, width -> sum + width + 2 }
        rows = minOf(rows, maxOf(limits.text / line, 1))

        val out = StringBuilder(4096 + rows * line)
        out.summary(file, name, rows, fields.size, limits.cell)
        out.columnList(fields, titles, problems, limits.cell)
        if (fields.isNotEmpty()) {
            val right = BooleanArray(fields.size) { ParquetFormat.isNumber(fields[it]) }
            out.append('\n')
            out.row(titles, widths, right)
            out.append(widths.joinToString("  ") { "-".repeat(it) }).append('\n')
            for (row in 0 until rows) {
                if (row % 64 == 0) step()
                out.row(cells.map { it.getOrNull(row) ?: "?" }, widths, right)
            }
        }
        return out.toString()
    }

    private val NONE = Result.failure<ParquetColumn>(ParquetException.Damaged("its values"))

    /** Reads the columns on a few processor cores. A column that can't be read fails alone; any other failure ends all of it. */
    private fun read(
        file: ParquetMetadata, source: ParquetSource, leaves: List<ParquetNode>, rows: Int, limits: ParquetLimits, step: () -> Unit,
    ): Array<Result<ParquetColumn>> {
        val deadline = System.nanoTime() + (limits.seconds * 1e9).toLong()
        val results = Array(leaves.size) { NONE }
        val next = AtomicInteger()
        val failure = AtomicReference<Throwable>()
        val stopping = SteppingSource(source) { failure.get()?.let { throw it } }

        fun work() {
            try {
                while (failure.get() == null) {
                    val i = next.getAndIncrement()
                    if (i >= leaves.size) return
                    results[i] = try {
                        val column = ParquetColumnReader(stopping, file, leaves[i], limits, deadline).read(rows)
                        if (column.rows == 0 && rows > 0) throw ParquetException.TooLarge("its first row is")
                        Result.success(column)
                    } catch (e: ParquetException) {
                        Result.failure(e)
                    }
                }
            } catch (e: Throwable) {  // also what step throws, and too little memory
                failure.compareAndSet(null, e)
            }
        }

        val helpers = minOf(4, leaves.size) - 1
        if (helpers > 0) {
            val pool = Executors.newFixedThreadPool(helpers)
            try {
                repeat(helpers) { pool.execute(::work) }
                work()
                pool.shutdown()
                pool.awaitTermination(Long.MAX_VALUE, TimeUnit.NANOSECONDS)
            } catch (e: Throwable) {
                failure.compareAndSet(null, e)
            } finally {
                pool.shutdown()
            }
        } else {
            work()
        }
        failure.get()?.let { throw it }
        return results
    }

    // MARK: - Text

    private fun StringBuilder.summary(file: ParquetMetadata, name: String, shownRows: Int, shownFields: Int, limit: Int) {
        val codecs = listOf("none", "Snappy", "gzip", "LZO", "Brotli", "LZ4", "Zstandard", "LZ4")
        val used = file.rowGroups.flatMapTo(sortedSetOf<Long>()) { group -> group.chunks.map { it.codec } }
            .joinToString(", ") { if (it in codecs.indices) codecs[it.toInt()] else "unknown" }
        append(ParquetFormat.clean(name, limit)).append(": a Parquet file, shown as text. It can't be edited here.\n\n")
        append("Rows:         ").append(grouped(file.rows))
        if (shownRows < file.rows) append(", the first ").append(grouped(shownRows.toLong())).append(" are shown")
        append("\nColumns:      ").append(grouped(file.fields.size.toLong()))
        if (shownFields < file.fields.size) append(", the first ").append(grouped(shownFields.toLong())).append(" are shown")
        append("\nRow groups:   ").append(grouped(file.rowGroupCount)).append('\n')
        if (used.isNotEmpty()) append("Compression:  ").append(used).append('\n')
        if (file.createdBy.isNotEmpty()) append("Written by:   ").append(ParquetFormat.clean(file.createdBy, limit)).append('\n')
    }

    private fun StringBuilder.columnList(fields: List<ParquetNode>, titles: List<String>, problems: Array<String?>, limit: Int) {
        if (fields.isEmpty()) return
        val width = minOf(titles.fold(6) { most, title -> maxOf(most, width(title)) }, 40)
        append('\n').append("Column".padEnd(width)).append("  Type\n").append("-".repeat(width)).append("  ----\n")
        for ((i, field) in fields.withIndex()) {
            append(titles[i])
            spaces(width - width(titles[i]))
            append("  ").append(ParquetFormat.clean(typeName(field), limit))
            problems[i]?.let { append("  (can't be shown: ").append(it).append(')') }
            append('\n')
        }
    }

    internal fun typeName(node: ParquetNode): String = StringBuilder().apply { type(node) }.toString()

    private fun StringBuilder.type(node: ParquetNode) {
        if (node.repetition == ParquetNode.Repetition.REPEATED) {
            append("list<")
            content(node)
            append('>')
        } else {
            content(node)
        }
    }

    private fun StringBuilder.types(nodes: List<ParquetNode>, isNamed: Boolean) {
        for ((i, node) in nodes.withIndex()) {
            if (i > 0) append(", ")
            if (isNamed) append(node.name).append(": ")
            type(node)
        }
        append('>')
    }

    private fun StringBuilder.content(node: ParquetNode) {
        node.listElement?.let { element ->
            append("list<")
            if (element.isWrapped) type(element.node) else content(element.node)
            append('>')
            return
        }
        node.mapEntry?.let { entry ->
            append("map<")
            return types(entry.children, isNamed = false)
        }
        when (val logical = node.logical) {
            ParquetLogicalType.Simple.VARIANT -> append("variant")
            else if node.physical == null -> {
                append("struct<")
                types(node.children, isNamed = true)
            }
            null, ParquetLogicalType.Simple.LIST, ParquetLogicalType.Simple.MAP -> append(
                when (node.physical) {
                    ParquetPhysicalType.BOOLEAN -> "boolean"
                    ParquetPhysicalType.INT32 -> "int32"
                    ParquetPhysicalType.INT64 -> "int64"
                    ParquetPhysicalType.INT96 -> "timestamp"
                    ParquetPhysicalType.FLOAT -> "float"
                    ParquetPhysicalType.DOUBLE -> "double"
                    ParquetPhysicalType.FIXED_BYTE_ARRAY -> "binary(${node.typeLength})"
                    else -> "binary"
                },
            )
            ParquetLogicalType.Simple.EMPTY -> append("always null")
            is ParquetLogicalType.Simple -> append(logical.name.lowercase())
            is ParquetLogicalType.Decimal -> append("decimal(${logical.precision}, ${logical.scale})")
            is ParquetLogicalType.Time -> append("time")
            is ParquetLogicalType.Timestamp -> append(if (logical.utc) "timestamp (UTC)" else "timestamp")
            is ParquetLogicalType.Integer -> append(if (logical.signed) "int" else "uint").append(logical.bits)
        }
    }

    private fun StringBuilder.spaces(count: Int) = repeat(count) { append(' ') }

    private fun StringBuilder.row(cells: List<String>, widths: IntArray, right: BooleanArray) {
        for ((i, cell) in cells.withIndex()) {
            val space = widths[i] - width(cell)
            if (right[i]) spaces(space)
            append(cell)
            if (i < cells.size - 1) spaces(if (right[i]) 2 else space + 2)
        }
        append('\n')
    }

    internal fun grouped(number: Long): String = number.toString().reversed().chunked(3).joinToString(",").reversed()

    /** The columns a text takes in a font of fixed width: East Asian characters and emoji take two, combining marks none. */
    internal fun width(text: String): Int {
        var count = 0
        var i = 0
        while (i < text.length) {
            val c = text.codePointAt(i)
            i += Character.charCount(c)
            count += when (c) {
                in 0 until 0x300 -> 1
                in 0x1100..0x115F, in 0x2E80..0x303E, in 0x3041..0xA4CF, in 0xAC00..0xD7A3, in 0xF900..0xFAFF, in 0xFE30..0xFE6F,
                in 0xFF00..0xFF60, in 0xFFE0..0xFFE6, in 0x1F300..0x1F64F, in 0x1F900..0x1F9FF, in 0x20000..0x3FFFD -> 2
                else -> when (Character.getType(c).toByte()) {
                    Character.NON_SPACING_MARK, Character.ENCLOSING_MARK, Character.FORMAT -> 0
                    else -> 1
                }
            }
        }
        return count
    }
}

internal class ParquetListElement(val node: ParquetNode, val isWrapped: Boolean)

/**
 * What a list holds. Lists are written in several ways: normally list > (repeated) list > element, where the middle group only
 * wraps the element; older files repeat the element itself.
 */
internal val ParquetNode.listElement: ParquetListElement?
    get() {
        val middle = children.singleOrNull()
        if (logical != ParquetLogicalType.Simple.LIST || middle == null || middle.repetition != ParquetNode.Repetition.REPEATED) return null
        val isWrapped = middle.children.size == 1 && middle.name != "array" && middle.name != name + "_tuple"
        return if (isWrapped) ParquetListElement(middle.children[0], true) else ParquetListElement(middle, false)
    }

/** The repeated key and value of a map. */
internal val ParquetNode.mapEntry: ParquetNode?
    get() {
        val entry = children.singleOrNull()
        if (logical != ParquetLogicalType.Simple.MAP || entry == null || entry.repetition != ParquetNode.Repetition.REPEATED) return null
        return if (entry.children.size in 1..2) entry else null
    }

/** Puts the values of one field's columns together again, row by row. */
internal class ParquetCells(private val field: ParquetNode, private val limit: Int, private val step: () -> Unit) {
    fun cells(columns: List<ParquetColumn>, rows: Int): List<String> {
        if (field.physical != null && field.repetition != ParquetNode.Repetition.REPEATED) {
            val column = columns.first()
            if (column.definitions.size == 0) {
                if (column.values.size < rows) throw wrong()
                return List(rows) { column.values[it] }
            }
            var next = 0
            return List(minOf(rows, column.definitions.size)) {
                when {
                    column.definitions[it] != field.definition -> "null"
                    next >= column.values.size -> throw wrong()
                    else -> column.values[next++]
                }
            }
        }
        val assembly = Assembly(field, columns)
        return List(rows) {
            step()
            assembly.row(it)
        }
    }

    private fun wrong() = ParquetException.Damaged("the levels of the column")

    /** For each column inside a node a run of its entries: the first and the end. [base]: the number of the first of them. */
    private class Entries(val base: Int, val from: IntArray, val to: IntArray) {
        fun from(column: Int) = from[column - base]
        fun to(column: Int) = to[column - base]
    }

    /**
     * A field with columns inside it. For each column, a row is a run of entries; the levels say where lists begin and what is null
     * (Google's Dremel paper).
     */
    private inner class Assembly(private val field: ParquetNode, private val columns: List<ParquetColumn>) {
        /** Per column: where each row starts, and which value an entry has. */
        private val starts = ArrayList<IntArray>()
        private val valueIndex = ArrayList<IntArray>()
        private val text = StringBuilder()
        private var length = 0

        init {
            fun leaves(node: ParquetNode): List<ParquetNode> = if (node.physical != null) listOf(node) else node.children.flatMap { leaves(it) }
            for ((leaf, column) in leaves(field).zip(columns)) {
                val definitions = column.definitions
                val repetitions = column.repetitions
                val count = if (definitions.size == 0) column.values.size else definitions.size
                if (repetitions.size != 0 && repetitions.size != count) throw wrong()
                val rows = IntArray((if (repetitions.size == 0) count else repetitions.count(0)) + 1)
                var row = 0
                for (entry in 0 until count) if (repetitions.size == 0 || repetitions[entry] == 0) rows[row++] = entry
                rows[row] = count
                starts += rows
                var next = 0
                valueIndex += IntArray(count) {
                    when {
                        definitions.size != 0 && definitions[it] != leaf.definition -> -1
                        next >= column.values.size -> throw wrong()
                        else -> next++
                    }
                }
            }
        }

        fun row(row: Int): String {
            text.setLength(0)
            length = 0
            if (starts.any { row + 1 >= it.size }) throw wrong()
            node(field, Entries(field.firstLeaf, IntArray(starts.size) { starts[it][row] }, IntArray(starts.size) { starts[it][row + 1] }))
            return ParquetValues.cut(text, length, limit)
        }

        /** The cell can't show more: the rest of the row is left out. */
        private val isFull get() = length > limit

        private fun add(part: String) {
            text.append(part)
            length += part.codePointCount(0, part.length)
        }

        /** The first entry of the first column inside [node]. */
        private fun entry(node: ParquetNode, entries: Entries): Int {
            val entry = entries.from(node.firstLeaf)
            if (entry >= entries.to(node.firstLeaf)) throw wrong()
            return entry
        }

        private fun level(node: ParquetNode, entries: Entries): Int {
            val entry = entry(node, entries)
            val definitions = columns[node.firstLeaf - field.firstLeaf].definitions
            return if (definitions.size == 0) node.definition else definitions[entry]
        }

        /** The text a column has here, or null. */
        private fun value(node: ParquetNode, entries: Entries): String? {
            val column = node.firstLeaf - field.firstLeaf
            val index = valueIndex[column][entry(node, entries)]
            return if (index < 0) null else columns[column].values[index]
        }

        private fun node(node: ParquetNode, entries: Entries) {
            if (isFull) return
            when (node.repetition) {
                ParquetNode.Repetition.REQUIRED -> content(node, entries)
                ParquetNode.Repetition.OPTIONAL -> if (level(node, entries) < node.definition) add("null") else content(node, entries)
                ParquetNode.Repetition.REPEATED -> elements(node, entries, "[", "]") { content(node, it) }
            }
        }

        private fun content(node: ParquetNode, entries: Entries) {
            if (isFull) return
            if (node.physical != null) {
                val value = value(node, entries)
                return add(if (value != null && node.isRaw) digits(value) else value ?: "null")
            }
            val metadata = if (node.logical == ParquetLogicalType.Simple.VARIANT) node.raw("metadata") else null
            val element = node.listElement
            val entry = node.mapEntry
            when {
                metadata != null -> if (!variant(node, entries, raw(metadata, entries)?.let(ParquetValues.Names::of))) add("null")
                element != null -> elements(node.children[0], entries, "[", "]") {
                    if (element.isWrapped) node(element.node, it) else content(element.node, it)
                }
                entry != null -> elements(entry, entries, "{", "}") {
                    for ((i, child) in entry.children.withIndex()) {
                        if (i > 0) add(": ")
                        node(child, it)
                    }
                }
                else -> {
                    add("{")
                    for ((i, child) in node.children.withIndex()) {
                        if (isFull) break
                        add((if (i > 0) ", " else "") + ParquetFormat.clean(child.name, limit) + ": ")
                        node(child, entries)
                    }
                    add("}")
                }
            }
        }

        /** As much of a variant's bytes as a cell can show, for a group that lacks the rest of a variant. */
        private fun digits(value: String): String {
            val bytes = value.take(limit).toByteArray(Charsets.ISO_8859_1)
            return ParquetFormat.digits(bytes, 0, bytes.size)
        }

        private fun ParquetNode.raw(name: String) = children.firstOrNull { it.name == name && it.isRaw }

        /** The bytes of a column of a variant; null when it has none here. */
        private fun raw(node: ParquetNode, entries: Entries): ByteArray? = value(node, entries)?.toByteArray(Charsets.ISO_8859_1)

        /**
         * A variant, or a part of one. Its value is in `value`, or "shredded": in a column of its own type (`typed_value`), where an
         * object has a column for each of some fields, and keeps the others in `value`. False when there is none.
         */
        private fun variant(node: ParquetNode, entries: Entries, names: ParquetValues.Names?): Boolean {
            val rest = node.raw("value")?.let { raw(it, entries) }
            val typed = node.children.firstOrNull { it.name == "typed_value" }
            if (typed == null || level(typed, entries) < typed.definition) {
                if (rest == null) return false
                // An empty one was longer than ParquetFormat.MAXIMUM_RAW.
                add(if (rest.isEmpty()) "…" else names?.let { ParquetValues.variant(rest, it, limit) } ?: ParquetFormat.hex(rest, 0, rest.size, limit))
                return true
            }
            val element = typed.listElement
            if (element != null && element.isWrapped) {
                elements(typed.children[0], entries, "[", "]") { if (!variant(element.node, it, names)) add("null") }
            } else if (typed.physical == null) {
                add("{")
                var isFirst = true
                for (child in typed.children) {
                    if (isFull) break
                    val end = text.length
                    val count = length
                    add((if (isFirst) "" else ", ") + ParquetFormat.quoted(ParquetFormat.clean(child.name, limit)) + ": ")
                    if (variant(child, entries, names)) {
                        isFirst = false
                    } else {
                        text.setLength(end)
                        length = count
                    }
                }
                val others = if (rest != null && names != null) ParquetValues.variantFields(rest, names, limit) else null
                if (!others.isNullOrEmpty()) add((if (isFirst) "" else ", ") + others)
                add("}")
            } else {
                content(typed, entries)
            }
            return true
        }

        private inline fun elements(node: ParquetNode, entries: Entries, open: String, close: String, body: (Entries) -> Unit) {
            add(open)
            if (level(node, entries) >= node.definition) {
                // What is left, and the element in front of it.
                val from = IntArray(node.leafCount) { entries.from(node.firstLeaf + it) }
                val to = IntArray(node.leafCount) { entries.to(node.firstLeaf + it) }
                val element = Entries(node.firstLeaf, IntArray(node.leafCount), IntArray(node.leafCount))
                var isFirst = true
                while (!isFull) {
                    // An element ends where an entry repeats at this list's level (or a level further out).
                    var ended = 0
                    for (i in from.indices) {
                        if (from[i] >= to[i]) throw wrong()
                        val repetitions = columns[node.firstLeaf - field.firstLeaf + i].repetitions
                        var end = from[i] + 1
                        while (end < to[i] && repetitions[end] > node.repeating) end++
                        element.from[i] = from[i]
                        element.to[i] = end
                        from[i] = end
                        if (end == to[i]) ended++
                    }
                    if (!isFirst) add(", ")
                    isFirst = false
                    body(element)
                    if (ended == from.size) break
                    if (ended > 0) throw wrong()
                }
            }
            add(close)
        }
    }
}
