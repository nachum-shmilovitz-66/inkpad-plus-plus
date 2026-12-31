package app.inkpad.parquet

import java.math.BigInteger

/**
 * Values with a format of their own inside a Parquet column, as text: BSON documents, geometries (WKB) and variants; a port of
 * ParquetValues.swift. Each gives null for bytes that don't follow it; the caller shows those as they are.
 *
 * Every step adds at least one character, and the text ends at the limit, so a wrong value (offsets that lead to the same
 * place again and again) can't take long.
 */
internal class ParquetValues private constructor(private val limit: Int) {
    private class Wrong : Exception(null, null, false, false)

    private val text = StringBuilder()
    private var length = 0
    private val isFull get() = length > limit

    private fun add(part: String) {
        text.append(part)
        length += part.codePointCount(0, part.length)
    }

    private fun quoted(value: Cursor) = add(ParquetFormat.quoted(value.bytes, value.position, value.end, limit))
    private fun hex(value: Cursor) = add(ParquetFormat.hex(value.bytes, value.position, value.end, limit))

    /** Some bytes, read from their front. */
    private class Cursor(val bytes: ByteArray, var position: Int, val end: Int) {
        val count get() = end - position

        fun take(count: Int): Cursor {
            if (count < 0 || count > this.count) throw Wrong()
            position += count
            return Cursor(bytes, position - count, position)
        }

        /** All but the first [count]; none when there are fewer. */
        fun from(count: Long) = Cursor(bytes, if (count >= this.count) end else position + count.toInt(), end)

        fun number(count: Int, bigEndian: Boolean = false): Long {
            val start = take(count).position
            if (!bigEndian) return bytes.little(start, count)
            return (0 until count).fold(0L) { value, i -> value shl 8 or bytes.unsigned(start + i).toLong() }
        }

        fun byte(): Int = number(1).toInt()
        fun int32(): Int = number(4).toInt()
        fun int64(): Long = number(8)
        fun double(bigEndian: Boolean = false) = Double.fromBits(number(8, bigEndian))

        /** Up to a zero byte. */
        fun name(): Cursor {
            var zero = position
            while (zero < end && bytes[zero] != 0.toByte()) zero++
            if (zero == end) throw Wrong()
            return take(zero - position).also { position++ }
        }
    }

    // MARK: - BSON

    private fun document(cursor: Cursor, isArray: Boolean, depth: Int) {
        if (depth >= MAXIMUM_DEPTH) throw Wrong()
        val size = cursor.from(0).int32()
        val inside = cursor.take(size)
        inside.int32()
        add(if (isArray) "[" else "{")
        var isFirst = true
        while (!isFull) {
            val type = inside.byte()
            if (type == 0) break
            val name = inside.name()
            if (!isFirst) add(", ")
            isFirst = false
            if (!isArray) {
                quoted(name)
                add(": ")
            }
            element(type, inside, depth)
        }
        add(if (isArray) "]" else "}")
    }

    private fun element(type: Int, cursor: Cursor, depth: Int) {
        fun text(): Cursor {
            val value = cursor.take(cursor.int32())
            if (value.count == 0 || value.bytes[value.end - 1] != 0.toByte()) throw Wrong()
            return value.take(value.count - 1)
        }
        fun pattern(part: Cursor, most: Int) =
            ParquetFormat.clean(ParquetFormat.decode(part.bytes, part.position, minOf(part.end, part.position + most)), limit)
        when (type) {
            0x01 -> add(ShortestDecimal.text(cursor.double()))
            0x02, 0x0D, 0x0E -> quoted(text())
            0x03 -> document(cursor, isArray = false, depth = depth + 1)
            0x04 -> document(cursor, isArray = true, depth = depth + 1)
            0x05 -> {
                val size = cursor.int32()
                cursor.byte()  // the kind of the bytes
                hex(cursor.take(size))
            }
            0x06, 0x0A -> add("null")
            0x07 -> hex(cursor.take(12))
            0x08 -> add(if (cursor.byte() == 0) "false" else "true")
            0x09 -> add(ParquetFormat.timestamp(cursor.int64(), ParquetLogicalType.Unit.MILLIS))
            0x0B -> {
                val pattern = cursor.name()
                val options = cursor.name()
                add("/" + pattern(pattern, (limit + 1) * 4) + "/" + pattern(options, 100))
            }
            0x0C -> {
                quoted(text())
                add(" ")
                hex(cursor.take(12))
            }
            0x0F -> {
                cursor.int32()
                quoted(text())
                add(" ")
                document(cursor, isArray = false, depth = depth + 1)
            }
            0x10 -> add(cursor.int32().toString())
            0x11 -> add(java.lang.Long.toUnsignedString(cursor.int64()))
            0x12 -> add(cursor.int64().toString())
            0x13 -> {
                val low = cursor.int64()
                add(decimal128(low, cursor.int64()))
            }
            0x7F -> add("MaxKey")
            0xFF -> add("MinKey")
            else -> throw Wrong()
        }
    }

    // MARK: - Geometry

    /** [isPart]: of a MULTI… shape, which names the kind once for all its parts. */
    private fun shape(cursor: Cursor, depth: Int, isPart: Boolean = false) {
        if (depth >= MAXIMUM_DEPTH) throw Wrong()
        val order = cursor.byte()
        if (order > 1) throw Wrong()
        val big = order == 0
        val code = cursor.number(4, big)
        // Z and M: the standard adds thousands to the kind, PostGIS sets its highest bits.
        val plain = (code and 0x1FFF_FFFF).toInt()
        val kind = plain % 1000
        val group = plain / 1000
        if (kind !in 1..7 || group > 3) throw Wrong()
        val hasZ = group == 1 || group == 3 || code and 0x8000_0000 != 0L
        val hasM = group >= 2 || code and 0x4000_0000 != 0L
        if (code and 0x2000_0000 != 0L) cursor.take(4)
        val size = 2 + (if (hasZ) 1 else 0) + if (hasM) 1 else 0
        if (!isPart) add(SHAPES[kind] + (if (hasZ || hasM) " " else "") + (if (hasZ) "Z" else "") + (if (hasM) "M" else "") + " ")

        fun point() {
            val numbers = DoubleArray(size) { cursor.double(big) }
            add(if (numbers.all { it.isNaN() }) "EMPTY" else numbers.joinToString(" ") { ParquetFormat.coordinate(it) })
        }
        fun list(body: () -> Unit) {
            val count = cursor.number(4, big)
            if (count == 0L) return add("EMPTY")
            add("(")
            var next = 0L
            while (next < count && !isFull) {
                if (next > 0) add(", ")
                body()
                next++
            }
            add(")")
        }
        when (kind) {
            1 -> {
                val peek = cursor.from(0)
                val isEmpty = (0 until size).all { peek.double(big).isNaN() }
                if (!isEmpty) add("(")
                point()
                if (!isEmpty) add(")")
            }
            2 -> list { point() }
            3 -> list { list { point() } }
            else -> list { shape(cursor, depth + 1, isPart = kind != 7) }
        }
    }

    // MARK: - Variant

    /** The names a variant's objects use, in the metadata that goes with each value. */
    class Names private constructor(private val rest: Cursor, private val count: Long, private val offsetSize: Int) {
        /** The place of a name: its first byte and the end. */
        private fun name(index: Long): Cursor {
            if (index >= count) throw Wrong()
            val offsets = rest.from(index * offsetSize)
            val start = offsets.number(offsetSize)
            val end = offsets.number(offsetSize)
            val texts = rest.from((count + 1) * offsetSize)
            if (start > end || end > texts.count) throw Wrong()
            return texts.from(start).take((end - start).toInt())
        }

        companion object {
            fun of(bytes: ByteArray): Names? {
                val cursor = Cursor(bytes, 0, bytes.size)
                return try {
                    val head = cursor.byte()
                    val offsetSize = (head shr 6) + 1
                    val count = cursor.number(offsetSize)
                    if (head and 15 == 1 && count < cursor.count / offsetSize) Names(cursor, count, offsetSize) else null
                } catch (_: Wrong) {
                    null
                }
            }
        }

        fun addTo(values: ParquetValues, index: Long) = values.quoted(name(index))
    }

    private fun variant(value: Cursor, names: Names, depth: Int) {
        if (depth >= MAXIMUM_DEPTH) throw Wrong()
        if (isFull) return
        val cursor = value.from(0)
        val first = cursor.byte()
        val head = first shr 2
        when (first and 3) {
            0 -> primitive(head, cursor)
            1 -> quoted(cursor.take(head))
            2 -> {
                add("{")
                objectFields(value, names, depth)
                add("}")
            }
            else -> {
                add("[")
                val size = (head and 3) + 1
                val count = cursor.number(if (head and 4 != 0) 4 else 1)
                if (count >= cursor.count) throw Wrong()
                val data = cursor.from((count + 1) * size)
                var next = 0L
                while (next < count && !isFull) {
                    if (next > 0) add(", ")
                    val offset = cursor.number(size)
                    if (offset >= data.count) throw Wrong()
                    variant(data.from(offset), names, depth + 1)
                    next++
                }
                add("]")
            }
        }
    }

    private fun objectFields(value: Cursor, names: Names, depth: Int) {
        val cursor = value.from(0)
        val head = cursor.byte() shr 2
        val offsetSize = (head and 3) + 1
        val idSize = (head shr 2 and 3) + 1
        val count = cursor.number(if (head and 16 != 0) 4 else 1)
        if (count >= cursor.count) throw Wrong()
        val offsets = cursor.from(count * idSize)
        val data = offsets.from((count + 1) * offsetSize)
        var next = 0L
        while (next < count && !isFull) {
            if (next > 0) add(", ")
            names.addTo(this, cursor.number(idSize))
            add(": ")
            val offset = offsets.number(offsetSize)
            if (offset >= data.count) throw Wrong()
            variant(data.from(offset), names, depth + 1)
            next++
        }
    }

    private fun primitive(type: Int, cursor: Cursor) {
        fun decimal(size: Int): String {
            val scale = cursor.byte()
            val start = cursor.take(size).position
            if (scale > 38) throw Wrong()
            val value = cursor.bytes.copyOfRange(start, start + size).apply { reverse() }
            return ParquetFormat.decimal(ParquetFormat.magnitude(value, 0, size), value[0] < 0, scale.toLong())
        }
        when (type) {
            0 -> add("null")
            1 -> add("true")
            2 -> add("false")
            3 -> add(cursor.byte().toByte().toString())
            4 -> add(cursor.number(2).toShort().toString())
            5 -> add(cursor.int32().toString())
            6 -> add(cursor.int64().toString())
            7 -> add(ShortestDecimal.text(cursor.double()))
            8 -> add(decimal(4))
            9 -> add(decimal(8))
            10 -> add(decimal(16))
            11 -> add(ParquetFormat.date(cursor.int32().toLong()))
            // A column says in its type whether its times are UTC; a variant's value has to say it itself.
            12 -> add(ParquetFormat.timestamp(cursor.int64(), ParquetLogicalType.Unit.MICROS) + " UTC")
            13 -> add(ParquetFormat.timestamp(cursor.int64(), ParquetLogicalType.Unit.MICROS))
            14 -> add(ShortestDecimal.text(Float.fromBits(cursor.int32())))
            15 -> hex(cursor.take(cursor.int32()))
            16 -> quoted(cursor.take(cursor.int32()))
            17 -> add(ParquetFormat.time(cursor.int64(), ParquetLogicalType.Unit.MICROS))
            18 -> add(ParquetFormat.timestamp(cursor.int64(), ParquetLogicalType.Unit.NANOS) + " UTC")
            19 -> add(ParquetFormat.timestamp(cursor.int64(), ParquetLogicalType.Unit.NANOS))
            20 -> add(ParquetFormat.uuid(cursor.bytes, cursor.take(16).position))
            else -> throw Wrong()
        }
    }

    companion object {
        private const val MAXIMUM_DEPTH = 60
        private val SHAPES = listOf("", "POINT", "LINESTRING", "POLYGON", "MULTIPOINT", "MULTILINESTRING", "MULTIPOLYGON", "GEOMETRYCOLLECTION")

        private inline fun text(limit: Int, body: ParquetValues.() -> Unit): String? {
            val values = ParquetValues(limit)
            try {
                values.body()
            } catch (_: Wrong) {
                return null
            }
            return cut(values.text, values.length, limit)
        }

        /** [length]: the characters of [text], which can be more than its cell shows. */
        fun cut(text: StringBuilder, length: Int, limit: Int): String =
            if (length > limit) text.substring(0, text.offsetByCodePoints(0, limit)) + "…" else text.toString()

        fun bson(bytes: ByteArray, from: Int, to: Int, limit: Int): String? = text(limit) {
            val cursor = Cursor(bytes, from, to)
            document(cursor, isArray = false, depth = 0)
            if (!isFull && cursor.count > 0) throw Wrong()
        }

        /** Well-known binary as well-known text: "POINT (34.78 32.08)". */
        fun geometry(bytes: ByteArray, from: Int, to: Int, limit: Int): String? = text(limit) {
            val cursor = Cursor(bytes, from, to)
            shape(cursor, depth = 0)
            if (!isFull && cursor.count > 0) throw Wrong()
        }

        fun variant(bytes: ByteArray, names: Names, limit: Int): String? = text(limit) { variant(Cursor(bytes, 0, bytes.size), names, depth = 0) }

        /** The fields of an object, without its braces: what a partly shredded object keeps apart. Null for another value. */
        fun variantFields(bytes: ByteArray, names: Names, limit: Int): String? {
            if (bytes.isEmpty() || bytes[0].toInt() and 3 != 2) return null
            return text(limit) { objectFields(Cursor(bytes, 0, bytes.size), names, depth = 0) }
        }

        /** IEEE 754 decimal128 with a binary coefficient, as BSON has it. */
        private fun decimal128(low: Long, high: Long): String {
            val sign = if (high < 0) "-" else ""
            if (high ushr 58 and 31 == 31L) return "nan"
            if (high ushr 58 and 31 == 30L) return sign + "inf"
            // A coefficient of the second form is larger than the format allows, and counts as zero.
            val isSecond = high ushr 61 and 3 == 3L
            val exponent = ((if (isSecond) high ushr 47 else high ushr 49) and 0x3FFF) - 6176
            val digits = if (isSecond) "0" else (BigInteger.valueOf(high and 0x1_FFFF_FFFF_FFFF).shiftLeft(64) + unsigned(low)).toString()
            if (exponent == 0L || exponent in -200..-1) return ParquetFormat.decimal(digits, high < 0, -exponent)
            return "$sign${digits}E${if (exponent > 0) "+" else ""}$exponent"
        }

        private fun unsigned(value: Long) = BigInteger(java.lang.Long.toUnsignedString(value))
    }
}
