import XCTest
@testable import Inkpad

/// Writes small Parquet files for the tests, in every shape the format allows. (Files written by other
/// programs are in ParquetSamplesTests.)
struct ParquetBuilder {
    /// Thrift's compact protocol.
    indirect enum Value {
        case int(Int), bool(Bool), text(String), list([Value]), fields([(Int, Value)])
        var type: UInt8 {
            switch self {
            case .int: 6
            case .bool(let on): on ? 1 : 2
            case .text: 8
            case .list: 9
            case .fields: 12
            }
        }
        var bytes: [UInt8] {
            switch self {
            case .int(let n): return ParquetBuilder.zigzag(n)
            case .bool: return []
            case .text(let s): return ParquetBuilder.varint(s.utf8.count) + Array(s.utf8)
            case .list(let items):
                let type = items.first?.type ?? 12
                return (items.count < 15 ? [UInt8(items.count) << 4 | type] : [0xF0 | type] + ParquetBuilder.varint(items.count)) + items.flatMap(\.bytes)
            case .fields(let fields):
                // Always the long form, with the field's number.
                return fields.flatMap { [$0.1.type] + ParquetBuilder.zigzag($0.0) + $0.1.bytes } + [0]
            }
        }
    }

    static func varint(_ value: Int) -> [UInt8] {
        var n = UInt64(bitPattern: Int64(value)), out: [UInt8] = []
        while n > 0x7F { out.append(UInt8(n & 0x7F) | 0x80); n >>= 7 }
        return out + [UInt8(n)]
    }
    static func zigzag(_ n: Int) -> [UInt8] { varint((n << 1) ^ (n >> 63)) }
    static func little(_ n: Int, _ count: Int) -> [UInt8] { (0..<count).map { UInt8(truncatingIfNeeded: n >> ($0 * 8)) } }
    /// Texts in the plain encoding.
    static func texts(_ texts: [String]) -> [UInt8] { texts.flatMap { little($0.utf8.count, 4) + Array($0.utf8) } }
    /// Levels as one bit-packed run each of 8 (the last one filled up with zeros), without the length.
    static func packed(_ values: [Int], width: Int) -> [UInt8] {
        guard width > 0 else { return [] }
        let groups = (values.count + 7) / 8
        var bits = [Bool]()
        for value in values + [Int](repeating: 0, count: groups * 8 - values.count) { for bit in 0..<width { bits.append(value >> bit & 1 != 0) } }
        return varint(groups << 1 | 1) + stride(from: 0, to: bits.count, by: 8).map { start in
            (0..<8).reduce(UInt8(0)) { $0 | (bits[start + $1] ? 1 << UInt8($1) : 0) }
        }
    }
    static func levels(_ values: [Int], width: Int) -> [UInt8] {
        let runs = packed(values, width: width)
        return little(runs.count, 4) + runs
    }

    static func leaf(_ name: String, _ type: Int, _ repetition: Int = 0, converted: Int? = nil, length: Int? = nil,
                     logical: Value? = nil, scale: Int? = nil, precision: Int? = nil) -> Value {
        var fields: [(Int, Value)] = [(1, .int(type))]
        if let length { fields.append((2, .int(length))) }
        fields += [(3, .int(repetition)), (4, .text(name))]
        if let converted { fields.append((6, .int(converted))) }
        if let scale { fields.append((7, .int(scale))) }
        if let precision { fields.append((8, .int(precision))) }
        if let logical { fields.append((10, logical)) }
        return .fields(fields)
    }
    static func group(_ name: String, _ children: Int, _ repetition: Int = 0, converted: Int? = nil) -> Value {
        .fields([(3, .int(repetition)), (4, .text(name)), (5, .int(children))] + (converted.map { [(6, .int($0))] } ?? []))
    }

    static func dataPage(_ data: [UInt8], values: Int, encoding: Int = 0, size: Int? = nil, levelEncoding: Int = 3) -> [UInt8] {
        Value.fields([(1, .int(0)), (2, .int(size ?? data.count)), (3, .int(data.count)),
                      (5, .fields([(1, .int(values)), (2, .int(encoding)), (3, .int(levelEncoding)), (4, .int(levelEncoding))]))]).bytes + data
    }
    static func dictionaryPage(_ data: [UInt8], values: Int, size: Int? = nil) -> [UInt8] {
        Value.fields([(1, .int(2)), (2, .int(size ?? data.count)), (3, .int(data.count)), (7, .fields([(1, .int(values)), (2, .int(0))]))]).bytes + data
    }
    static func dataPageV2(_ data: [UInt8], values: Int, repetitions: [UInt8] = [], definitions: [UInt8] = [], encoding: Int = 0,
                           size: Int? = nil, isPacked: Bool? = nil) -> [UInt8] {
        let levels = repetitions.count + definitions.count
        var header: [(Int, Value)] = [(1, .int(values)), (2, .int(0)), (3, .int(values)), (4, .int(encoding)), (5, .int(definitions.count)),
                                      (6, .int(repetitions.count))]
        if let isPacked { header.append((7, .bool(isPacked))) }
        return Value.fields([(1, .int(3)), (2, .int((size ?? data.count) + levels)), (3, .int(data.count + levels)), (8, .fields(header))]).bytes
            + repetitions + definitions + data
    }

    struct Chunk { var pages: [[UInt8]], values: Int, codec = 0 }
    struct Group { var rows: Int, chunks: [Chunk] }

    static func file(schema: [Value], groups: [Group], rows: Int? = nil, createdBy: String = "tests", extra: [(Int, Value)] = []) -> [UInt8] {
        var out = Array("PAR1".utf8), described: [Value] = []
        for group in groups {
            var chunks: [Value] = []
            for chunk in group.chunks {
                let start = out.count, bytes = chunk.pages.flatMap { $0 }
                out += bytes
                chunks.append(.fields([(2, .int(start)), (3, .fields([(1, .int(0)), (4, .int(chunk.codec)), (5, .int(chunk.values)),
                                                                       (6, .int(bytes.count)), (7, .int(bytes.count)), (9, .int(start))]))]))
            }
            described.append(.fields([(1, .list(chunks)), (2, .int(0)), (3, .int(group.rows))]))
        }
        let footer = Value.fields([(1, .int(1)), (2, .list(schema)), (3, .int(rows ?? groups.reduce(0) { $0 + $1.rows })), (4, .list(described)),
                                   (6, .text(createdBy))] + extra).bytes
        return out + footer + little(footer.count, 4) + Array("PAR1".utf8)
    }

    /// One required column with one plain page.
    static func column(_ leaf: Value, _ data: [UInt8], rows: Int, encoding: Int = 0) -> [UInt8] {
        file(schema: [group("schema", 1), leaf], groups: [Group(rows: rows, chunks: [Chunk(pages: [dataPage(data, values: rows, encoding: encoding)], values: rows)])])
    }

    /// The table most tests use: an id, and a name that may be missing.
    static let people: [UInt8] = file(
        schema: [group("schema", 2), leaf("id", 2), leaf("name", 6, 1, converted: 0)],
        groups: [Group(rows: 3, chunks: [
            Chunk(pages: [dataPage([7, 8, 1200].flatMap { little($0, 8) }, values: 3)], values: 3),
            Chunk(pages: [dataPage(levels([1, 0, 1], width: 1) + texts(["Dana", "שלום"]), values: 3)], values: 3),
        ])])
}

final class ParquetTests: XCTestCase {
    private typealias B = ParquetBuilder

    private func text(_ bytes: [UInt8], limits: ParquetLimits = ParquetLimits()) throws -> String {
        try ParquetTable.text(of: ParquetSource(bytes: bytes), name: "t.parquet", limits: limits)
    }
    /// The rows below the last line of dashes, without the space around them.
    private func rows(_ bytes: [UInt8], limits: ParquetLimits = ParquetLimits()) throws -> [String] {
        let lines = try text(bytes, limits: limits).split(separator: "\n", omittingEmptySubsequences: false).dropLast()
        let start = try XCTUnwrap(lines.lastIndex { !$0.isEmpty && $0.allSatisfy { $0 == "-" || $0 == " " } })
        return lines[(start + 1)...].map { $0.trimmingCharacters(in: .whitespaces) }
    }
    private func problem(_ bytes: [UInt8], limits: ParquetLimits = ParquetLimits()) throws -> String {
        let line = try XCTUnwrap(try text(bytes, limits: limits).split(separator: "\n").first { $0.contains("can't be shown") }, "no problem reported")
        return String(line[line.range(of: "shown: ")!.upperBound...].dropLast())
    }

    // MARK: - The text

    func testTheWholeText() throws {
        XCTAssertEqual(try text(B.people), """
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

        """)
    }

    func testALongFileShowsItsFirstRowsAndSaysSo() throws {
        let group = B.Group(rows: 1000, chunks: [B.Chunk(pages: [B.dataPage((0..<1000).flatMap { B.little($0, 4) }, values: 1000)], values: 1000)])
        let file = B.file(schema: [B.group("schema", 1), B.leaf("n", 1)], groups: [B.Group](repeating: group, count: 1234))
        var limits = ParquetLimits()
        limits.rows = 1500
        let shown = try text(file, limits: limits)
        XCTAssertTrue(shown.contains("Rows:         1,234,000, the first 1,500 are shown\n"), String(shown.prefix(300)))
        XCTAssertTrue(shown.contains("Row groups:   1,234\n"))
        XCTAssertEqual(try rows(file, limits: limits).count, 1500)
        XCTAssertEqual(try rows(file, limits: limits).last, "499", "row 500 of the second group")
    }

    func testManyColumnsAreCutAtTheLimit() throws {
        let one = B.Chunk(pages: [B.dataPage(B.little(5, 4), values: 1)], values: 1)
        let file = B.file(schema: [B.group("schema", 30)] + (0..<30).map { B.leaf("c\($0)", 1) },
                          groups: [B.Group(rows: 1, chunks: [B.Chunk](repeating: one, count: 30))])
        var limits = ParquetLimits()
        limits.columns = 4
        XCTAssertTrue(try text(file, limits: limits).contains("Columns:      30, the first 4 are shown\n"))
        XCTAssertEqual(try rows(file, limits: limits), ["5   5   5   5"])
    }

    func testPaddingCannotMakeTheTextEndless() throws {
        let long = String(repeating: "x", count: 150)
        let file = B.column(B.leaf("s", 6, converted: 0), B.texts([long] + [String](repeating: "a", count: 99)), rows: 100)
        var limits = ParquetLimits()
        limits.text = 1530
        XCTAssertEqual(try rows(file, limits: limits).count, 10)
        XCTAssertTrue(try text(file, limits: limits).contains("100, the first 10 are shown"))
    }

    func testAnEmptyTableAndOneWithoutColumns() throws {
        XCTAssertEqual(try rows(B.file(schema: [B.group("schema", 1), B.leaf("n", 1)], groups: [])), [])
        XCTAssertTrue(try text(B.file(schema: [B.group("schema", 0)], groups: [])).contains("Columns:      0\n"))
    }

    func testTextsStayOnTheirLineAndInTheirCell() throws {
        let texts = ["a\nb\tc\r", "\u{202E}abc", String(repeating: "é", count: 300), "漢字", "\u{1}"]
        let shown = try rows(B.column(B.leaf("s", 6, converted: 0), B.texts(texts), rows: 5))
        XCTAssertEqual(shown, ["a\\nb\\tc\\r", "\\u{202e}abc", String(repeating: "é", count: 200) + "…", "漢字", "\\u{1}"])
        XCTAssertEqual(ParquetTable.width("漢字"), 4)
        XCTAssertEqual(ParquetTable.width("e\u{301}שלום"), 5)
    }

    // MARK: - Types

    private func value(_ leaf: B.Value, _ bytes: [UInt8]) throws -> String { try XCTUnwrap(rows(B.column(leaf, bytes, rows: 1)).first) }

    func testNumbers() throws {
        XCTAssertEqual(try value(B.leaf("v", 1), B.little(-5, 4)), "-5")
        XCTAssertEqual(try value(B.leaf("v", 1, converted: 13), B.little(-1, 4)), "4294967295")
        XCTAssertEqual(try value(B.leaf("v", 2, converted: 14), B.little(-1, 8)), "18446744073709551615")
        XCTAssertEqual(try value(B.leaf("v", 4), B.little(Int(Float(1.5).bitPattern), 4)), "1.5")
        XCTAssertEqual(try value(B.leaf("v", 5), B.little(Int(bitPattern: UInt(Double(-0.1).bitPattern)), 8)), "-0.1")
        XCTAssertEqual(try value(B.leaf("v", 0), [1]), "true")
        let half = B.Value.fields([(15, .fields([]))])
        XCTAssertEqual(try value(B.leaf("v", 7, length: 2, logical: half), [0x00, 0xC1]), "-2.5")
        XCTAssertEqual(try value(B.leaf("v", 7, length: 2, logical: half), [0x01, 0x00]), "\(Float(1) / 16_777_216)")
        XCTAssertEqual(try value(B.leaf("v", 7, length: 2, logical: half), [0x00, 0x7C]), "inf")
    }

    func testDecimals() throws {
        XCTAssertEqual(try value(B.leaf("v", 1, converted: 5, scale: 2, precision: 9), B.little(-5, 4)), "-0.05")
        XCTAssertEqual(try value(B.leaf("v", 2, converted: 5, scale: 3, precision: 18), B.little(1_234_567, 8)), "1234.567")
        XCTAssertEqual(try value(B.leaf("v", 7, converted: 5, length: 3, scale: 0, precision: 5), [0xFF, 0xFF, 0x38]), "-200")
        // The largest and the smallest 16-byte numbers.
        let type = B.leaf("v", 7, converted: 5, length: 16, scale: 10, precision: 38)
        XCTAssertEqual(try value(type, [0x7F] + [UInt8](repeating: 0xFF, count: 15)), "17014118346046923173168730371.5884105727")
        XCTAssertEqual(try value(type, [0x80] + [UInt8](repeating: 0, count: 15)), "-17014118346046923173168730371.5884105728")
        XCTAssertEqual(try value(type, [UInt8](repeating: 0, count: 16)), "0.0000000000")
    }

    func testDatesAndTimes() throws {
        XCTAssertEqual(ParquetFormat.date(0), "1970-01-01")
        XCTAssertEqual(ParquetFormat.date(-1), "1969-12-31")
        XCTAssertEqual(ParquetFormat.date(11_016), "2000-02-29")
        XCTAssertEqual(ParquetFormat.date(20_818), "2026-12-31")
        XCTAssertEqual(ParquetFormat.date(-719_529), "-0001-12-31")
        XCTAssertEqual(ParquetFormat.date(.max), "\(Int64.max) days", "no overflow")
        XCTAssertEqual(try value(B.leaf("v", 1, converted: 6), B.little(20_818, 4)), "2026-12-31")
        XCTAssertEqual(try value(B.leaf("v", 2, converted: 9), B.little(-1, 8)), "1969-12-31 23:59:59.999")
        XCTAssertEqual(try value(B.leaf("v", 2, converted: 10), B.little(1_500_000, 8)), "1970-01-01 00:00:01.500")
        XCTAssertEqual(try value(B.leaf("v", 1, converted: 7), B.little(49_860_000, 4)), "13:51:00")
        let nanos = B.Value.fields([(8, .fields([(1, .bool(false)), (2, .fields([(3, .fields([]))]))]))])
        XCTAssertEqual(try value(B.leaf("v", 2, logical: nanos), B.little(1_000_000_001, 8)), "1970-01-01 00:00:01.000000001")
        XCTAssertEqual(try value(B.leaf("v", 2, logical: nanos), B.little(.min, 8)), "1677-09-21 00:12:43.145224192")
        XCTAssertEqual(try value(B.leaf("v", 3), B.little(3_600_000_000_000, 8) + B.little(2_440_589, 4)), "1970-01-02 01:00:00")
    }

    func testEveryDayOfManyYearsMatchesFoundation() {
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = TimeZone(identifier: "UTC")!
        for day in stride(from: Int64(-40_000), to: 120_000, by: 7) {
            let c = calendar.dateComponents([.year, .month, .day], from: Date(timeIntervalSince1970: Double(day) * 86_400))
            XCTAssertEqual(ParquetFormat.date(day), String(format: "%04d-%02d-%02d", c.year!, c.month!, c.day!))
        }
    }

    func testBytes() throws {
        XCTAssertEqual(try value(B.leaf("v", 6), B.texts(["plain text"])), "plain text", "older programs don't say that it is text")
        XCTAssertEqual(try value(B.leaf("v", 6), B.little(3, 4) + [0, 255, 16]), "0x00ff10")
        XCTAssertEqual(try value(B.leaf("v", 7, length: 2), [1, 171]), "0x01ab")
        XCTAssertEqual(try value(B.leaf("v", 7, length: 16, logical: .fields([(14, .fields([]))])), Array(0..<16)), "00010203-0405-0607-0809-0a0b0c0d0e0f")
        XCTAssertEqual(try value(B.leaf("v", 7, converted: 21, length: 12), B.little(1, 4) + B.little(2, 4) + B.little(3, 4)), "1 months 2 days 3 ms")
    }

    // MARK: - Encodings

    func testDictionaryWithBothKindsOfRuns() throws {
        let indexes = [UInt8(2)] + B.varint(3 << 1) + [1] + B.packed([0, 1, 2, 2], width: 2)
        let file = B.file(schema: [B.group("schema", 1), B.leaf("s", 6, converted: 0)], groups: [B.Group(rows: 7, chunks: [
            B.Chunk(pages: [B.dictionaryPage(B.texts(["a", "b", "c"]), values: 3), B.dataPage(indexes, values: 7, encoding: 8)], values: 7)])])
        XCTAssertEqual(try rows(file), ["b", "b", "b", "a", "b", "c", "c"])
    }

    /// The format description's own example: 7, 5, 3, 1, 2, 3, 4, 5.
    func testDeltaBinaryPacked() throws {
        let header = B.varint(128) + B.varint(4) + B.varint(8) + B.zigzag(7)
        let deltas = [0, 0, 0, 3, 3, 3, 3] + [Int](repeating: 0, count: 25)
        let data = header + B.zigzag(-2) + [2, 0, 0, 0] + Array(B.packed(deltas, width: 2).dropFirst())
        XCTAssertEqual(try rows(B.column(B.leaf("n", 1), data, rows: 8, encoding: 5)), ["7", "5", "3", "1", "2", "3", "4", "5"])
        // Numbers that wrap around in 32 bits.
        let wide = B.varint(128) + B.varint(4) + B.varint(2) + B.zigzag(Int(Int32.max)) + B.zigzag(1) + [0, 0, 0, 0]
        XCTAssertEqual(try rows(B.column(B.leaf("n", 1), wide, rows: 2, encoding: 5)), ["2147483647", "-2147483648"])
    }

    private func lengths(_ values: [Int]) -> [UInt8] {
        let smallest = zip(values.dropFirst(), values).map { $0 - $1 }.min() ?? 0
        let deltas = zip(values.dropFirst(), values).map { $0 - $1 - smallest }
        return B.varint(128) + B.varint(4) + B.varint(values.count) + B.zigzag(values[0])
            + (values.count > 1 ? B.zigzag(smallest) + [5, 0, 0, 0] + B.packed(deltas + [Int](repeating: 0, count: 32 - deltas.count), width: 5).dropFirst() : [])
    }

    func testDeltaByteArrays() throws {
        let own = lengths([5, 5, 6, 6]) + Array("HelloWorldFoobarABCDEF".utf8)
        XCTAssertEqual(try rows(B.column(B.leaf("s", 6, converted: 0), own, rows: 4, encoding: 6)), ["Hello", "World", "Foobar", "ABCDEF"])
        let shared = lengths([0, 2, 1, 3]) + lengths([4, 1, 5, 1]) + Array("axisebabylny".utf8)
        XCTAssertEqual(try rows(B.column(B.leaf("s", 6, converted: 0), shared, rows: 4, encoding: 7)).prefix(3), ["axis", "axe", "ababyl"])
    }

    func testByteStreamSplit() throws {
        let values = [Float(1.5), -2, 1000].map { B.little(Int($0.bitPattern), 4) }
        let split = (0..<4).flatMap { byte in values.map { $0[byte] } }
        XCTAssertEqual(try rows(B.column(B.leaf("f", 4), split, rows: 3, encoding: 9)), ["1.5", "-2.0", "1000.0"])
    }

    func testBooleansAsRuns() throws {
        XCTAssertEqual(try rows(B.column(B.leaf("b", 0), B.levels([1, 0, 1], width: 1), rows: 3, encoding: 3)), ["true", "false", "true"])
    }

    func testTheOldestLevelEncoding() throws {
        // Bits from the highest down: 1, 0, 1.
        let file = B.file(schema: [B.group("schema", 1), B.leaf("n", 1, 1)], groups: [B.Group(rows: 3, chunks: [
            B.Chunk(pages: [B.dataPage([0b1010_0000] + B.little(4, 4) + B.little(6, 4), values: 3, levelEncoding: 4)], values: 3)])])
        XCTAssertEqual(try rows(file), ["4", "null", "6"])
    }

    // MARK: - Compression and pages

    func testCompressedPagesOfBothVersions() throws {
        let plain = B.little(41, 4) + B.little(42, 4), snappy: [UInt8] = [8, 7 << 2] + plain, lz4: [UInt8] = [0x80] + plain
        for (codec, packed) in [(1, snappy), (7, lz4)] {
            let one = B.dataPage(packed, values: 2, size: 8)
            let levels = B.packed([1, 0, 1], width: 1)
            let two = B.dataPageV2(packed, values: 3, definitions: levels, size: 8)
            let stored = B.dataPageV2(plain, values: 2, definitions: B.packed([1, 1], width: 1), isPacked: false)
            XCTAssertEqual(try rows(B.file(schema: [B.group("schema", 1), B.leaf("n", 1)], groups: [B.Group(rows: 2, chunks: [B.Chunk(pages: [one], values: 2, codec: codec)])])), ["41", "42"])
            XCTAssertEqual(try rows(B.file(schema: [B.group("schema", 1), B.leaf("n", 1, 1)], groups: [B.Group(rows: 5, chunks: [B.Chunk(pages: [two, stored], values: 5, codec: codec)])])),
                           ["41", "null", "42", "41", "42"])
        }
    }

    func testAColumnThatCannotBeReadLeavesTheOthers() throws {
        let good = B.Chunk(pages: [B.dataPage(B.little(1, 4), values: 1)], values: 1)
        var unknown = good
        unknown.codec = 9
        let file = B.file(schema: [B.group("schema", 2), B.leaf("a", 1), B.leaf("b", 1)], groups: [B.Group(rows: 1, chunks: [good, unknown])])
        XCTAssertEqual(try rows(file), ["1  ?"])
        XCTAssertEqual(try problem(file), "its kind of compression isn't supported")
        XCTAssertTrue(try text(file).contains("Compression:  none, unknown\n"))
    }

    // MARK: - Nested columns

    private func nested(_ schema: [B.Value], rows count: Int, _ columns: [(repetitions: [Int], definitions: [Int], width: (Int, Int), data: [UInt8])]) throws -> [String] {
        try rows(B.file(schema: [B.group("schema", 1)] + schema, groups: [B.Group(rows: count, chunks: columns.map { c in
            let levels = (c.width.0 > 0 ? B.levels(c.repetitions, width: c.width.0) : []) + (c.width.1 > 0 ? B.levels(c.definitions, width: c.width.1) : [])
            return B.Chunk(pages: [B.dataPage(levels + c.data, values: c.definitions.count)], values: c.definitions.count)
        })]))
    }

    func testLists() throws {
        // [1, null], null, [], [3]
        let schema = [B.group("l", 1, 1, converted: 3), B.group("list", 1, 2), B.leaf("element", 1, 1)]
        XCTAssertEqual(try nested(schema, rows: 4, [([0, 1, 0, 0, 0], [3, 2, 0, 1, 3], (1, 2), B.little(1, 4) + B.little(3, 4))]),
                       ["[1, null]", "null", "[]", "[3]"])
        // Files of older programs repeat the element itself, or have no list around it at all.
        XCTAssertEqual(try nested([B.group("l", 1, 1, converted: 3), B.leaf("array", 1, 2)], rows: 1, [([0, 1], [2, 2], (1, 2), B.little(1, 4) + B.little(2, 4))]), ["[1, 2]"])
        XCTAssertEqual(try nested([B.leaf("l", 1, 2)], rows: 2, [([0, 1, 0], [1, 1, 0], (1, 1), B.little(1, 4) + B.little(2, 4))]), ["[1, 2]", "[]"])
    }

    func testListsOfLists() throws {
        let schema = [B.group("l", 1, 1, converted: 3), B.group("list", 1, 2), B.group("element", 1, 1, converted: 3), B.group("list", 1, 2), B.leaf("element", 6, 0, converted: 0)]
        // [["a", "b"], []], [["c"]]
        XCTAssertEqual(try nested(schema, rows: 2, [([0, 2, 1, 0], [4, 4, 3, 4], (2, 3), B.texts(["a", "b", "c"]))]), ["[[\"a\", \"b\"], []]", "[[\"c\"]]"])
    }

    func testStructsAndMaps() throws {
        let person = [B.group("p", 2, 1), B.leaf("name", 6, 1, converted: 0), B.leaf("age", 1)]
        XCTAssertEqual(try nested(person, rows: 3, [([], [2, 1, 0], (0, 2), B.texts(["Da\"na"])), ([], [1, 1, 0], (0, 1), B.little(30, 4) + B.little(40, 4))]),
                       ["{name: \"Da\\\"na\", age: 30}", "{name: null, age: 40}", "null"])
        let map = [B.group("m", 1, 1, converted: 1), B.group("key_value", 2, 2), B.leaf("key", 6, converted: 0), B.leaf("value", 1, 1)]
        XCTAssertEqual(try nested(map, rows: 2, [([0, 1, 0], [2, 2, 1], (1, 2), B.texts(["a", "b"])), ([0, 1, 0], [3, 2, 1], (1, 2), B.little(1, 4))]),
                       ["{\"a\": 1, \"b\": null}", "{}"])
    }

    func testTypeNamesOfNestedColumns() throws {
        let one = B.Chunk(pages: [], values: 0)
        let file = B.file(schema: [B.group("schema", 3), B.group("l", 1, 1, converted: 3), B.group("list", 1, 2), B.leaf("element", 1, 1),
                                   B.group("m", 1, 1, converted: 1), B.group("key_value", 2, 2), B.leaf("key", 6, converted: 0), B.leaf("value", 5, 1),
                                   B.group("s", 2, 1), B.leaf("a", 0), B.leaf("b", 2, 2)], groups: [B.Group(rows: 0, chunks: [one, one, one, one, one])])
        let shown = try text(file)
        for type in ["l       list<int32>\n", "m       map<text, double>\n", "s       struct<a: boolean, b: list<int64>>\n"] { XCTAssertTrue(shown.contains(type), shown) }
    }

    func testAVeryLongListIsCutAndAManyValuedColumnShowsFewerRows() throws {
        let count = 5000
        let file = B.file(schema: [B.group("schema", 1), B.leaf("l", 1, 2)], groups: [B.Group(rows: 5, chunks: [
            B.Chunk(pages: [B.dataPage(B.levels((0..<count).map { $0 % 1000 == 0 ? 0 : 1 }, width: 1) + B.levels([Int](repeating: 1, count: count), width: 1)
                                       + (0..<count).flatMap { B.little($0, 4) }, values: count)], values: count)])])
        let shown = try rows(file)
        XCTAssertEqual(shown.count, 5)
        XCTAssertTrue(shown[1].hasPrefix("[1000, 1001, ") && shown[1].hasSuffix("…") && shown[1].count == 201, shown[1])
        var limits = ParquetLimits()
        limits.entries = 3500
        XCTAssertEqual(try rows(file, limits: limits).count, 3, "the fourth row was cut off")
        limits.entries = 500
        XCTAssertEqual(try problem(file, limits: limits), "its first row is too large")
    }

    // MARK: - Files that aren't Parquet, or are broken

    private func file(_ bytes: [UInt8], _ name: String = "x.parquet") throws -> URL {
        let folder = FileManager.default.temporaryDirectory.appendingPathComponent("ParquetTests-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        addTeardownBlock { try? FileManager.default.removeItem(at: folder) }
        let url = folder.appendingPathComponent(name)
        try Data(bytes).write(to: url)
        return url
    }

    func testOnlyTheMarksDecide() throws {
        XCTAssertNotNil(try ParquetTable.text(of: file(B.people, "data.bin")), "whatever its name")
        XCTAssertNil(try ParquetTable.text(of: file(Array("hello".utf8))))
        XCTAssertNil(try ParquetTable.text(of: file(Array("PAR1 is the mark of Parquet".utf8))))
        XCTAssertNil(try ParquetTable.text(of: file(Array("PAR1 begins and ends a file: PAR1".utf8))), "a text that has both marks is still a text")
        XCTAssertNil(try ParquetTable.text(of: file([])))
        XCTAssertNil(try ParquetTable.text(of: FileManager.default.temporaryDirectory), "a folder")
        XCTAssertNil(try ParquetTable.text(of: URL(fileURLWithPath: "/no/such/file")))
    }

    func testEncryptedFilesAreNamedAsSuch() {
        let sealed = Array("PARE".utf8) + [UInt8](repeating: 200, count: 40) + Array("PARE".utf8)
        XCTAssertThrowsError(try ParquetTable.text(of: file(sealed))) { XCTAssertEqual($0 as? ParquetError, .encrypted) }
        XCTAssertTrue(ParquetError.encrypted.localizedDescription.contains("is encrypted"))
    }

    func testEveryCutOffFooterIsRefusedNotTrusted() throws {
        let end = Array(B.people.suffix(8)), body = B.people.dropLast(8)
        for cut in 1..<200 {
            let broken = Array(body.dropLast(cut)) + end
            if let shown = try? text(broken) { XCTAssertFalse(shown.isEmpty) }
        }
        for size in [0, 1, 1 << 20, Int(UInt32.max)] {
            XCTAssertThrowsError(try text(Array(body) + B.little(size, 4) + Array("PAR1".utf8)), "a footer of \(size) bytes")
        }
    }

    func testHostileNumbers() throws {
        let page = B.dataPage(B.little(1, 4), values: 1)
        func n(_ groups: [B.Group], rows: Int? = nil) -> [UInt8] { B.file(schema: [B.group("schema", 1), B.leaf("n", 1)], groups: groups, rows: rows) }
        // More rows than there are.
        XCTAssertEqual(try rows(n([B.Group(rows: 1, chunks: [B.Chunk(pages: [page], values: 1)])], rows: .max)), ["1"])
        XCTAssertEqual(try problem(n([B.Group(rows: 1 << 40, chunks: [B.Chunk(pages: [page], values: 1 << 40)])])), "damaged: the column ends early")
        XCTAssertThrowsError(try text(n([B.Group(rows: -1, chunks: [])], rows: 5)))
        XCTAssertThrowsError(try text(n([], rows: -5)))
        // Pages that claim to be larger than they are, or than anything.
        for claimed in [B.dataPage(B.little(1, 4), values: 1 << 30), B.dataPage(B.little(1, 4), values: 1, encoding: 77), B.dataPage([], values: 1),
                        B.dataPageV2(B.little(1, 4), values: 1, definitions: [], size: -1), B.dictionaryPage([], values: 1 << 30)] {
            XCTAssertNoThrow(try problem(n([B.Group(rows: 5, chunks: [B.Chunk(pages: [claimed], values: 5)])])))
        }
        let bomb = B.dataPage([1], values: 1, size: 1 << 40)
        XCTAssertEqual(try problem(n([B.Group(rows: 1, chunks: [B.Chunk(pages: [bomb], values: 1, codec: 6)])])), "damaged: a page")
        let large = B.dataPage([1], values: 1, size: 1 << 30)
        XCTAssertEqual(try problem(n([B.Group(rows: 1, chunks: [B.Chunk(pages: [large], values: 1, codec: 6)])])), "a page of the column is too large")
        // A schema that claims children it doesn't have, or endless depth.
        XCTAssertThrowsError(try text(B.file(schema: [B.group("schema", 5), B.leaf("n", 1)], groups: [])))
        XCTAssertThrowsError(try text(B.file(schema: [B.group("schema", 1)] + (0..<5000).map { B.group("g\($0)", 1) } + [B.leaf("n", 1)], groups: [])))
        XCTAssertThrowsError(try text(B.file(schema: [B.group("schema", 1), B.group("g", 0)], groups: [])))
    }

    func testLevelLengthsThatOverflow() throws {
        let header = B.Value.fields([(1, .int(3)), (2, .int(8)), (3, .int(8)),
                                     (8, .fields([(1, .int(1)), (4, .int(0)), (5, .int(.max)), (6, .int(.max))]))]).bytes
        let file = B.file(schema: [B.group("schema", 1), B.leaf("n", 2)], groups: [B.Group(rows: 1, chunks: [B.Chunk(pages: [header + B.little(1, 8)], values: 1)])])
        XCTAssertEqual(try problem(file), "damaged: a page")
    }

    func testAColumnThatTakesTooLongIsGivenUp() throws {
        var limits = ParquetLimits()
        limits.seconds = -1
        XCTAssertEqual(try problem(B.people, limits: limits), "reading it takes too long")
    }

    /// Thousands of damaged copies: each is shown or refused, and none crashes the app.
    func testDamagedFilesNeverCrash() {
        let list = B.file(schema: [B.group("schema", 2), B.group("l", 1, 1, converted: 3), B.group("list", 1, 2), B.leaf("element", 6, 1, converted: 0), B.leaf("d", 1)],
                          groups: [B.Group(rows: 2, chunks: [
                            B.Chunk(pages: [B.dictionaryPage(B.texts(["ab", "c"]), values: 2),
                                            B.dataPage(B.levels([0, 1, 0], width: 1) + B.levels([3, 2, 3], width: 2) + [1] + B.packed([0, 1], width: 1), values: 3, encoding: 8)], values: 3),
                            B.Chunk(pages: [B.dataPage(B.varint(128) + B.varint(4) + B.varint(2) + B.zigzag(3) + B.zigzag(1) + [0, 0, 0, 0], values: 2, encoding: 5)], values: 2)])])
        XCTAssertEqual(try rows(list), ["[\"ab\", null]  3", "[\"c\"]         4"])
        var random = UInt64(20_261_231)
        func next(_ limit: Int) -> Int {
            random ^= random << 13; random ^= random >> 7; random ^= random << 17
            return Int(random % UInt64(limit))
        }
        var limits = ParquetLimits()
        limits.seconds = 2
        for original in [B.people, list] {
            for _ in 0..<4000 {
                var bytes = original
                for _ in 0...next(3) { bytes[next(bytes.count)] = UInt8(next(256)) }
                _ = try? ParquetTable.text(of: ParquetSource(bytes: bytes), name: "t", limits: limits)
            }
        }
    }
}
