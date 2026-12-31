package app.inkpad.parquet

import java.nio.ByteBuffer
import java.nio.channels.FileChannel

/**
 * #23: reading Parquet files, to show them as a table of text; a port of ParquetFile.swift. Everything in such a file comes
 * from outside, so every number in it is checked against a limit and the bytes that are really there before it is used; what
 * doesn't fit throws a ParquetException. [reason] is for one column among others, in the table itself.
 */
sealed class ParquetException(val reason: String) : Exception(reason) {
    open class Damaged(val what: String) : ParquetException("damaged: $what")
    class Unsupported(val what: String) : ParquetException("$what isn't supported")
    class TooLarge(val what: String) : ParquetException("$what too large")
    class Encrypted : ParquetException("encrypted")
    class Slow : ParquetException("reading it takes too long")

    /** A description that goes on behind the bytes read so far. */
    internal class RanOut : Damaged("its description ends early")
}

/**
 * The bytes of a file, read piece by piece: a Parquet file can be many gigabytes, and a view of its first rows needs only a few
 * of them. Reads may come from several threads at once.
 */
interface ParquetSource {
    val size: Long

    /** Exactly [count] bytes at [offset]: ParquetException.Damaged when they aren't there, IOException when they can't be read. */
    fun read(offset: Long, count: Int): ByteArray
}

private fun ParquetSource.checkInside(offset: Long, count: Int) {
    if (offset < 0 || count < 0 || offset > size || count > size - offset) throw ParquetException.Damaged("data outside the file")
}

class BytesSource(private val bytes: ByteArray) : ParquetSource {
    override val size = bytes.size.toLong()

    override fun read(offset: Long, count: Int): ByteArray {
        checkInside(offset, count)
        return bytes.copyOfRange(offset.toInt(), offset.toInt() + count)
    }
}

/** The caller closes the channel. Interrupting a thread that reads would close it too, so nothing here does that. */
class ChannelSource(private val channel: FileChannel) : ParquetSource {
    override val size = channel.size()

    override fun read(offset: Long, count: Int): ByteArray {
        checkInside(offset, count)
        val out = ByteBuffer.allocate(count)
        while (out.hasRemaining()) {
            if (channel.read(out, offset + out.position()) <= 0) throw ParquetException.Damaged("the file became shorter")
        }
        return out.array()
    }
}

/** Calls [step] before every read, and between the pieces of a long one, so that a slow provider has its time for each. */
internal class SteppingSource(private val source: ParquetSource, private val step: () -> Unit) : ParquetSource {
    override val size = source.size

    override fun read(offset: Long, count: Int): ByteArray {
        step()
        checkInside(offset, count)
        if (count <= PIECE) return source.read(offset, count)
        val out = ByteArray(count)
        for (done in 0 until count step PIECE) {
            if (done > 0) step()
            source.read(offset + done, minOf(PIECE, count - done)).copyInto(out, done)
        }
        return out
    }

    private companion object {
        const val PIECE = 1 shl 20
    }
}

internal fun ByteArray.unsigned(index: Int) = this[index].toInt() and 0xFF

/** Up to 8 bytes as a number, the lowest first. */
internal fun ByteArray.little(start: Int, count: Int): Long {
    var value = 0L
    for (i in start + count - 1 downTo start) value = value shl 8 or unsigned(i).toLong()
    return value
}

/** Thrift's compact protocol, in which Parquet writes its metadata. */
internal class ThriftReader(private val bytes: ByteArray) {
    var position = 0
        private set
    private var depth = 0
    private val left get() = bytes.size - position

    private fun wrong() = ParquetException.Damaged("its description")

    private fun byte(): Int {
        if (position >= bytes.size) throw ParquetException.RanOut()
        return bytes.unsigned(position++)
    }

    /** Its bits are those of an unsigned number. */
    private fun varint(): Long {
        var value = 0L
        for (shift in 0 until 70 step 7) {
            val b = byte()
            value = value or ((b and 0x7F).toLong() shl shift)
            if (b < 0x80) return value
        }
        throw wrong()
    }

    private fun zigzag(): Long {
        val n = varint()
        return (n ushr 1) xor -(n and 1)
    }

    /** How many bytes or elements follow; each element takes a byte at least. */
    private fun count(): Int {
        val count = varint()
        if (count < 0 || count > left) throw ParquetException.RanOut()
        return count.toInt()
    }

    private inline fun deeper(body: () -> Unit) {
        if (depth >= 32) throw wrong()
        depth++
        body()
        depth--
    }

    /** Calls [body] with each field's number and type; it has to read or [skip] the value. */
    fun fields(body: (Int, Int) -> Unit) = deeper {
        var number = 0
        while (true) {
            val head = byte()
            if (head == 0) break
            if (head shr 4 == 0) {
                val n = zigzag()
                if (n < Short.MIN_VALUE || n > Short.MAX_VALUE) throw wrong()
                number = n.toInt()
            } else {
                number += head shr 4
            }
            body(number, head and 15)
        }
    }

    /** A list's elements; [body] gets their type. */
    fun list(type: Int, body: (Int) -> Unit) {
        if (type != 9 && type != 10) throw wrong()
        val head = byte()
        val count = if (head shr 4 == 15) count() else head shr 4
        if (count > left) throw ParquetException.RanOut()
        repeat(count) { body(head and 15) }
    }

    fun int(type: Int): Long = when (type) {
        3 -> byte().toByte().toLong()
        4, 5, 6 -> zigzag()
        else -> throw wrong()
    }

    fun bool(type: Int): Boolean {
        if (type != 1 && type != 2) throw wrong()
        return type == 1
    }

    fun text(type: Int): String {
        if (type != 8) throw wrong()
        val count = count()
        position += count
        return ParquetFormat.decode(bytes, position - count, position)
    }

    fun skip(type: Int, inList: Boolean = false) {
        when (type) {
            1, 2 -> if (inList) byte()
            3 -> byte()
            4, 5, 6 -> varint()
            7 -> advance(8)
            8 -> advance(count())
            9, 10 -> deeper { list(type) { skip(it, inList = true) } }
            11 -> deeper {
                val count = count()
                if (count > 0) {
                    val types = byte()
                    repeat(count) {
                        skip(types shr 4, inList = true)
                        skip(types and 15, inList = true)
                    }
                }
            }
            12 -> fields { _, inner -> skip(inner) }
            13 -> advance(16)
            else -> throw wrong()
        }
    }

    private fun advance(count: Int) {
        if (count > left) throw ParquetException.RanOut()
        position += count
    }
}

/** How a column's stored values are to be read (Parquet's logical types, and the older converted types). */
internal sealed interface ParquetLogicalType {
    enum class Unit { MILLIS, MICROS, NANOS }
    enum class Simple : ParquetLogicalType {
        TEXT, JSON, BSON, LIST, MAP, DATE, UUID, FLOAT16, INTERVAL, EMPTY, VARIANT, GEOMETRY, GEOGRAPHY,
    }
    data class Decimal(val precision: Long, val scale: Long) : ParquetLogicalType
    data class Time(val unit: Unit) : ParquetLogicalType
    data class Timestamp(val unit: Unit, val utc: Boolean) : ParquetLogicalType
    data class Integer(val bits: Long, val signed: Boolean) : ParquetLogicalType
}

/** In the order of their numbers in the file. */
internal enum class ParquetPhysicalType { BOOLEAN, INT32, INT64, INT96, FLOAT, DOUBLE, BYTE_ARRAY, FIXED_BYTE_ARRAY }

/** A column of the table, or a group of them. */
internal class ParquetNode(element: ParquetMetadata.Element, parent: ParquetNode?, val firstLeaf: Int) {
    /** In the order of their numbers in the file. */
    enum class Repetition { REQUIRED, OPTIONAL, REPEATED }

    val name = element.name
    val repetition = element.repetition

    /** Null for a group. */
    val physical = element.physical
    val typeLength = element.typeLength
    val logical = element.logical

    /** The levels at which a value of this node exists, and at which it repeats (Dremel's levels). */
    val definition: Int = (parent?.definition ?: 0) + if (repetition == Repetition.REQUIRED) 0 else 1
    val repeating: Int = (parent?.repeating ?: 0) + if (repetition == Repetition.REPEATED) 1 else 0
    private val isInVariant: Boolean = parent != null && (parent.isInVariant || parent.logical == ParquetLogicalType.Simple.VARIANT)
    val children = ArrayList<ParquetNode>()
    var leafCount = 1

    /** Part of a list, a map or a struct: its texts are put in quotes. */
    val isNested = parent != null || repetition == Repetition.REPEATED || physical == null

    /** Bytes of a variant: only together do its columns make a value, so they are kept as they are. */
    val isRaw = isInVariant && physical == ParquetPhysicalType.BYTE_ARRAY && (name == "metadata" || name == "value")

    /** Its values fit in 8 bytes. */
    val isNumeric = when (physical) {
        ParquetPhysicalType.BOOLEAN, ParquetPhysicalType.INT32, ParquetPhysicalType.INT64, ParquetPhysicalType.FLOAT, ParquetPhysicalType.DOUBLE -> true
        else -> false
    }

    /** The number behind that of its last leaf. */
    val endLeaf get() = firstLeaf + leafCount
}

/** The description at the end of a Parquet file. [firstRows]: how many rows will be read at most. */
internal class ParquetMetadata(source: ParquetSource, firstRows: Int) {
    class Chunk {
        var codec = 0L
        var values = 0L
        var size = 0L
        var dataOffset = 0L
        var dictionaryOffset = 0L
        var isEncrypted = false
        var isElsewhere = false
        val start get() = if (dictionaryOffset > 0 && dictionaryOffset < dataOffset) dictionaryOffset else dataOffset
    }

    class RowGroup {
        var rows = 0L
        val chunks = ArrayList<Chunk>()
    }

    class Element {
        var name = ""
        var repetition = ParquetNode.Repetition.REQUIRED
        var physical: ParquetPhysicalType? = null
        var typeLength = 0L
        var childCount = 0L
        var converted = -1L
        var scale = 0L
        var precision = 0L
        var logical: ParquetLogicalType? = null
    }

    var rows = 0L
        private set
    var rowGroupCount = 0L
        private set

    /** Only those that hold the first rows; the others are counted. */
    val rowGroups = ArrayList<RowGroup>()
    var createdBy = ""
        private set
    val fields = ArrayList<ParquetNode>()
    val leaves = ArrayList<ParquetNode>()

    init {
        if (!isParquet(source)) throw ParquetException.Damaged("no Parquet mark at its start and end")
        val tail = source.read(source.size - 8, 8)
        if (!tail.copyOfRange(4, 8).contentEquals(MAGIC)) throw ParquetException.Encrypted()
        val length = tail.little(0, 4)
        if (length <= 0 || length > source.size - 12) throw ParquetException.Damaged("the length of its description")
        if (length > MAXIMUM_FOOTER) throw ParquetException.TooLarge("its description is")
        val r = ThriftReader(source.read(source.size - 8 - length, length.toInt()))

        val elements = ArrayList<Element>()
        var rowsSoFar = 0L
        var encrypted = false
        r.fields { field, type ->
            when (field) {
                2 -> r.list(type) {
                    if (elements.size >= MAXIMUM_ELEMENTS) throw ParquetException.TooLarge("its number of columns is")
                    elements += element(r, it)
                }
                3 -> rows = r.int(type)
                4 -> r.list(type) {
                    rowGroupCount++
                    if (rowsSoFar < firstRows) {
                        val group = rowGroup(r, it)
                        rowsSoFar += group.rows
                        if (group.rows > 0) rowGroups += group
                    } else {
                        r.skip(it)
                    }
                }
                6 -> createdBy = r.text(type)
                8 -> {
                    encrypted = true
                    r.skip(type)
                }
                else -> r.skip(type)
            }
        }
        if (rows < 0) throw ParquetException.Damaged("its number of rows")
        buildSchema(elements)
        if (rowGroups.any { it.chunks.size != leaves.size }) {
            throw if (encrypted) ParquetException.Encrypted() else ParquetException.Damaged("the columns of a row group")
        }
    }

    private fun buildSchema(elements: List<Element>) {
        fun wrong() = ParquetException.Damaged("the description of its columns")
        val root = elements.firstOrNull() ?: throw wrong()
        if (root.childCount < 0 || root.childCount >= elements.size) throw wrong()
        var next = 1

        /** The elements are listed depth first, each group with its number of children. */
        fun build(parent: ParquetNode?, depth: Int): ParquetNode {
            if (next >= elements.size || depth >= MAXIMUM_DEPTH) throw wrong()
            val element = elements[next++]
            val node = ParquetNode(element, parent, leaves.size)
            if (element.physical != null) {
                leaves += node
            } else {
                if (element.childCount <= 0 || element.childCount >= elements.size) throw wrong()
                repeat(element.childCount.toInt()) { node.children += build(node, depth + 1) }
                node.leafCount = leaves.size - node.firstLeaf
            }
            return node
        }
        repeat(root.childCount.toInt()) { fields += build(null, 0) }
        if (next != elements.size) throw wrong()
    }

    companion object {
        private val MAGIC = "PAR1".toByteArray()
        private val ENCRYPTED_MAGIC = "PARE".toByteArray()
        private const val MAXIMUM_FOOTER = 128 shl 20
        private const val MAXIMUM_ELEMENTS = 100_000
        private const val MAXIMUM_DEPTH = 60

        /** Whether the file starts and ends like a Parquet file. */
        fun isParquet(source: ParquetSource): Boolean {
            if (source.size < 12) return false
            val head = source.read(0, 4)
            val tail = source.read(source.size - 4, 4)
            return head.contentEquals(MAGIC) && (tail.contentEquals(MAGIC) || tail.contentEquals(ENCRYPTED_MAGIC)) ||
                head.contentEquals(ENCRYPTED_MAGIC) && tail.contentEquals(ENCRYPTED_MAGIC)
        }

        private fun element(r: ThriftReader, type: Int): Element {
            if (type != 12) throw ParquetException.Damaged("the description of its columns")
            val e = Element()
            r.fields { field, inner ->
                when (field) {
                    1 -> e.physical = numbered(ParquetPhysicalType.entries, r.int(inner)) ?: throw ParquetException.Damaged("a column's type")
                    2 -> e.typeLength = r.int(inner)
                    3 -> e.repetition = numbered(ParquetNode.Repetition.entries, r.int(inner)) ?: throw ParquetException.Damaged("a column's kind")
                    4 -> e.name = r.text(inner)
                    5 -> e.childCount = r.int(inner)
                    6 -> e.converted = r.int(inner)
                    7 -> e.scale = r.int(inner)
                    8 -> e.precision = r.int(inner)
                    10 -> e.logical = logicalType(r, inner)
                    else -> r.skip(inner)
                }
            }
            if (e.childCount > 0) e.physical = null
            if (e.logical == null) e.logical = convertedType(e)
            return e
        }

        private fun <T> numbered(entries: List<T>, number: Long): T? = if (number in entries.indices) entries[number.toInt()] else null

        private fun logicalType(r: ThriftReader, type: Int): ParquetLogicalType? {
            if (type != 12) throw ParquetException.Damaged("a column's type")
            var result: ParquetLogicalType? = null
            r.fields { field, member ->
                // Every member of this union is a struct, most of them without fields.
                if (member != 12) {
                    r.skip(member)
                    return@fields
                }
                val numbers = HashMap<Int, Long>()
                val flags = HashMap<Int, Boolean>()
                var unit = ParquetLogicalType.Unit.MILLIS
                r.fields { inner, kind ->
                    when {
                        kind == 1 || kind == 2 -> flags[inner] = r.bool(kind)
                        kind in 3..6 -> numbers[inner] = r.int(kind)
                        kind == 12 && inner == 2 && (field == 7 || field == 8) -> r.fields { choice, chosen ->
                            unit = when (choice) {
                                3 -> ParquetLogicalType.Unit.NANOS
                                2 -> ParquetLogicalType.Unit.MICROS
                                else -> ParquetLogicalType.Unit.MILLIS
                            }
                            r.skip(chosen)
                        }
                        else -> r.skip(kind)
                    }
                }
                when (field) {
                    1, 4 -> result = ParquetLogicalType.Simple.TEXT
                    2 -> result = ParquetLogicalType.Simple.MAP
                    3 -> result = ParquetLogicalType.Simple.LIST
                    5 -> result = ParquetLogicalType.Decimal(precision = numbers[2] ?: 0, scale = numbers[1] ?: 0)
                    6 -> result = ParquetLogicalType.Simple.DATE
                    7 -> result = ParquetLogicalType.Time(unit)
                    8 -> result = ParquetLogicalType.Timestamp(unit, utc = flags[1] ?: false)
                    10 -> result = ParquetLogicalType.Integer(bits = numbers[1] ?: 64, signed = flags[2] ?: true)
                    11 -> result = ParquetLogicalType.Simple.EMPTY
                    12 -> result = ParquetLogicalType.Simple.JSON
                    13 -> result = ParquetLogicalType.Simple.BSON
                    14 -> result = ParquetLogicalType.Simple.UUID
                    15 -> result = ParquetLogicalType.Simple.FLOAT16
                    16 -> result = ParquetLogicalType.Simple.VARIANT
                    17 -> result = ParquetLogicalType.Simple.GEOMETRY
                    18 -> result = ParquetLogicalType.Simple.GEOGRAPHY
                    // A newer one: the values are shown as they are stored.
                }
            }
            return result
        }

        private fun convertedType(e: Element): ParquetLogicalType? = when (e.converted) {
            0L, 4L -> ParquetLogicalType.Simple.TEXT
            1L, 2L -> ParquetLogicalType.Simple.MAP
            3L -> ParquetLogicalType.Simple.LIST
            5L -> ParquetLogicalType.Decimal(e.precision, e.scale)
            6L -> ParquetLogicalType.Simple.DATE
            7L -> ParquetLogicalType.Time(ParquetLogicalType.Unit.MILLIS)
            8L -> ParquetLogicalType.Time(ParquetLogicalType.Unit.MICROS)
            9L -> ParquetLogicalType.Timestamp(ParquetLogicalType.Unit.MILLIS, utc = true)
            10L -> ParquetLogicalType.Timestamp(ParquetLogicalType.Unit.MICROS, utc = true)
            in 11L..14L -> ParquetLogicalType.Integer(bits = 8L shl (e.converted - 11).toInt(), signed = false)
            in 15L..18L -> ParquetLogicalType.Integer(bits = 8L shl (e.converted - 15).toInt(), signed = true)
            19L -> ParquetLogicalType.Simple.JSON
            20L -> ParquetLogicalType.Simple.BSON
            21L -> ParquetLogicalType.Simple.INTERVAL
            else -> null
        }

        private fun rowGroup(r: ThriftReader, type: Int): RowGroup {
            if (type != 12) throw ParquetException.Damaged("a row group")
            val group = RowGroup()
            r.fields { field, inner ->
                when (field) {
                    1 -> r.list(inner) {
                        // A place can be described in one byte, and takes many more here.
                        if (group.chunks.size >= MAXIMUM_ELEMENTS) throw ParquetException.Damaged("the columns of a row group")
                        group.chunks += chunk(r, it)
                    }
                    3 -> group.rows = r.int(inner)
                    else -> r.skip(inner)
                }
            }
            if (group.rows !in 0..(1L shl 48)) throw ParquetException.Damaged("the number of rows in a row group")
            return group
        }

        private fun chunk(r: ThriftReader, type: Int): Chunk {
            if (type != 12) throw ParquetException.Damaged("the place of a column")
            val chunk = Chunk()
            var isDescribed = false
            r.fields { field, inner ->
                when (field) {
                    1 -> chunk.isElsewhere = r.text(inner).isNotEmpty()
                    3 -> {
                        if (inner != 12) throw ParquetException.Damaged("the place of a column")
                        isDescribed = true
                        r.fields { detail, kind ->
                            when (detail) {
                                4 -> chunk.codec = r.int(kind)
                                5 -> chunk.values = r.int(kind)
                                7 -> chunk.size = r.int(kind)
                                9 -> chunk.dataOffset = r.int(kind)
                                11 -> chunk.dictionaryOffset = r.int(kind)
                                else -> r.skip(kind)
                            }
                        }
                    }
                    8, 9 -> {
                        chunk.isEncrypted = true
                        r.skip(inner)
                    }
                    else -> r.skip(inner)
                }
            }
            if (!isDescribed) chunk.isEncrypted = true
            return chunk
        }
    }
}
