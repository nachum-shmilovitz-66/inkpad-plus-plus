package app.inkpad.parquet

/** Writes small Parquet files for the tests, in every shape the format allows. (Files of other programs are in TestData/parquet.) */
internal object ParquetBuilder {
    /** Thrift's compact protocol. */
    sealed class Value(val type: Int) {
        abstract val bytes: ByteArray
    }

    class Num(private val value: Long) : Value(6) {
        constructor(value: Int) : this(value.toLong())
        override val bytes get() = zigzag(value)
    }

    class Bool(on: Boolean) : Value(if (on) 1 else 2) {
        override val bytes = ByteArray(0)
    }

    class Text(private val value: String) : Value(8) {
        override val bytes get() = value.toByteArray().let { varint(it.size.toLong()) + it }
    }

    class Items(private val items: List<Value>) : Value(9) {
        override val bytes: ByteArray get() {
            val type = items.firstOrNull()?.type ?: 12
            val head = if (items.size < 15) bytes(items.size shl 4 or type) else bytes(0xF0 or type) + varint(items.size.toLong())
            return head + joined(items.map { it.bytes })
        }
    }

    /** Always in the long form, with each field's number. */
    class Fields(private val fields: List<Pair<Int, Value>>) : Value(12) {
        constructor(vararg fields: Pair<Int, Value>) : this(fields.toList())
        override val bytes get() = joined(fields.map { (number, value) -> bytes(value.type) + zigzag(number.toLong()) + value.bytes }) + 0
    }

    class Chunk(val pages: List<ByteArray>, val values: Long, val codec: Int = 0) {
        constructor(page: ByteArray, values: Int, codec: Int = 0) : this(listOf(page), values.toLong(), codec)
    }

    class Group(val rows: Long, val chunks: List<Chunk>) {
        constructor(rows: Int, vararg chunks: Chunk) : this(rows.toLong(), chunks.toList())
    }

    fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }

    fun joined(parts: List<ByteArray>): ByteArray {
        val out = ByteArray(parts.sumOf { it.size })
        parts.fold(0) { at, part -> part.copyInto(out, at); at + part.size }
        return out
    }

    fun varint(value: Long): ByteArray {
        var n = value
        val out = ArrayList<Byte>()
        while (n ushr 7 != 0L) {
            out += (n or 0x80).toByte()
            n = n ushr 7
        }
        return out.toByteArray() + n.toByte()
    }

    fun zigzag(n: Long) = varint((n shl 1) xor (n shr 63))
    fun little(n: Long, count: Int) = ByteArray(count) { (n shr it * 8).toByte() }
    fun little(n: Int, count: Int) = little(n.toLong(), count)

    /** Whole numbers one after the other. */
    fun numbers(size: Int, vararg values: Int) = joined(values.map { little(it, size) })

    /** Texts in the plain encoding. */
    fun texts(vararg texts: String) = binaries(*Array(texts.size) { texts[it].toByteArray() })
    fun binaries(vararg values: ByteArray) = joined(values.map { little(it.size, 4) + it })

    /** Levels as one bit-packed run of groups of 8 (the last one filled up with zeros), without the length. */
    fun packed(values: List<Int>, width: Int): ByteArray {
        if (width == 0) return ByteArray(0)
        val groups = (values.size + 7) / 8
        val out = ByteArray(groups * width)
        for ((i, value) in values.withIndex()) for (bit in 0 until width) {
            val at = i * width + bit
            if (value shr bit and 1 != 0) out[at / 8] = (out[at / 8].toInt() or (1 shl at % 8)).toByte()
        }
        return varint((groups shl 1 or 1).toLong()) + out
    }

    fun levels(values: List<Int>, width: Int) = packed(values, width).let { little(it.size, 4) + it }

    fun leaf(
        name: String, type: Int, repetition: Int = 0, converted: Int? = null, length: Int? = null, logical: Value? = null, scale: Int? = null,
        precision: Int? = null,
    ): Value = Fields(
        listOfNotNull(
            1 to Num(type), length?.let { 2 to Num(it) }, 3 to Num(repetition), 4 to Text(name), converted?.let { 6 to Num(it) },
            scale?.let { 7 to Num(it) }, precision?.let { 8 to Num(it) }, logical?.let { 10 to it },
        ),
    )

    fun group(name: String, children: Int, repetition: Int = 0, converted: Int? = null, logical: Value? = null): Value =
        Fields(listOfNotNull(3 to Num(repetition), 4 to Text(name), 5 to Num(children), converted?.let { 6 to Num(it) }, logical?.let { 10 to it }))

    fun dataPage(data: ByteArray, values: Int, encoding: Int = 0, size: Long = data.size.toLong(), levelEncoding: Int = 3): ByteArray =
        Fields(
            1 to Num(0), 2 to Num(size), 3 to Num(data.size),
            5 to Fields(1 to Num(values), 2 to Num(encoding), 3 to Num(levelEncoding), 4 to Num(levelEncoding)),
        ).bytes + data

    fun dictionaryPage(data: ByteArray, values: Int): ByteArray =
        Fields(1 to Num(2), 2 to Num(data.size), 3 to Num(data.size), 7 to Fields(1 to Num(values), 2 to Num(0))).bytes + data

    fun dataPageV2(
        data: ByteArray, values: Int, repetitions: ByteArray = ByteArray(0), definitions: ByteArray = ByteArray(0), encoding: Int = 0,
        size: Int = data.size, isPacked: Boolean? = null,
    ): ByteArray {
        val levels = repetitions.size + definitions.size
        val header = listOfNotNull(
            1 to Num(values), 2 to Num(0), 3 to Num(values), 4 to Num(encoding), 5 to Num(definitions.size), 6 to Num(repetitions.size),
            isPacked?.let { 7 to Bool(it) },
        )
        return Fields(1 to Num(3), 2 to Num(size + levels), 3 to Num(data.size + levels), 8 to Fields(header)).bytes + repetitions + definitions + data
    }

    fun file(schema: List<Value>, groups: List<Group>, rows: Long = groups.sumOf { it.rows }): ByteArray {
        val parts = mutableListOf("PAR1".toByteArray())
        var start = 4L
        val described = groups.map { group ->
            val chunks = group.chunks.map { chunk ->
                val size = chunk.pages.sumOf { it.size }
                parts += chunk.pages
                val place = Fields(
                    1 to Num(0), 4 to Num(chunk.codec), 5 to Num(chunk.values), 6 to Num(size), 7 to Num(size), 9 to Num(start),
                )
                Fields(2 to Num(start), 3 to place).also { start += size }
            }
            Fields(1 to Items(chunks), 2 to Num(0), 3 to Num(group.rows))
        }
        val footer = Fields(1 to Num(1), 2 to Items(schema), 3 to Num(rows), 4 to Items(described), 6 to Text("tests")).bytes
        return joined(parts + footer + little(footer.size, 4) + "PAR1".toByteArray())
    }

    fun file(schema: List<Value>, vararg groups: Group) = file(schema, groups.toList())

    /** One required column with one plain page. */
    fun column(leaf: Value, data: ByteArray, rows: Int, encoding: Int = 0) =
        file(listOf(group("schema", 1), leaf), Group(rows, Chunk(dataPage(data, rows, encoding), rows)))

    /** The table most tests use: an id, and a name that may be missing. */
    val people = file(
        listOf(group("schema", 2), leaf("id", 2), leaf("name", 6, 1, converted = 0)),
        Group(
            3,
            Chunk(dataPage(numbers(8, 7, 8, 1200), 3), 3),
            Chunk(dataPage(levels(listOf(1, 0, 1), 1) + texts("Dana", "שלום"), 3), 3),
        ),
    )

    /** A list of texts with a dictionary, and numbers as differences. */
    val list = file(
        listOf(group("schema", 2), group("l", 1, 1, converted = 3), group("list", 1, 2), leaf("element", 6, 1, converted = 0), leaf("d", 1)),
        Group(
            2,
            Chunk(
                listOf(
                    dictionaryPage(texts("ab", "c"), 2),
                    dataPage(levels(listOf(0, 1, 0), 1) + levels(listOf(3, 2, 3), 2) + 1 + packed(listOf(0, 1), 1), 3, encoding = 8),
                ),
                3,
            ),
            Chunk(dataPage(varint(128) + varint(4) + varint(2) + zigzag(3) + zigzag(1) + bytes(0, 0, 0, 0), 2, encoding = 5), 2),
        ),
    )

    /** The lines below the last line of dashes, without the space around them. */
    fun rows(text: String): List<String> {
        val lines = text.split("\n").dropLast(1)
        return lines.drop(lines.indexOfLast { line -> line.isNotEmpty() && line.all { it == '-' || it == ' ' } } + 1).map { it.trim(' ') }
    }
}
