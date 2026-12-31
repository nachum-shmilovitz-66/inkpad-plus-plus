package app.inkpad.parquet

/** What reading a file may cost. The defaults suit a view of the first rows on a phone. */
data class ParquetLimits(
    /** Rows shown, and values read of one column (a row of a list column holds many). */
    val rows: Int = 10_000,
    val entries: Int = 1_000_000,
    /** Columns shown, and cells in all. */
    val columns: Int = 1_000,
    val cells: Int = 500_000,
    /** One page of a column, unpacked. */
    val page: Int = 64 shl 20,
    val dictionary: Int = 4_000_000,
    /** Bytes kept of the variants of one column. */
    val raw: Int = 16 shl 20,
    /** Characters of one value, and of the whole text. */
    val cell: Int = 200,
    val text: Int = 32 shl 20,
    val seconds: Double = 15.0,
)

/** Definition or repetition levels; none is above 60. */
internal class ParquetLevels {
    private var levels = ByteArray(0)
    var size = 0
        private set

    operator fun get(index: Int) = levels[index].toInt()

    fun add(more: ByteArray) {
        if (size + more.size > levels.size) levels = levels.copyOf(maxOf(size + more.size, size * 2))
        more.copyInto(levels, size)
        size += more.size
    }

    fun count(level: Int, from: Int = 0): Int = (from until size).count { levels[it].toInt() == level }
}

/**
 * Texts of values. Numbers are kept as their bits, and become texts when they are asked for: a list column has up to a million
 * of them, of which its cells show a few, and as many small strings are more than a phone has room for.
 */
internal class ParquetTexts(leaf: ParquetNode, private val format: ParquetFormat) {
    private var isNumeric = leaf.isNumeric
    private var numbers = LongArray(0)
    private val texts = ArrayList<String>()
    var size = 0
        private set

    operator fun get(index: Int): String = if (isNumeric) format.number(numbers[index]) else texts[index]

    fun add(number: Long) {
        if (!isNumeric) return add(format.number(number))
        if (size == numbers.size) numbers = numbers.copyOf(maxOf(256, size * 2))
        numbers[size++] = number
    }

    fun add(text: String) {
        // A wrong page can give a numeric column values of any length: from there on all are texts.
        if (isNumeric) {
            for (i in 0 until size) texts += format.number(numbers[i])
            numbers = LongArray(0)
            isNumeric = false
        }
        texts += text
        size++
    }

    fun add(plain: ParquetPlain, index: Int) = if (isNumeric) add(plain.number(index)) else add(plain[index])
}

/** Values in the plain encoding, in a page or as a dictionary. Of a dictionary often a few are used, each many times: [isKept]. */
internal class ParquetPlain(val size: Int, isKept: Boolean, val number: (Int) -> Long, private val text: (Int) -> String) {
    private val texts = if (isKept) arrayOfNulls<String>(size) else null

    operator fun get(index: Int): String = texts?.get(index) ?: text(index).also { texts?.set(index, it) }
}

/** The first values of one column, as text, with the levels that say to which row each belongs; a port of ParquetColumn.swift. */
internal class ParquetColumn(leaf: ParquetNode, format: ParquetFormat) {
    /** Empty when every entry has a value, or when nothing repeats. */
    val definitions = ParquetLevels()
    val repetitions = ParquetLevels()

    /** Only the values that exist: an entry below the leaf's own definition level has none. */
    val values = ParquetTexts(leaf, format)

    /** Rows complete in this column. */
    var rows = 0
}

/** Reads one column of a file, page by page, until there are enough rows. [deadline]: in System.nanoTime(). */
internal class ParquetColumnReader(
    private val source: ParquetSource,
    private val metadata: ParquetMetadata,
    private val leaf: ParquetNode,
    private val limits: ParquetLimits,
    private val deadline: Long,
) {
    private class Page {
        var type = 0L
        var size = 0L
        var packedSize = 0L
        var values = 0L
        var encoding = 0L
        var definitionEncoding = 3L
        var repetitionEncoding = 3L
        var definitionBytes = 0L
        var repetitionBytes = 0L
        var isPacked = true
        var headerSize = 0
    }

    private val format = ParquetFormat(leaf, limits.cell)

    /** The first [rows] rows; fewer only when the values of so many are more than the limit of entries. */
    fun read(rows: Int): ParquetColumn {
        val column = ParquetColumn(leaf, format)
        var starts = 0
        var entries = 0
        var raw = 0L
        groups@ for (group in metadata.rowGroups) {
            val chunk = group.chunks[leaf.firstLeaf]
            if (chunk.isEncrypted) throw ParquetException.Encrypted()
            if (chunk.isElsewhere) throw ParquetException.Unsupported("a column kept in another file")
            if (chunk.start < 4 || chunk.size < 0 || chunk.start > source.size || chunk.size > source.size - chunk.start) {
                throw ParquetException.Damaged("the place of the column")
            }
            var position = chunk.start
            var seen = 0L
            val end = chunk.start + chunk.size
            var dictionary: ParquetPlain? = null
            while (seen < chunk.values && position < end) {
                if (System.nanoTime() - deadline >= 0) throw ParquetException.Slow()
                val page = header(position, end)
                position += page.headerSize
                if (page.packedSize > end - position) throw ParquetException.Damaged("a page longer than its column")
                when (page.type) {
                    2L -> {
                        if (dictionary != null || seen > 0) throw ParquetException.Damaged("a second dictionary")
                        if (page.values > limits.dictionary || page.packedSize > limits.page) {
                            throw ParquetException.TooLarge("the dictionary of the column is")
                        }
                        val bytes = unpack(source.read(position, page.packedSize.toInt()), page.size, chunk.codec)
                        dictionary = ParquetDecoder(bytes, 0, leaf, format).plain(page.values.toInt(), isKept = true)
                    }
                    0L, 3L -> {
                        // One entry is one row, unless the column repeats: then a row ends where the next starts.
                        val wanted = minOf(page.values, (if (leaf.repeating == 0) rows - starts else limits.entries - entries).toLong()).toInt()
                        val before = column.values.size
                        page(page, position, chunk.codec, wanted, dictionary, column)
                        if (leaf.isRaw) {
                            for (i in before until column.values.size) raw += column.values[i].length
                            if (raw > limits.raw) throw ParquetException.TooLarge("its values are")
                        }
                        entries += wanted
                        starts += if (leaf.repeating == 0) wanted else column.repetitions.count(0, from = entries - wanted)
                        seen += page.values
                        if (leaf.repeating > 0 && column.repetitions.size > 0 && column.repetitions[0] != 0) {
                            throw ParquetException.Damaged("the levels of the column")
                        }
                        val isEnough = if (leaf.repeating == 0) starts >= rows else starts > rows || entries >= limits.entries
                        if (isEnough) break@groups
                    }
                    // An index page, or something newer.
                }
                position += page.packedSize
            }
            if (seen < chunk.values) throw ParquetException.Damaged("the column ends early")
        }
        // The last row of a column that was cut at the limit is incomplete.
        val isCut = leaf.repeating > 0 && entries >= limits.entries
        column.rows = minOf(rows, if (isCut) maxOf(starts - 1, 0) else starts)
        return column
    }

    private fun header(position: Long, end: Long): Page {
        // Statistics inside a header can be long; most headers take a few dozen bytes.
        for (window in intArrayOf(512, 64 shl 10, 16 shl 20)) {
            val count = minOf(window.toLong(), end - position).toInt()
            val reader = ThriftReader(source.read(position, count))
            try {
                return page(reader).also { it.headerSize = reader.position }
            } catch (e: ParquetException.RanOut) {
                if (count >= end - position) throw e
            }
        }
        throw ParquetException.Damaged("a page")
    }

    private fun page(r: ThriftReader): Page {
        val page = Page()
        r.fields { field, type ->
            when {
                field == 1 -> page.type = r.int(type)
                field == 2 -> page.size = r.int(type)
                field == 3 -> page.packedSize = r.int(type)
                field == 5 && type == 12 -> r.fields { inner, kind ->
                    when (inner) {
                        1 -> page.values = r.int(kind)
                        2 -> page.encoding = r.int(kind)
                        3 -> page.definitionEncoding = r.int(kind)
                        4 -> page.repetitionEncoding = r.int(kind)
                        else -> r.skip(kind)
                    }
                }
                field == 7 && type == 12 -> r.fields { inner, kind ->
                    when (inner) {
                        1 -> page.values = r.int(kind)
                        2 -> page.encoding = r.int(kind)
                        else -> r.skip(kind)
                    }
                }
                field == 8 && type == 12 -> r.fields { inner, kind ->
                    when (inner) {
                        1 -> page.values = r.int(kind)
                        4 -> page.encoding = r.int(kind)
                        5 -> page.definitionBytes = r.int(kind)
                        6 -> page.repetitionBytes = r.int(kind)
                        7 -> page.isPacked = r.bool(kind)
                        else -> r.skip(kind)
                    }
                }
                else -> r.skip(type)
            }
        }
        // The format's own numbers have 32 bits.
        if (longArrayOf(page.size, page.packedSize, page.values, page.definitionBytes, page.repetitionBytes).any { it !in 0..Int.MAX_VALUE }) {
            throw ParquetException.Damaged("a page")
        }
        return page
    }

    private fun unpack(bytes: ByteArray, size: Long, codec: Long): ByteArray {
        if (size > limits.page) throw ParquetException.TooLarge("a page of the column is")
        try {
            return when (codec) {
                0L -> bytes
                1L -> ParquetCodecs.snappy(bytes, size.toInt())
                2L -> ParquetCodecs.gzip(bytes, size.toInt())
                3L -> ParquetCodecs.lzo(bytes, size.toInt())
                4L -> ParquetCodecs.brotli(bytes, size.toInt())
                5L -> ParquetCodecs.lz4Hadoop(bytes, size.toInt())
                6L -> ParquetCodecs.zstd(bytes, size.toInt())
                7L -> ParquetCodecs.lz4Raw(bytes, size.toInt())
                else -> throw ParquetException.Unsupported("its kind of compression")
            }
        } catch (_: ParquetCodecs.Damaged) {
            throw ParquetException.Damaged("compressed data")
        } catch (_: ParquetCodecs.TooLarge) {
            throw ParquetException.Damaged("compressed data")
        }
    }

    private fun page(page: Page, position: Long, codec: Long, wanted: Int, dictionary: ParquetPlain?, column: ParquetColumn) {
        if (page.packedSize > limits.page) throw ParquetException.TooLarge("a page of the column is")
        var bytes = source.read(position, page.packedSize.toInt())
        val repetitions: ByteArray
        val definitions: ByteArray
        val start: Int
        if (page.type == 3L) {
            // Version 2 keeps the levels in front, never compressed.
            val levels = page.repetitionBytes + page.definitionBytes
            if (levels > bytes.size || levels > page.size) throw wrongLevels()
            repetitions = levelRuns(bytes, 0, page.repetitionBytes.toInt(), leaf.repeating, wanted)
            definitions = levelRuns(bytes, page.repetitionBytes.toInt(), levels.toInt(), leaf.definition, wanted)
            if (page.isPacked && codec != 0L) {
                val packed = bytes.copyOfRange(levels.toInt(), bytes.size)
                bytes = if (packed.isEmpty()) packed else unpack(packed, page.size - levels, codec)
                start = 0
            } else {
                start = levels.toInt()
            }
        } else {
            bytes = unpack(bytes, page.size, codec)
            val reader = LevelReader(bytes)
            repetitions = reader.read(page.repetitionEncoding, leaf.repeating, wanted, page.values)
            definitions = reader.read(page.definitionEncoding, leaf.definition, wanted, page.values)
            start = reader.position
        }
        val present = if (leaf.definition == 0) wanted else definitions.count { it.toInt() == leaf.definition }
        column.repetitions.add(repetitions)
        column.definitions.add(definitions)
        if (present == 0) return
        ParquetDecoder(bytes, start, leaf, format).values(present, page.encoding, page.values.toInt(), dictionary, column.values)
    }

    private fun wrongLevels() = ParquetException.Damaged("the levels of the column")

    /** Version 1: a length, then the runs; or, in very old files, plain bits. */
    private inner class LevelReader(private val bytes: ByteArray) {
        var position = 0

        fun read(encoding: Long, maximum: Int, count: Int, all: Long): ByteArray {
            if (maximum == 0) return ByteArray(0)
            if (encoding == 4L) {
                val width = ParquetDecoder.bits(maximum)
                val size = (all * width + 7) / 8
                if (size > bytes.size - position) throw wrongLevels()
                val start = position
                position += size.toInt()
                return ByteArray(count) { i ->
                    // The oldest encoding fills each byte from its highest bit.
                    var level = 0
                    for (bit in i * width until (i + 1) * width) level = level shl 1 or (bytes.unsigned(start + bit / 8) shr 7 - bit % 8 and 1)
                    if (level > maximum) throw wrongLevels()
                    level.toByte()
                }
            }
            if (encoding != 3L) throw ParquetException.Unsupported("the encoding of its levels")
            if (bytes.size - position < 4) throw wrongLevels()
            val size = bytes.little(position, 4)
            if (size > bytes.size - position - 4) throw wrongLevels()
            val start = position + 4
            position = start + size.toInt()
            return levelRuns(bytes, start, position, maximum, count)
        }
    }

    private fun levelRuns(bytes: ByteArray, from: Int, to: Int, maximum: Int, count: Int): ByteArray {
        if (maximum == 0) return ByteArray(0)
        val levels = ParquetDecoder.runs(bytes, from, to, ParquetDecoder.bits(maximum), count)
        return ByteArray(count) {
            if (levels[it] > maximum) throw wrongLevels()
            levels[it].toByte()
        }
    }
}

/** Decodes the values of one page, from [position] on. */
internal class ParquetDecoder(private val bytes: ByteArray, private var position: Int, private val leaf: ParquetNode, private val format: ParquetFormat) {
    private val left get() = bytes.size - position

    /** Adds [count] values to [out]; [all] is how many entries the page says it has. */
    fun values(count: Int, encoding: Long, all: Int, dictionary: ParquetPlain?, out: ParquetTexts) {
        when {
            encoding == 0L -> {
                val plain = plain(count)
                for (i in 0 until count) out.add(plain, i)
            }
            encoding == 2L || encoding == 8L -> {
                if (dictionary == null) throw ParquetException.Damaged("its dictionary is missing")
                if (left == 0 || bytes.unsigned(position) > 32) throw ranOut()
                for (index in runs(bytes, position + 1, bytes.size, bytes.unsigned(position), count)) {
                    // An index of 32 bits may have become negative.
                    if (index < 0 || index >= dictionary.size) throw ParquetException.Damaged("a value outside its dictionary")
                    out.add(dictionary, index)
                }
            }
            encoding == 3L && leaf.physical == ParquetPhysicalType.BOOLEAN -> {
                if (left < 4) throw ranOut()
                for (bit in runs(bytes, position + 4, bytes.size, 1, count)) out.add(bit.toLong())
            }
            encoding == 5L -> {
                val isShort = leaf.physical == ParquetPhysicalType.INT32
                if (!isShort && leaf.physical != ParquetPhysicalType.INT64) throw ParquetException.Damaged("the encoding of its values")
                deltas(count, all) { _, value -> out.add(if (isShort) value.toInt().toLong() else value) }
            }
            encoding == 6L -> {
                val sizes = Lengths(count, all)
                if (count > sizes.total) throw ranOut()
                for (i in 0 until count) {
                    val start = take(sizes.first[i])
                    out.add(format.bytes(bytes, start, position))
                }
            }
            encoding == 7L -> prefixed(count, all, out)
            encoding == 9L -> split(count, out)
            else -> throw ParquetException.Unsupported("the encoding of its values")
        }
    }

    /** The place of the next [count] bytes. */
    private fun take(count: Int): Int {
        if (count < 0 || count > left) throw ranOut()
        position += count
        return position - count
    }

    /** The size of a value of the leaf's type; 0 when each has its own. */
    private val width: Long = when (leaf.physical) {
        ParquetPhysicalType.INT32, ParquetPhysicalType.FLOAT -> 4
        ParquetPhysicalType.INT64, ParquetPhysicalType.DOUBLE -> 8
        ParquetPhysicalType.INT96 -> 12
        ParquetPhysicalType.FIXED_BYTE_ARRAY -> leaf.typeLength
        else -> 0
    }

    /** Checks that [count] plain values are there. */
    fun plain(count: Int, isKept: Boolean = false): ParquetPlain {
        val start = position
        if (count == 0) return ParquetPlain(0, isKept, { 0 }, { "" })
        when (leaf.physical) {
            ParquetPhysicalType.BOOLEAN -> {
                if (count > left * 8L) throw ranOut()
                val number = { i: Int -> (bytes.unsigned(start + i / 8) shr i % 8 and 1).toLong() }
                return ParquetPlain(count, isKept, number) { format.number(number(it)) }
            }
            ParquetPhysicalType.BYTE_ARRAY -> {
                if (count > left / 4) throw ranOut()
                val starts = IntArray(count) {
                    val size = bytes.little(take(4), 4)
                    if (size > left) throw ranOut()
                    take(size.toInt())
                }
                return ParquetPlain(count, isKept, { 0 }) { format.bytes(bytes, starts[it], starts[it] + bytes.little(starts[it] - 4, 4).toInt()) }
            }
            else -> {
                if (width <= 0) throw ParquetException.Damaged("the length of its values")
                if (count > left / width) throw ranOut()
                val size = width.toInt()
                return ParquetPlain(count, isKept, { number(bytes, start + it * size) }) { text(bytes, start + it * size) }
            }
        }
    }

    /** A number of [width] bytes. */
    private fun number(bytes: ByteArray, start: Int): Long =
        if (width == 4L) bytes.little(start, 4).toInt().toLong() else bytes.little(start, 8)

    /** The text of a value of [width] bytes. */
    private fun text(bytes: ByteArray, start: Int): String = when {
        leaf.isNumeric -> format.number(number(bytes, start))
        leaf.physical == ParquetPhysicalType.INT96 -> format.int96(bytes, start)
        else -> format.bytes(bytes, start, start + width.toInt())
    }

    /** Byte stream split: the first byte of every value, then the second of every value, and so on. */
    private fun split(count: Int, out: ParquetTexts) {
        if (width <= 0) throw ParquetException.Damaged("the length of its values")
        val stride = (left / width).toInt()
        if (count > stride) throw ranOut()
        val value = ByteArray(width.toInt())
        for (i in 0 until count) {
            for (byte in value.indices) value[byte] = bytes[position + byte * stride + i]
            if (leaf.isNumeric) out.add(number(value, 0)) else out.add(text(value, 0))
        }
    }

    /** Its bits are those of an unsigned number. */
    private fun varint(): Long {
        var value = 0L
        for (shift in 0 until 70 step 7) {
            val b = bytes.unsigned(take(1))
            value = value or ((b and 0x7F).toLong() shl shift)
            if (b < 0x80) return value
        }
        throw ParquetException.Damaged("a number in a page")
    }

    private fun zigzag(): Long {
        val n = varint()
        return (n ushr 1) xor -(n and 1)
    }

    private fun wrongNumbers() = ParquetException.Damaged("numbers in a page")

    /**
     * Delta binary packed: gives [put] the first [count] numbers, or all of them without a [count], and returns how many there are.
     * After all of them [position] is behind them, where the byte array encodings go on.
     */
    private inline fun deltas(count: Int?, all: Int, put: (Int, Long) -> Unit): Int {
        val block = varint()
        val parts = varint()
        val total = varint()
        if (count == null) {
            if (total !in 0..all) throw wrongNumbers()
            if (total > MAXIMUM_LENGTHS) throw ParquetException.TooLarge("a page of the column is")
        }
        var value = zigzag()
        if (block !in 1..(1 shl 20) || block % 8 != 0L || parts !in 1..block || block % parts != 0L || block / parts % 8 != 0L ||
            total !in 0..all || (count ?: 0) > total
        ) throw wrongNumbers()
        val wanted = count ?: total.toInt()
        if (wanted == 0) return total.toInt()
        val perPart = (block / parts).toInt()
        put(0, value)
        var done = 1
        while (done < wanted) {
            val smallest = zigzag()
            val widths = take(parts.toInt())
            for (part in 0 until parts.toInt()) {
                if (done == wanted) break
                val width = bytes.unsigned(widths + part)
                if (width > 64) throw wrongNumbers()
                val start = take(perPart / 8 * width)
                for (i in 0 until minOf(perPart, wanted - done)) {
                    value += smallest + packed(start, i * width, width)
                    put(done++, value)
                }
            }
        }
        return total.toInt()
    }

    /** [width] bits from bit number [bit] on, the lowest first. The caller checked that they exist. */
    private fun packed(start: Int, bit: Int, width: Int): Long {
        var value = 0L
        var done = 0
        while (done < width) {
            val at = bit + done
            val take = minOf(8 - at % 8, width - done)
            val bits = bytes.unsigned(start + at / 8) shr at % 8 and (1 shl take) - 1
            value = value or (bits.toLong() shl done)
            done += take
        }
        return value
    }

    /** The lengths in front of the delta byte array encodings: all are read, since the texts follow, and the first [count] kept. */
    private inner class Lengths(count: Int, all: Int) {
        val first = IntArray(count)
        val total: Int

        init {
            var isWrong = false
            total = deltas(null, all) { i, value ->
                if (value < 0 || value > bytes.size) isWrong = true
                if (i < first.size) first[i] = value.toInt()
            }
            if (isWrong) throw ranOut()
        }
    }

    /** Delta byte array: each value shares its beginning with the one before. */
    private fun prefixed(count: Int, all: Int, out: ParquetTexts) {
        val shared = Lengths(count, all)
        val own = Lengths(count, all)
        if (shared.total != own.total || count > own.total) throw ranOut()
        var last = ByteArray(64)
        var size = 0
        for (i in 0 until count) {
            if (shared.first[i] > size) throw ParquetException.Damaged("a text in a page")
            val start = take(own.first[i])
            size = shared.first[i] + own.first[i]
            if (size > last.size) last = last.copyOf(maxOf(size, last.size * 2))
            bytes.copyInto(last, shared.first[i], start, position)
            out.add(format.bytes(last, 0, size))
        }
    }

    companion object {
        private const val MAXIMUM_LENGTHS = 4_000_000

        private fun ranOut() = ParquetException.Damaged("a page ends early")

        fun bits(maximum: Int): Int = Int.SIZE_BITS - Integer.numberOfLeadingZeros(maximum)

        /** Parquet's mix of repeated values and bit-packed ones. */
        fun runs(bytes: ByteArray, from: Int, to: Int, width: Int, count: Int): IntArray {
            val result = IntArray(count)
            if (width == 0) return result
            var position = from
            var done = 0
            val mask = (1L shl width) - 1
            while (done < count) {
                var head = 0L
                var shift = 0
                while (true) {
                    if (position >= to || shift >= 63) throw ranOut()
                    val b = bytes.unsigned(position++)
                    head = head or ((b and 0x7F).toLong() shl shift)
                    shift += 7
                    if (b < 0x80) break
                }
                val there = to - position
                val length = head ushr 1
                if (head and 1 == 0L) {
                    val size = (width + 7) / 8
                    if (size > there) throw ranOut()
                    val value = bytes.little(position, size).toInt()
                    position += size
                    val end = done + minOf(length, (count - done).toLong()).toInt()
                    result.fill(value, done, end)
                    done = end
                } else {
                    // Some writers leave out the unused end of the last run.
                    val fit = there * 8L / width
                    val packed = if (length > there) fit else minOf(length * 8, fit)
                    val end = done + minOf(packed, (count - done).toLong()).toInt()
                    var store = 0L
                    var stored = 0
                    var next = position
                    while (done < end) {
                        while (stored < width) {
                            store = store or (bytes.unsigned(next++).toLong() shl stored)
                            stored += 8
                        }
                        result[done++] = (store and mask).toInt()
                        store = store ushr width
                        stored -= width
                    }
                    if (done < count) {
                        if (length > there / width) throw ranOut()
                        position += (length * width).toInt()
                    }
                }
            }
            return result
        }
    }
}
