package app.inkpad.parquet

import app.inkpad.parquet.ParquetBuilder.Chunk
import app.inkpad.parquet.ParquetBuilder.Fields
import app.inkpad.parquet.ParquetBuilder.Group
import app.inkpad.parquet.ParquetBuilder.binaries
import app.inkpad.parquet.ParquetBuilder.bytes
import app.inkpad.parquet.ParquetBuilder.column
import app.inkpad.parquet.ParquetBuilder.dataPage
import app.inkpad.parquet.ParquetBuilder.file
import app.inkpad.parquet.ParquetBuilder.group
import app.inkpad.parquet.ParquetBuilder.joined
import app.inkpad.parquet.ParquetBuilder.leaf
import app.inkpad.parquet.ParquetBuilder.levels
import app.inkpad.parquet.ParquetBuilder.little
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** BSON, geometry and variant values inside Parquet columns, as text: the tests of ParquetValuesTests.swift. */
class ParquetValuesTest {
    private fun double(value: Double, big: Boolean = false) = little(value.toRawBits(), 8).also { if (big) it.reverse() }

    // MARK: - BSON

    private fun document(vararg elements: Triple<Int, String, ByteArray>): ByteArray {
        val inside = joined(elements.map { (type, name, value) -> bytes(type) + name.toByteArray() + 0 + value }) + 0
        return little(inside.size + 4, 4) + inside
    }
    private fun string(text: String) = text.toByteArray().let { little(it.size + 1, 4) + it + 0 }
    private fun bson(bytes: ByteArray, limit: Int = 500) = ParquetValues.bson(bytes, 0, bytes.size, limit)

    @Test fun bson() {
        val all = document(
            Triple(0x01, "double", double(1.5)), Triple(0x02, "text", string("a \"b\"\n")),
            Triple(0x03, "in", document(Triple(0x10, "x", little(-1, 4)))),
            Triple(0x04, "list", document(Triple(0x08, "0", bytes(1)), Triple(0x0A, "1", bytes()))),
            Triple(0x05, "bytes", little(2, 4) + bytes(0, 0xAB, 0xCD)), Triple(0x07, "id", ByteArray(12) { (it + 1).toByte() }),
            Triple(0x09, "at", little(1_000, 8)), Triple(0x0B, "re", "a+".toByteArray() + 0 + "i".toByteArray() + 0),
            Triple(0x12, "long", little(1L shl 40, 8)), Triple(0xFF, "min", bytes()), Triple(0x7F, "max", bytes()),
        )
        assertEquals(
            "{\"double\": 1.5, \"text\": \"a \\\"b\\\"\\n\", \"in\": {\"x\": -1}, \"list\": [true, null], \"bytes\": 0xabcd, " +
                "\"id\": 0x0102030405060708090a0b0c, \"at\": 1970-01-01 00:00:01, \"re\": /a+/i, \"long\": 1099511627776, \"min\": MinKey, \"max\": MaxKey}",
            bson(all),
        )
        assertEquals("{}", bson(document()))
        for (cut in 1 until all.size) assertNull(bson(all.copyOf(all.size - cut)))
    }

    @Test fun bsonDecimals() {
        fun decimal(coefficient: Long, exponent: Int, negative: Boolean = false): String? {
            val high = (exponent + 6176L shl 49) or if (negative) Long.MIN_VALUE else 0
            return bson(document(Triple(0x13, "d", little(coefficient, 8) + little(high, 8))))
        }
        assertEquals("{\"d\": 123.45}", decimal(12345, -2))
        assertEquals("{\"d\": -0.005}", decimal(5, -3, negative = true))
        assertEquals("{\"d\": 7}", decimal(7, 0))
        assertEquals("{\"d\": 7E+10}", decimal(7, 10))
        assertEquals("the lower half has no sign", "{\"d\": 18446744073709551615}", decimal(-1, 0))
        assertEquals("{\"d\": -inf}", bson(document(Triple(0x13, "d", little(0, 8) + bytes(0, 0, 0, 0, 0, 0, 0, 0xF8)))))
    }

    // MARK: - Geometry

    private fun shape(kind: Int, data: ByteArray, big: Boolean = false) =
        bytes(if (big) 0 else 1) + little(kind, 4).also { if (big) it.reverse() } + data
    private fun points(vararg numbers: Double) = little(numbers.size / 2, 4) + joined(numbers.map { double(it) })
    private fun wkt(bytes: ByteArray, limit: Int = 200) = ParquetValues.geometry(bytes, 0, bytes.size, limit)

    @Test fun geometries() {
        assertEquals("POINT (34.78 32)", wkt(shape(1, double(34.78) + double(32.0))))
        assertEquals("POINT (34.78 -32)", wkt(shape(1, double(34.78, big = true) + double(-32.0, big = true), big = true)))
        assertEquals("POINT EMPTY", wkt(shape(1, double(Double.NaN) + double(Double.NaN))))
        assertEquals("POINT Z (1 2 3)", wkt(shape(1001, double(1.0) + double(2.0) + double(3.0))))
        assertEquals("POINT ZM (1 2 3 4)", wkt(shape(3001, joined(listOf(1.0, 2.0, 3.0, 4.0).map { double(it) }))))
        assertEquals("PostGIS's form", "POINT (1 2)", wkt(shape(0x2000_0001, little(4326, 4) + double(1.0) + double(2.0))))
        assertEquals("LINESTRING (0 0, 1 1.5)", wkt(shape(2, points(0.0, 0.0, 1.0, 1.5))))
        assertEquals("LINESTRING EMPTY", wkt(shape(2, points())))
        assertEquals(
            "POLYGON ((0 0, 9 0, 0 0), (1 1, 2 1, 1 1))",
            wkt(shape(3, little(2, 4) + points(0.0, 0.0, 9.0, 0.0, 0.0, 0.0) + points(1.0, 1.0, 2.0, 1.0, 1.0, 1.0))),
        )
        val point = shape(1, double(1.0) + double(2.0))
        assertEquals("MULTIPOINT ((1 2), (1 2))", wkt(shape(4, little(2, 4) + point + point)))
        assertEquals(
            "GEOMETRYCOLLECTION (POINT (1 2), LINESTRING (0 0, 1 1))",
            wkt(shape(7, little(2, 4) + point + shape(2, points(0.0, 0.0, 1.0, 1.0)))),
        )
    }

    @Test fun wrongGeometries() {
        assertNull(wkt(bytes()))
        assertNull(wkt(shape(1, double(1.0))))
        assertNull(wkt(shape(9, bytes())))
        assertNull("a count without the points", wkt(shape(2, little(-1, 4))))
        val deep = joined(List(5000) { shape(7, little(1, 4)) })
        assertEquals("endless depth", 201, wkt(deep)?.length)
        assertNull(wkt(deep, limit = 100_000))
        assertEquals(201, wkt(shape(2, little(100_000, 4) + joined(List(200_000) { double(it.toDouble()) })))?.length)
    }

    // MARK: - Variant

    private fun metadata(vararg names: String) =
        bytes(1, names.size) + offsets(names.map { it.toByteArray() }) + joined(names.map { it.toByteArray() })
    private fun offsets(parts: List<ByteArray>) = bytes(*parts.runningFold(0) { end, part -> end + part.size }.toIntArray())
    private fun variantObject(vararg fields: Pair<Int, ByteArray>) =
        bytes(2, fields.size) + bytes(*fields.map { it.first }.toIntArray()) + offsets(fields.map { it.second }) + joined(fields.map { it.second })
    private fun array(vararg items: ByteArray) = bytes(3, items.size) + offsets(items.toList()) + joined(items.toList())
    private fun short(text: String) = bytes(text.length shl 2 or 1) + text.toByteArray()
    private fun variant(bytes: ByteArray, names: ByteArray = metadata(), limit: Int = 500) =
        ParquetValues.Names.of(names)?.let { ParquetValues.variant(bytes, it, limit) }

    @Test fun variantPrimitives() {
        fun value(type: Int, vararg data: ByteArray) = variant(bytes(type shl 2) + joined(data.toList()))
        assertEquals(
            listOf("null", "true", "false", "-1", "-300"), listOf(value(0), value(1), value(2), value(3, bytes(0xFF)), value(4, little(-300, 2))),
        )
        assertEquals("-70000", value(5, little(-70_000, 4)))
        assertEquals("1125899906842624", value(6, little(1L shl 50, 8)))
        assertEquals("2.5", value(7, double(2.5)))
        assertEquals("-12.34", value(8, bytes(2), little(-1234, 4)))
        assertEquals("99", value(9, bytes(0), little(99, 8)))
        assertEquals("1.500", value(10, bytes(3), little(1500, 8), little(0, 8)))
        assertEquals("2026-12-31", value(11, little(20_818, 4)))
        assertEquals("1970-01-01 00:00:01 UTC", value(12, little(1_000_000, 8)))
        assertEquals("1970-01-01 00:00:01", value(13, little(1_000_000, 8)))
        assertEquals("0.5", value(14, little(0.5f.toRawBits(), 4)))
        assertEquals("0x0102", value(15, little(2, 4), bytes(1, 2)))
        assertEquals("\"hi\"", value(16, little(2, 4), "hi".toByteArray()))
        assertEquals("01:00:00", value(17, little(3_600_000_000, 8)))
        assertEquals("1970-01-01 00:00:00 UTC", value(18, little(0, 8)))
        assertEquals("1970-01-01 00:00:00.000000001", value(19, little(1, 8)))
        assertEquals("00010203-0405-0607-0809-0a0b0c0d0e0f", value(20, ByteArray(16) { it.toByte() }))
        assertNull(value(21))
        assertNull(value(6, bytes(1)))
    }

    @Test fun variantObjectsAndArrays() {
        val value = variantObject(1 to array(short("x"), bytes(0), variantObject()), 0 to bytes(3 shl 2, 7))
        assertEquals("{\"a\": [\"x\", null, {}], \"b\": 7}", variant(value, metadata("b", "a")))
        assertNull("a name that isn't there", variant(value, metadata("b")))
        assertNull("a later version", ParquetValues.Names.of(bytes(2, 0, 0)))
        assertNull(ParquetValues.Names.of(bytes()))
        assertEquals("[]", variant(array()))
    }

    /** Each level names the next one 250 times: written out, more characters than there are atoms. */
    @Test fun variantThatLeadsToTheSamePlaceAgainAndAgain() {
        val level = bytes(3 or (1 shl 2), 250) + ByteArray(251 * 2)
        assertEquals(201, variant(joined(List(30) { level }) + 0, limit = 200)?.length)
        assertNull("endless depth", variant(joined(List(5000) { bytes(3, 1, 0, 1) }) + 0))
    }

    @Test fun damagedValuesNeverCrash() {
        val random = java.util.Random(31_122_026)
        val value = variantObject(1 to array(short("x"), bytes(0)), 0 to bytes(3 shl 2, 7))
        val names = metadata("b", "a")
        val samples = listOf<Pair<ByteArray, (ByteArray) -> String?>>(
            document(Triple(0x03, "in", document(Triple(0x02, "x", string("abc")))), Triple(0x13, "d", little(1, 8) + little(5, 8))) to { bson(it, 50) },
            shape(7, little(2, 4) + shape(2, points(0.0, 0.0, 1.0, 1.0)) + shape(1, double(1.0) + double(2.0))) to { wkt(it, 50) },
            value to { variant(it, names, 50) },
            names to { variant(variantObject(1 to bytes(0)), it, 50) },
        )
        for ((original, read) in samples) {
            assertNotNull(read(original))
            repeat(20_000) {
                val bytes = original.copyOf()
                repeat(1 + random.nextInt(4)) { bytes[random.nextInt(bytes.size)] = random.nextInt(256).toByte() }
                read(bytes)
            }
        }
    }

    // MARK: - In a file

    private fun logical(kind: Int) = Fields(kind to Fields())
    private fun shown(file: ByteArray) = checkNotNull(ParquetTable.text(BytesSource(file), "t"))
    private fun rows(file: ByteArray) = ParquetBuilder.rows(shown(file))

    @Test fun columnsOfThem() {
        val point = shape(1, double(1.0) + double(2.0))
        fun text(type: ParquetBuilder.Value, value: ByteArray) = rows(column(type, binaries(value), 1)).single()
        assertEquals("{\"x\": 1}", text(leaf("v", 6, converted = 20), document(Triple(0x10, "x", little(1, 4)))))
        assertEquals("POINT (1 2)", text(leaf("v", 6, logical = logical(17)), point))
        assertEquals("POINT (1 2)", text(leaf("v", 6, logical = logical(18)), point))
        assertEquals("wrong ones are shown as they are", "0x0909", text(leaf("v", 6, logical = logical(17)), bytes(9, 9)))
    }

    private fun variantGroup(children: Int) = group("v", children, 1, logical = logical(16))
    private fun chunk(definitions: List<Int>, width: Int, data: ByteArray, repetitions: List<Int>? = null) =
        Chunk(dataPage((repetitions?.let { levels(it, 1) } ?: bytes()) + levels(definitions, width) + data, definitions.size), definitions.size)

    @Test fun variantColumn() {
        val types = listOf(group("schema", 1), variantGroup(2), leaf("metadata", 6), leaf("value", 6))
        val file = file(
            types,
            Group(
                3, chunk(listOf(1, 0, 1), 1, binaries(metadata("a"), metadata())),
                chunk(listOf(1, 0, 1), 1, binaries(variantObject(0 to short("x")), bytes(3 shl 2, 5))),
            ),
        )
        assertEquals(listOf("{\"a\": \"x\"}", "null", "5"), rows(file))
        assertTrue("v       variant\n" in shown(file))
        val long = short("x").copyOf(ParquetFormat.MAXIMUM_RAW + 1)
        val one = file(types, Group(1, chunk(listOf(1), 1, binaries(metadata())), chunk(listOf(1), 1, binaries(long))))
        assertEquals("a longer one isn't shown", listOf("…"), rows(one))
    }

    /** Shredded: numbers in a column of their own, other values in `value`. */
    @Test fun shreddedVariant() {
        val value = leaf("value", 6, 1)
        val typed = leaf("typed_value", 2, 1)
        val shredded = listOf(group("schema", 1), variantGroup(3), leaf("metadata", 6), value)
        val numbers = file(
            shredded + typed,
            Group(
                3, chunk(listOf(1, 1, 1), 1, binaries(metadata(), metadata(), metadata())), chunk(listOf(1, 2, 1), 2, binaries(short("x"))),
                chunk(listOf(2, 1, 1), 2, little(42, 8)),
            ),
        )
        assertEquals(listOf("42", "\"x\"", "null"), rows(numbers))

        // {a: 1, b: "x"} with a column for `a`; {b: "x"}; {a: "text"}.
        val rest = variantObject(0 to short("x"))
        val objects = file(
            shredded + listOf(group("typed_value", 1, 1), group("a", 2), value, typed),
            Group(
                3, chunk(listOf(1, 1, 1), 1, binaries(metadata("b"), metadata("b"), metadata())), chunk(listOf(2, 2, 1), 2, binaries(rest, rest)),
                chunk(listOf(2, 2, 3), 2, binaries(short("text"))), chunk(listOf(3, 2, 2), 2, little(1, 8)),
            ),
        )
        assertEquals(listOf("{\"a\": 1, \"b\": \"x\"}", "{\"b\": \"x\"}", "{\"a\": \"text\"}"), rows(objects))

        // [1, "x"]
        val list = file(
            shredded + listOf(group("typed_value", 1, 1, converted = 3), group("list", 1, 2), group("element", 2), value, typed),
            Group(
                1, chunk(listOf(1), 1, binaries(metadata())), chunk(listOf(1), 2, bytes()), chunk(listOf(3, 4), 3, binaries(short("x")), listOf(0, 1)),
                chunk(listOf(4, 3), 3, little(1, 8), listOf(0, 1)),
            ),
        )
        assertEquals(listOf("[1, \"x\"]"), rows(list))
    }
}
