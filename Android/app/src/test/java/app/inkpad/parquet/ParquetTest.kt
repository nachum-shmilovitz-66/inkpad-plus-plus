package app.inkpad.parquet

import app.inkpad.parquet.ParquetBuilder.Bool
import app.inkpad.parquet.ParquetBuilder.Chunk
import app.inkpad.parquet.ParquetBuilder.Fields
import app.inkpad.parquet.ParquetBuilder.Group
import app.inkpad.parquet.ParquetBuilder.Num
import app.inkpad.parquet.ParquetBuilder.bytes
import app.inkpad.parquet.ParquetBuilder.column
import app.inkpad.parquet.ParquetBuilder.dataPage
import app.inkpad.parquet.ParquetBuilder.dataPageV2
import app.inkpad.parquet.ParquetBuilder.dictionaryPage
import app.inkpad.parquet.ParquetBuilder.file
import app.inkpad.parquet.ParquetBuilder.group
import app.inkpad.parquet.ParquetBuilder.leaf
import app.inkpad.parquet.ParquetBuilder.levels
import app.inkpad.parquet.ParquetBuilder.little
import app.inkpad.parquet.ParquetBuilder.numbers
import app.inkpad.parquet.ParquetBuilder.packed
import app.inkpad.parquet.ParquetBuilder.people
import app.inkpad.parquet.ParquetBuilder.texts
import app.inkpad.parquet.ParquetBuilder.varint
import app.inkpad.parquet.ParquetBuilder.zigzag
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.time.LocalDate
import java.util.Collections
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** The same tests as ParquetTests.swift, and what is Kotlin's own: the texts of numbers, and the caller's step. */
class ParquetTest {
    private fun text(bytes: ByteArray, limits: ParquetLimits = ParquetLimits()) = checkNotNull(ParquetTable.text(BytesSource(bytes), "t.parquet", limits))
    private fun rows(bytes: ByteArray, limits: ParquetLimits = ParquetLimits()) = ParquetBuilder.rows(text(bytes, limits))
    private fun problem(bytes: ByteArray, limits: ParquetLimits = ParquetLimits()): String =
        text(bytes, limits).lines().first { "can't be shown" in it }.substringAfter("shown: ").dropLast(1)
    private fun refused(bytes: ByteArray): ParquetException = assertThrows(ParquetException::class.java) { text(bytes) }

    private val schema = group("schema", 1)

    // MARK: - The text

    @Test fun theWholeText() = assertEquals(
        """
        t.parquet: a Parquet file, shown as text. It can't be edited here.

        Rows:         3
        Columns:      2
        Row groups:   1
        Compression:  none
        Written by:   tests

        Column  Type
        ------  ----
        id      int64
        name    text

          id  name
        ----  ----
           7  Dana
           8  null
        1200  שלום

        """.trimIndent(),
        text(people),
    )

    @Test fun aLongFileShowsItsFirstRowsAndSaysSo() {
        val group = Group(1000, Chunk(dataPage(numbers(4, *IntArray(1000) { it }), 1000), 1000))
        val file = file(listOf(schema, leaf("n", 1)), List(1234) { group })
        val shown = text(file, ParquetLimits(rows = 1500))
        assertTrue(shown.take(300), "Rows:         1,234,000, the first 1,500 are shown\n" in shown)
        assertTrue("Row groups:   1,234\n" in shown)
        assertEquals(1500, ParquetBuilder.rows(shown).size)
        assertEquals("row 500 of the second group", "499", ParquetBuilder.rows(shown).last())
    }

    @Test fun manyColumnsAreCutAtTheLimit() {
        val file = file(listOf(group("schema", 30)) + List(30) { leaf("c$it", 1) }, Group(1, *Array(30) { Chunk(dataPage(little(5, 4), 1), 1) }))
        assertTrue("Columns:      30, the first 4 are shown\n" in text(file, ParquetLimits(columns = 4)))
        assertEquals(listOf("5   5   5   5"), rows(file, ParquetLimits(columns = 4)))
    }

    @Test fun paddingCannotMakeTheTextEndless() {
        val file = column(leaf("s", 6, converted = 0), texts("x".repeat(150), *Array(99) { "a" }), 100)
        assertEquals(10, rows(file, ParquetLimits(text = 1530)).size)
        assertTrue("100, the first 10 are shown" in text(file, ParquetLimits(text = 1530)))
    }

    @Test fun anEmptyTableAndOneWithoutColumns() {
        assertEquals(emptyList<String>(), rows(file(listOf(schema, leaf("n", 1)))))
        assertTrue("Columns:      0\n" in text(file(listOf(group("schema", 0)))))
    }

    @Test fun textsStayOnTheirLineAndInTheirCell() {
        val shown = rows(column(leaf("s", 6, converted = 0), texts("a\nb\tc\r", "\u202Eabc", "é".repeat(300), "漢字", "\u0001"), 5))
        assertEquals(listOf("a\\nb\\tc\\r", "\\u{202e}abc", "é".repeat(200) + "…", "漢字", "\\u{1}"), shown)
        assertEquals(4, ParquetTable.width("漢字"))
        assertEquals(5, ParquetTable.width("e\u0301שלום"))
        assertEquals("two halves are one character", 2, ParquetTable.width("🙂"))
        assertEquals("🙂🙂…", ParquetFormat.clean("🙂🙂🙂", 2))
    }

    /** As Swift does it (and Unicode recommends): the longest beginning of a character becomes one replacement. */
    @Test fun wrongUtf8() {
        fun decoded(vararg values: Int) = bytes(*values).let { ParquetFormat.decode(it, 0, it.size) }
        assertEquals("a\uFFFDb", decoded(0x61, 0xFF, 0x62))
        assertEquals("\uFFFDx", decoded(0xE2, 0x82, 0x78))
        assertEquals("\uFFFD", decoded(0xF0, 0x9F, 0x99))
        assertEquals("a surrogate", "\uFFFD\uFFFD\uFFFD", decoded(0xED, 0xA0, 0x80))
        assertEquals("longer than it needs to be", "\uFFFD\uFFFD", decoded(0xC0, 0x80))
        assertEquals("\uFFFD\uFFFD\uFFFD\uFFFD", decoded(0xF4, 0x90, 0x80, 0x80))
        for (text in listOf("שלום × café 🙂", "\uD7FF\uE000\uFFFF", "\u0000\u007F\u0080\u07FF\u0800")) {
            assertEquals(text, text.toByteArray().let { ParquetFormat.decode(it, 0, it.size) })
        }
    }

    // MARK: - Types

    private fun value(leaf: ParquetBuilder.Value, bytes: ByteArray) = rows(column(leaf, bytes, 1)).first()

    @Test fun numbersAsText() {
        assertEquals("-5", value(leaf("v", 1), little(-5, 4)))
        assertEquals("4294967295", value(leaf("v", 1, converted = 13), little(-1, 4)))
        assertEquals("18446744073709551615", value(leaf("v", 2, converted = 14), little(-1, 8)))
        assertEquals("1.5", value(leaf("v", 4), little(1.5f.toRawBits(), 4)))
        assertEquals("-0.1", value(leaf("v", 5), little((-0.1).toRawBits(), 8)))
        assertEquals("true", value(leaf("v", 0), bytes(1)))
        val half = Fields(15 to Fields())
        assertEquals("-2.5", value(leaf("v", 7, length = 2, logical = half), bytes(0x00, 0xC1)))
        assertEquals("5.9604645e-08", value(leaf("v", 7, length = 2, logical = half), bytes(0x01, 0x00)))
        assertEquals("inf", value(leaf("v", 7, length = 2, logical = half), bytes(0x00, 0x7C)))
        assertEquals("nan", value(leaf("v", 7, length = 2, logical = half), bytes(0x01, 0x7C)))
    }

    /** What Swift prints. */
    @Test fun doublesAreWrittenAsInSwift() {
        val doubles = listOf(
            0.0 to "0.0", -0.0 to "-0.0", 1.0 to "1.0", 100.0 to "100.0", 0.1 to "0.1", -12.75 to "-12.75", 0.0001 to "0.0001", 0.00001 to "1e-05",
            0.00012345 to "0.00012345", 1e15 to "1000000000000000.0", 9007199254740992.0 to "9007199254740992.0",
            9007199254740994.0 to "9.007199254740994e+15", 1e16 to "1e+16", 1.8014398509481984e16 to "1.8014398509481984e+16",
            123456789012345680.0 to "1.2345678901234568e+17", 5e-324 to "5e-324", 2e-323 to "2e-323", 2e-3 to "0.002", 1e23 to "1e+23",
            2.2250738585072014e-308 to "2.2250738585072014e-308", 1.7976931348623157e308 to "1.7976931348623157e+308", 1.5e100 to "1.5e+100",
            9.5367431640625e-07 to "9.5367431640625e-07", Double.NaN to "nan", Double.POSITIVE_INFINITY to "inf", Double.NEGATIVE_INFINITY to "-inf",
        )
        for ((value, text) in doubles) assertEquals(text, ShortestDecimal.text(value))
        val floats = listOf(
            0.1f to "0.1", 16777216f to "16777216.0", 16777218f to "1.6777218e+07", 33554432f to "3.3554432e+07", 1e8f to "1e+08", 1e-5f to "1e-05",
            Float.MIN_VALUE to "1e-45", Float.MAX_VALUE to "3.4028235e+38", 8.5899346e9f to "8.589935e+09", Float.NaN to "nan",
        )
        for ((value, text) in floats) assertEquals(text, ShortestDecimal.text(value))
    }

    @Test fun digitsLeadBackToTheirNumberAndNoneIsLeftOver() {
        val random = java.util.Random(23)
        repeat(100_000) {
            val double = Double.fromBits(random.nextLong())
            if (!double.isNaN()) assertEquals(double, ShortestDecimal.text(double).replace("inf", "Infinity").toDouble(), 0.0)
            val float = Float.fromBits(random.nextInt())
            if (!float.isNaN()) assertEquals(float, ShortestDecimal.text(float).replace("inf", "Infinity").toFloat(), 0f)
            val short = random.nextInt(1_000_000) / 1000.0
            assertEquals(short.toString().length, ShortestDecimal.text(short).length)
        }
    }

    @Test fun decimals() {
        assertEquals("-0.05", value(leaf("v", 1, converted = 5, scale = 2, precision = 9), little(-5, 4)))
        assertEquals("1234.567", value(leaf("v", 2, converted = 5, scale = 3, precision = 18), little(1_234_567, 8)))
        assertEquals("-9223372036854775808", value(leaf("v", 2, converted = 5), little(Long.MIN_VALUE, 8)))
        assertEquals("-200", value(leaf("v", 7, converted = 5, length = 3, scale = 0, precision = 5), bytes(0xFF, 0xFF, 0x38)))
        // The largest and the smallest 16-byte numbers.
        val type = leaf("v", 7, converted = 5, length = 16, scale = 10, precision = 38)
        assertEquals("17014118346046923173168730371.5884105727", value(type, bytes(0x7F) + ByteArray(15) { -1 }))
        assertEquals("-17014118346046923173168730371.5884105728", value(type, bytes(0x80) + ByteArray(15)))
        assertEquals("0.0000000000", value(type, ByteArray(16)))
    }

    @Test fun datesAndTimes() {
        assertEquals("1970-01-01", ParquetFormat.date(0))
        assertEquals("1969-12-31", ParquetFormat.date(-1))
        assertEquals("2000-02-29", ParquetFormat.date(11_016))
        assertEquals("2026-12-31", ParquetFormat.date(20_818))
        assertEquals("-0001-12-31", ParquetFormat.date(-719_529))
        assertEquals("no overflow", "${Long.MAX_VALUE} days", ParquetFormat.date(Long.MAX_VALUE))
        assertEquals("${Long.MIN_VALUE} days", ParquetFormat.date(Long.MIN_VALUE))
        assertEquals("2026-12-31", value(leaf("v", 1, converted = 6), little(20_818, 4)))
        assertEquals("1969-12-31 23:59:59.999", value(leaf("v", 2, converted = 9), little(-1, 8)))
        assertEquals("1970-01-01 00:00:01.500", value(leaf("v", 2, converted = 10), little(1_500_000, 8)))
        assertEquals("13:51:00", value(leaf("v", 1, converted = 7), little(49_860_000, 4)))
        val nanos = Fields(8 to Fields(1 to Bool(false), 2 to Fields(3 to Fields())))
        assertEquals("1970-01-01 00:00:01.000000001", value(leaf("v", 2, logical = nanos), little(1_000_000_001, 8)))
        assertEquals("1677-09-21 00:12:43.145224192", value(leaf("v", 2, logical = nanos), little(Long.MIN_VALUE, 8)))
        assertEquals("1970-01-02 01:00:00", value(leaf("v", 3), little(3_600_000_000_000, 8) + little(2_440_589, 4)))
    }

    @Test fun everyDayOfManyYearsMatchesJava() {
        for (day in -40_000L..120_000 step 7) assertEquals(LocalDate.ofEpochDay(day).toString(), ParquetFormat.date(day))
    }

    @Test fun binaries() {
        assertEquals("older programs don't say that it is text", "plain text", value(leaf("v", 6), texts("plain text")))
        assertEquals("0x00ff10", value(leaf("v", 6), little(3, 4) + bytes(0, 255, 16)))
        assertEquals("0x01ab", value(leaf("v", 7, length = 2), bytes(1, 171)))
        assertEquals("00010203-0405-0607-0809-0a0b0c0d0e0f", value(leaf("v", 7, length = 16, logical = Fields(14 to Fields())), ByteArray(16) { it.toByte() }))
        assertEquals("1 months 2 days 3 ms", value(leaf("v", 7, converted = 21, length = 12), numbers(4, 1, 2, 3)))
    }

    // MARK: - Encodings

    @Test fun dictionaryWithBothKindsOfRuns() {
        val indexes = bytes(2) + varint(3 shl 1) + 1 + packed(listOf(0, 1, 2, 2), 2)
        val pages = listOf(dictionaryPage(texts("a", "b", "c"), 3), dataPage(indexes, 7, encoding = 8))
        assertEquals(listOf("b", "b", "b", "a", "b", "c", "c"), rows(file(listOf(schema, leaf("s", 6, converted = 0)), Group(7, Chunk(pages, 7)))))
    }

    /** The format description's own example: 7, 5, 3, 1, 2, 3, 4, 5. */
    @Test fun deltaBinaryPacked() {
        val deltas = listOf(0, 0, 0, 3, 3, 3, 3) + List(25) { 0 }
        val data = varint(128) + varint(4) + varint(8) + zigzag(7) + zigzag(-2) + bytes(2, 0, 0, 0) + packed(deltas, 2).drop(1)
        assertEquals(listOf("7", "5", "3", "1", "2", "3", "4", "5"), rows(column(leaf("n", 1), data, 8, encoding = 5)))
        // Numbers that wrap around in 32 bits.
        val wide = varint(128) + varint(4) + varint(2) + zigzag(Int.MAX_VALUE.toLong()) + zigzag(1) + bytes(0, 0, 0, 0)
        assertEquals(listOf("2147483647", "-2147483648"), rows(column(leaf("n", 1), wide, 2, encoding = 5)))
    }

    private fun lengths(vararg values: Int): ByteArray {
        val steps = values.toList().zipWithNext { a, b -> b - a }
        val smallest = steps.min()
        return varint(128) + varint(4) + varint(values.size.toLong()) + zigzag(values[0].toLong()) + zigzag(smallest.toLong()) + bytes(5, 0, 0, 0) +
            packed(steps.map { it - smallest } + List(32 - steps.size) { 0 }, 5).drop(1)
    }

    @Test fun deltaByteArrays() {
        val type = leaf("s", 6, converted = 0)
        val own = lengths(5, 5, 6, 6) + "HelloWorldFoobarABCDEF".toByteArray()
        assertEquals(listOf("Hello", "World", "Foobar", "ABCDEF"), rows(column(type, own, 4, encoding = 6)))
        val shared = lengths(0, 2, 1, 3) + lengths(4, 1, 5, 1) + "axisebabylny".toByteArray()
        assertEquals(listOf("axis", "axe", "ababyl"), rows(column(type, shared, 4, encoding = 7)).take(3))
    }

    /** Only a damaged file has them. */
    @Test fun numbersAndBytesInOneColumn() {
        val type = leaf("n", 1)
        val own = dataPage(lengths(5, 3) + "Hello".toByteArray() + bytes(0, 1, 2), 2, encoding = 6)
        val number = dataPage(little(41, 4), 1)
        assertEquals(listOf("41", "0x48656c6c6f", "0x000102", "41"), rows(file(listOf(schema, type), Group(4, Chunk(listOf(number, own, number), 4)))))
    }

    @Test fun byteStreamSplit() {
        val values = listOf(1.5f, -2f, 1000f).map { little(it.toRawBits(), 4) }
        val split = ByteArray(12) { values[it % 3][it / 3] }
        assertEquals(listOf("1.5", "-2.0", "1000.0"), rows(column(leaf("f", 4), split, 3, encoding = 9)))
    }

    @Test fun booleansAsRuns() =
        assertEquals(listOf("true", "false", "true"), rows(column(leaf("b", 0), levels(listOf(1, 0, 1), 1), 3, encoding = 3)))

    @Test fun theOldestLevelEncoding() {
        // Bits from the highest down: 1, 0, 1.
        val page = dataPage(bytes(0b1010_0000) + numbers(4, 4, 6), 3, levelEncoding = 4)
        assertEquals(listOf("4", "null", "6"), rows(file(listOf(schema, leaf("n", 1, 1)), Group(3, Chunk(page, 3)))))
    }

    // MARK: - Compression and pages

    @Test fun compressedPagesOfBothVersions() {
        val plain = numbers(4, 41, 42)
        val optional = listOf(schema, leaf("n", 1, 1))
        for ((codec, packed) in listOf(1 to bytes(8, 7 shl 2) + plain, 7 to bytes(0x80) + plain)) {
            val one = dataPage(packed, 2, size = 8)
            val two = dataPageV2(packed, 3, definitions = packed(listOf(1, 0, 1), 1), size = 8)
            val stored = dataPageV2(plain, 2, definitions = packed(listOf(1, 1), 1), isPacked = false)
            assertEquals(listOf("41", "42"), rows(file(listOf(schema, leaf("n", 1)), Group(2, Chunk(one, 2, codec)))))
            assertEquals(listOf("41", "null", "42", "41", "42"), rows(file(optional, Group(5, Chunk(listOf(two, stored), 5, codec)))))
        }
    }

    @Test fun aColumnThatCannotBeReadLeavesTheOthers() {
        val page = dataPage(little(1, 4), 1)
        val file = file(listOf(group("schema", 2), leaf("a", 1), leaf("b", 1)), Group(1, Chunk(page, 1), Chunk(page, 1, codec = 9)))
        assertEquals(listOf("1  ?"), rows(file))
        assertEquals("its kind of compression isn't supported", problem(file))
        assertTrue("Compression:  none, unknown\n" in text(file))
    }

    // MARK: - Nested columns

    /** Repetition and definition levels with their widths, and the values. */
    private class Nested(val repetitions: List<Int>, val definitions: List<Int>, val width: Pair<Int, Int>, val data: ByteArray)

    private fun nested(types: List<ParquetBuilder.Value>, count: Int, vararg columns: Nested): List<String> {
        val chunks = columns.map { c ->
            val levels = (if (c.width.first > 0) levels(c.repetitions, c.width.first) else ByteArray(0)) + levels(c.definitions, c.width.second)
            Chunk(dataPage(levels + c.data, c.definitions.size), c.definitions.size)
        }
        return rows(file(listOf(schema) + types, Group(count.toLong(), chunks)))
    }

    @Test fun lists() {
        // [1, null], null, [], [3]
        val list = listOf(group("l", 1, 1, converted = 3), group("list", 1, 2), leaf("element", 1, 1))
        assertEquals(
            listOf("[1, null]", "null", "[]", "[3]"),
            nested(list, 4, Nested(listOf(0, 1, 0, 0, 0), listOf(3, 2, 0, 1, 3), 1 to 2, numbers(4, 1, 3))),
        )
        // Files of older programs repeat the element itself, or have no list around it at all.
        val old = listOf(group("l", 1, 1, converted = 3), leaf("array", 1, 2))
        assertEquals(listOf("[1, 2]"), nested(old, 1, Nested(listOf(0, 1), listOf(2, 2), 1 to 2, numbers(4, 1, 2))))
        assertEquals(listOf("[1, 2]", "[]"), nested(listOf(leaf("l", 1, 2)), 2, Nested(listOf(0, 1, 0), listOf(1, 1, 0), 1 to 1, numbers(4, 1, 2))))
    }

    @Test fun listsOfLists() {
        val list = listOf(
            group("l", 1, 1, converted = 3), group("list", 1, 2), group("element", 1, 1, converted = 3), group("list", 1, 2),
            leaf("element", 6, 0, converted = 0),
        )
        // [["a", "b"], []], [["c"]]
        assertEquals(
            listOf("[[\"a\", \"b\"], []]", "[[\"c\"]]"),
            nested(list, 2, Nested(listOf(0, 2, 1, 0), listOf(4, 4, 3, 4), 2 to 3, texts("a", "b", "c"))),
        )
    }

    @Test fun structsAndMaps() {
        val person = listOf(group("p", 2, 1), leaf("name", 6, 1, converted = 0), leaf("age", 1))
        assertEquals(
            listOf("{name: \"Da\\\"na\", age: 30}", "{name: null, age: 40}", "null"),
            nested(
                person, 3, Nested(emptyList(), listOf(2, 1, 0), 0 to 2, texts("Da\"na")), Nested(emptyList(), listOf(1, 1, 0), 0 to 1, numbers(4, 30, 40)),
            ),
        )
        val map = listOf(group("m", 1, 1, converted = 1), group("key_value", 2, 2), leaf("key", 6, converted = 0), leaf("value", 1, 1))
        assertEquals(
            listOf("{\"a\": 1, \"b\": null}", "{}"),
            nested(
                map, 2, Nested(listOf(0, 1, 0), listOf(2, 2, 1), 1 to 2, texts("a", "b")), Nested(listOf(0, 1, 0), listOf(3, 2, 1), 1 to 2, little(1, 4)),
            ),
        )
    }

    @Test fun typeNamesOfNestedColumns() {
        val types = listOf(
            group("schema", 3), group("l", 1, 1, converted = 3), group("list", 1, 2), leaf("element", 1, 1),
            group("m", 1, 1, converted = 1), group("key_value", 2, 2), leaf("key", 6, converted = 0), leaf("value", 5, 1),
            group("s", 2, 1), leaf("a", 0), leaf("b", 2, 2),
        )
        val shown = text(file(types, Group(0, *Array(5) { Chunk(emptyList(), 0) })))
        for (type in listOf("l       list<int32>", "m       map<text, double>", "s       struct<a: boolean, b: list<int64>>")) {
            assertTrue(shown, "$type\n" in shown)
        }
    }

    @Test fun aVeryLongListIsCutAndAManyValuedColumnShowsFewerRows() {
        val count = 5000
        val data = levels(List(count) { if (it % 1000 == 0) 0 else 1 }, 1) + levels(List(count) { 1 }, 1) + numbers(4, *IntArray(count) { it })
        val file = file(listOf(schema, leaf("l", 1, 2)), Group(5, Chunk(dataPage(data, count), count)))
        val shown = rows(file)
        assertEquals(5, shown.size)
        assertTrue(shown[1], shown[1].startsWith("[1000, 1001, ") && shown[1].endsWith("…") && shown[1].length == 201)
        assertEquals("the fourth row was cut off", 3, rows(file, ParquetLimits(entries = 3500)).size)
        assertEquals("its first row is too large", problem(file, ParquetLimits(entries = 500)))
    }

    // MARK: - Files that aren't Parquet, or are broken

    @Test fun onlyTheMarksDecide() {
        fun shown(bytes: ByteArray) = ParquetTable.text(BytesSource(bytes), "data.bin")
        assertNotNull("whatever its name", shown(people))
        assertNull(shown("hello".toByteArray()))
        assertNull(shown("PAR1 is the mark of Parquet".toByteArray()))
        assertNull("a text that has both marks is still a text", shown("PAR1 begins and ends a file: PAR1".toByteArray()))
        assertNull(shown(ByteArray(0)))
    }

    @Test fun aFileIsReadThroughItsChannel() {
        val file = File.createTempFile("parquet", null)
        try {
            file.writeBytes(people)
            RandomAccessFile(file, "rw").use {
                assertEquals(text(people), ParquetTable.text(ChannelSource(it.channel), "t.parquet"))
                val source = ChannelSource(it.channel)
                it.setLength(people.size - 20L)
                assertEquals("damaged: the file became shorter", assertThrows(ParquetException.Damaged::class.java) { ParquetTable.text(source, "t") }.reason)
                val closed = ChannelSource(it.channel)
                it.close()
                assertThrows(IOException::class.java) { ParquetTable.text(closed, "t") }
            }
        } finally {
            file.delete()
        }
    }

    @Test fun encryptedFilesAreNamedAsSuch() {
        assertTrue(refused("PARE".toByteArray() + ByteArray(40) { -56 } + "PARE".toByteArray()) is ParquetException.Encrypted)
    }

    @Test fun everyCutOffFooterIsRefusedNotTrusted() {
        val end = people.takeLast(8).toByteArray()
        val body = people.copyOf(people.size - 8)
        for (cut in 1 until 200) {
            try {
                assertFalse(text(body.copyOf(body.size - cut) + end).isEmpty())
            } catch (_: ParquetException) {
                // Refused.
            }
        }
        for (size in listOf(0L, 1L, 1L shl 20, 0xFFFF_FFFFL)) refused(body + little(size, 4) + "PAR1".toByteArray())
    }

    @Test fun hostileNumbers() {
        val page = dataPage(little(1, 4), 1)
        fun n(vararg groups: Group, rows: Long = 1) = file(listOf(schema, leaf("n", 1)), groups.toList(), rows)
        // More rows than there are.
        assertEquals(listOf("1"), rows(n(Group(1, Chunk(page, 1)), rows = Long.MAX_VALUE)))
        val many = 1L shl 40
        assertEquals("damaged: the column ends early", problem(n(Group(many, listOf(Chunk(listOf(page), many))), rows = many)))
        refused(n(Group(-1), rows = 5))
        refused(n(rows = -5))
        // Pages that claim to be larger than they are, or than anything.
        val claimed = listOf(
            dataPage(little(1, 4), 1 shl 30), dataPage(little(1, 4), 1, encoding = 77), dataPage(ByteArray(0), 1), dataPageV2(little(1, 4), 1, size = -1),
            dictionaryPage(ByteArray(0), 1 shl 30),
        )
        for (one in claimed) assertFalse(problem(n(Group(5, Chunk(one, 5)), rows = 5)).isEmpty())
        assertEquals("damaged: a page", problem(n(Group(1, Chunk(dataPage(bytes(1), 1, size = many), 1, codec = 6)))))
        assertEquals("a page of the column is too large", problem(n(Group(1, Chunk(dataPage(bytes(1), 1, size = 1L shl 30), 1, codec = 6)))))
        // A schema that claims children it doesn't have, or endless depth.
        refused(file(listOf(group("schema", 5), leaf("n", 1))))
        refused(file(listOf(schema) + List(5000) { group("g$it", 1) } + leaf("n", 1)))
        refused(file(listOf(schema, group("g", 0))))
    }

    @Test fun levelLengthsThatOverflow() {
        val header = Fields(
            1 to Num(3), 2 to Num(8), 3 to Num(8), 8 to Fields(1 to Num(1), 4 to Num(0), 5 to Num(Long.MAX_VALUE), 6 to Num(Long.MAX_VALUE)),
        ).bytes
        assertEquals("damaged: a page", problem(file(listOf(schema, leaf("n", 2)), Group(1, Chunk(header + little(1, 8), 1)))))
    }

    @Test fun aColumnThatTakesTooLongIsGivenUp() =
        assertEquals("reading it takes too long", problem(people, ParquetLimits(seconds = -1.0)))

    /** Thousands of damaged copies: each is shown or refused, and none throws anything else. */
    @Test fun damagedFilesNeverCrash() {
        assertEquals(listOf("[\"ab\", null]  3", "[\"c\"]         4"), rows(ParquetBuilder.list))
        val random = java.util.Random(20_261_231)
        for (original in listOf(people, ParquetBuilder.list)) {
            repeat(4000) {
                val bytes = original.copyOf()
                repeat(1 + random.nextInt(4)) { bytes[random.nextInt(bytes.size)] = random.nextInt(256).toByte() }
                try {
                    ParquetTable.text(BytesSource(bytes), "t", ParquetLimits(seconds = 2.0))
                } catch (_: ParquetException) {
                    // Refused.
                }
            }
        }
    }

    // MARK: - The caller's step

    private val wide = file(
        listOf(group("schema", 40)) + List(40) { leaf("c$it", 1) },
        Group(200, *Array(40) { column -> Chunk(List(200) { dataPage(little(column, 4), 1) }, 200) }),
    )

    @Test fun whatTheStepThrowsComesOutAsItIs() {
        val steps = AtomicInteger()
        val threads = Collections.synchronizedSet(HashSet<Thread>())
        assertNotNull(ParquetTable.text(BytesSource(wide), "t") { steps.incrementAndGet(); threads += Thread.currentThread() })
        assertTrue("before every page", steps.get() > 8000)
        assertTrue(threads.size in 1..4)
        for (stopped in listOf(IOException("no answer"), CancellationException(), OutOfMemoryError())) {
            for (last in listOf(1, 3, 6, 2500)) {
                val count = AtomicInteger()
                val step = { if (count.incrementAndGet() >= last) throw stopped }
                val thrown = assertThrows(stopped.javaClass) { ParquetTable.text(BytesSource(wide), "t", step = step) }
                assertSame(stopped, thrown)
                assertTrue("the other threads stop too", count.get() < last + 8)
            }
        }
        for (thread in threads) if (thread != Thread.currentThread()) thread.join(5000).also { assertFalse(thread.isAlive) }
    }

    @Test fun aReadThatFailsComesOutAsItIs() {
        val failing = object : ParquetSource {
            override val size = wide.size.toLong()
            override fun read(offset: Long, count: Int): ByteArray =
                if (offset in 5000..100_000) throw IOException("gone") else BytesSource(wide).read(offset, count)
        }
        assertEquals("gone", assertThrows(IOException::class.java) { ParquetTable.text(failing, "t") }.message)
    }

    @Test fun aLongReadIsDoneInPieces() {
        val text = "x".repeat(3 shl 20)
        val steps = AtomicInteger()
        val shown = ParquetTable.text(BytesSource(column(leaf("s", 6, converted = 0), texts(text), 1)), "t") { steps.incrementAndGet() }
        assertEquals("x".repeat(200) + "…", ParquetBuilder.rows(shown!!).single())
        assertTrue(steps.get() >= 4 + 4)
    }
}
