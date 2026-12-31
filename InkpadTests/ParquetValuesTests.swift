import XCTest
@testable import Inkpad

/// BSON, geometry and variant values inside Parquet columns, as text.
final class ParquetValuesTests: XCTestCase {
    private typealias B = ParquetBuilder

    private func little(_ n: Int, _ count: Int) -> [UInt8] { B.little(n, count) }
    private func double(_ value: Double, big: Bool = false) -> [UInt8] {
        let bytes = little(Int(bitPattern: UInt(value.bitPattern)), 8)
        return big ? bytes.reversed() : bytes
    }

    // MARK: - BSON

    private func document(_ elements: [(UInt8, String, [UInt8])]) -> [UInt8] {
        let inside = elements.flatMap { type, name, value -> [UInt8] in [type] + Array(name.utf8) + [0] + value } + [0]
        return little(inside.count + 4, 4) + inside
    }
    private func string(_ text: String) -> [UInt8] { little(text.utf8.count + 1, 4) + Array(text.utf8) + [0] }
    private func bson(_ bytes: [UInt8], limit: Int = 500) -> String? { ParquetValues.bson(bytes[...], limit: limit) }

    func testBSON() {
        let all = document([
            (0x01, "double", double(1.5)), (0x02, "text", string("a \"b\"\n")), (0x03, "in", document([(0x10, "x", little(-1, 4))])),
            (0x04, "list", document([(0x08, "0", [1]), (0x0A, "1", [])])), (0x05, "bytes", little(2, 4) + [0, 0xAB, 0xCD]),
            (0x07, "id", Array(1...12)), (0x09, "at", little(1_000, 8)), (0x0B, "re", Array("a+".utf8) + [0] + Array("i".utf8) + [0]),
            (0x12, "long", little(1 << 40, 8)), (0xFF, "min", []), (0x7F, "max", []),
        ])
        XCTAssertEqual(bson(all), """
        {"double": 1.5, "text": "a \\"b\\"\\n", "in": {"x": -1}, "list": [true, null], "bytes": 0xabcd, "id": 0x0102030405060708090a0b0c, \
        "at": 1970-01-01 00:00:01, "re": /a+/i, "long": 1099511627776, "min": MinKey, "max": MaxKey}
        """)
        XCTAssertEqual(bson(document([])), "{}")
        for cut in 1..<all.count { XCTAssertNil(bson(Array(all.dropLast(cut)))) }
    }

    func testBSONDecimals() {
        func decimal(_ coefficient: Int, _ exponent: Int, negative: Bool = false) -> String? {
            let high = UInt64(exponent + 6176) << 49 | (negative ? 1 << 63 : 0)
            return bson(document([(0x13, "d", little(coefficient, 8) + little(Int(bitPattern: UInt(high)), 8))]))
        }
        XCTAssertEqual(decimal(12345, -2), "{\"d\": 123.45}")
        XCTAssertEqual(decimal(5, -3, negative: true), "{\"d\": -0.005}")
        XCTAssertEqual(decimal(7, 0), "{\"d\": 7}")
        XCTAssertEqual(decimal(7, 10), "{\"d\": 7E+10}")
        XCTAssertEqual(bson(document([(0x13, "d", little(0, 8) + [0, 0, 0, 0, 0, 0, 0, 0xF8])])), "{\"d\": -inf}")
    }

    // MARK: - Geometry

    private func shape(_ kind: Int, _ data: [UInt8], big: Bool = false) -> [UInt8] {
        [big ? 0 : 1] + (big ? little(kind, 4).reversed() : little(kind, 4)) + data
    }
    private func points(_ numbers: Double...) -> [UInt8] { little(numbers.count / 2, 4) + numbers.flatMap { double($0) } }
    private func wkt(_ bytes: [UInt8], limit: Int = 200) -> String? { ParquetValues.geometry(bytes[...], limit: limit) }

    func testGeometries() {
        XCTAssertEqual(wkt(shape(1, double(34.78) + double(32))), "POINT (34.78 32)")
        XCTAssertEqual(wkt(shape(1, double(34.78, big: true) + double(-32, big: true), big: true)), "POINT (34.78 -32)")
        XCTAssertEqual(wkt(shape(1, double(.nan) + double(.nan))), "POINT EMPTY")
        XCTAssertEqual(wkt(shape(1001, double(1) + double(2) + double(3))), "POINT Z (1 2 3)")
        XCTAssertEqual(wkt(shape(3001, [1.0, 2, 3, 4].flatMap { double($0) })), "POINT ZM (1 2 3 4)")
        XCTAssertEqual(wkt(shape(0x2000_0001, little(4326, 4) + double(1) + double(2))), "POINT (1 2)", "PostGIS's form")
        XCTAssertEqual(wkt(shape(2, points(0, 0, 1, 1.5))), "LINESTRING (0 0, 1 1.5)")
        XCTAssertEqual(wkt(shape(2, points())), "LINESTRING EMPTY")
        XCTAssertEqual(wkt(shape(3, little(2, 4) + points(0, 0, 9, 0, 0, 0) + points(1, 1, 2, 1, 1, 1))), "POLYGON ((0 0, 9 0, 0 0), (1 1, 2 1, 1 1))")
        let point = shape(1, double(1) + double(2))
        XCTAssertEqual(wkt(shape(4, little(2, 4) + point + point)), "MULTIPOINT ((1 2), (1 2))")
        XCTAssertEqual(wkt(shape(7, little(2, 4) + point + shape(2, points(0, 0, 1, 1)))), "GEOMETRYCOLLECTION (POINT (1 2), LINESTRING (0 0, 1 1))")
    }

    func testWrongGeometries() {
        XCTAssertNil(wkt([]))
        XCTAssertNil(wkt(shape(1, double(1))))
        XCTAssertNil(wkt(shape(9, [])))
        XCTAssertNil(wkt(shape(2, little(-1, 4))), "a count without the points")
        XCTAssertEqual(wkt((0..<5000).reduce([]) { bytes, _ in shape(7, little(1, 4)) + bytes })?.count, 201, "endless depth")
        XCTAssertNil(wkt((0..<5000).reduce([]) { bytes, _ in shape(7, little(1, 4)) + bytes }, limit: 100_000))
        let long = shape(2, little(100_000, 4) + (0..<200_000).flatMap { double(Double($0)) })
        XCTAssertEqual(wkt(long)?.count, 201)
    }

    // MARK: - Variant

    private func metadata(_ names: [String]) -> [UInt8] {
        var ends = [0]
        for name in names { ends.append(ends.last! + name.utf8.count) }
        return [1, UInt8(names.count)] + ends.map { UInt8($0) } + names.flatMap { Array($0.utf8) }
    }
    private func object(_ fields: [(Int, [UInt8])]) -> [UInt8] {
        var offsets = [0]
        for field in fields { offsets.append(offsets.last! + field.1.count) }
        return [2, UInt8(fields.count)] + fields.map { UInt8($0.0) } + offsets.map { UInt8($0) } + fields.flatMap(\.1)
    }
    private func array(_ items: [[UInt8]]) -> [UInt8] {
        var offsets = [0]
        for item in items { offsets.append(offsets.last! + item.count) }
        return [3, UInt8(items.count)] + offsets.map { UInt8($0) } + items.flatMap { $0 }
    }
    private func short(_ text: String) -> [UInt8] { [UInt8(text.utf8.count) << 2 | 1] + Array(text.utf8) }
    private func variant(_ bytes: [UInt8], _ names: [String] = [], limit: Int = 500) -> String? {
        ParquetValues.Names(metadata(names)[...]).flatMap { ParquetValues.variant(bytes[...], $0, limit: limit) }
    }

    func testVariantPrimitives() {
        func value(_ type: Int, _ data: [UInt8]) -> String? { variant([UInt8(type << 2)] + data) }
        XCTAssertEqual([value(0, []), value(1, []), value(2, []), value(3, [0xFF]), value(4, little(-300, 2))], ["null", "true", "false", "-1", "-300"])
        XCTAssertEqual(value(5, little(-70_000, 4)), "-70000")
        XCTAssertEqual(value(6, little(1 << 50, 8)), "1125899906842624")
        XCTAssertEqual(value(7, double(2.5)), "2.5")
        XCTAssertEqual(value(8, [2] + little(-1234, 4)), "-12.34")
        XCTAssertEqual(value(9, [0] + little(99, 8)), "99")
        XCTAssertEqual(value(10, [3] + little(1500, 8) + little(0, 8)), "1.500")
        XCTAssertEqual(value(11, little(20_818, 4)), "2026-12-31")
        XCTAssertEqual(value(12, little(1_000_000, 8)), "1970-01-01 00:00:01 UTC")
        XCTAssertEqual(value(13, little(1_000_000, 8)), "1970-01-01 00:00:01")
        XCTAssertEqual(value(18, little(0, 8)), "1970-01-01 00:00:00 UTC")
        XCTAssertEqual(value(14, little(Int(Float(0.5).bitPattern), 4)), "0.5")
        XCTAssertEqual(value(15, little(2, 4) + [1, 2]), "0x0102")
        XCTAssertEqual(value(16, little(2, 4) + Array("hi".utf8)), "\"hi\"")
        XCTAssertEqual(value(17, little(3_600_000_000, 8)), "01:00:00")
        XCTAssertEqual(value(19, little(1, 8)), "1970-01-01 00:00:00.000000001")
        XCTAssertEqual(value(20, Array(0..<16)), "00010203-0405-0607-0809-0a0b0c0d0e0f")
        XCTAssertNil(value(21, []))
        XCTAssertNil(value(6, [1]))
    }

    func testVariantObjectsAndArrays() {
        let value = object([(1, array([short("x"), [0], object([])])), (0, [3 << 2, 7])])
        XCTAssertEqual(variant(value, ["b", "a"]), "{\"a\": [\"x\", null, {}], \"b\": 7}")
        XCTAssertNil(variant(value, ["b"]), "a name that isn't there")
        XCTAssertNil(ParquetValues.Names([2, 0, 0][...]), "a later version")
        XCTAssertEqual(variant(array([]), []), "[]")
    }

    /// Each level names the next one 250 times: written out, more characters than there are atoms.
    func testVariantThatLeadsToTheSamePlaceAgainAndAgain() {
        var value: [UInt8] = [0]
        for _ in 0..<30 { value = [3 | 1 << 2, 250] + (0...250).flatMap { _ in little(0, 2) } + value }
        XCTAssertEqual(variant(value, limit: 200)?.count, 201)
        XCTAssertNil(variant((0..<5000).reduce([0]) { bytes, _ in [3, 1, 0, 1] + bytes }), "endless depth")
    }

    func testDamagedValuesNeverCrash() {
        var random = UInt64(31_122_026)
        func next(_ limit: Int) -> Int {
            random ^= random << 13; random ^= random >> 7; random ^= random << 17
            return Int(random % UInt64(limit))
        }
        let samples: [([UInt8], ([UInt8]) -> String?)] = [
            (document([(0x03, "in", document([(0x02, "x", string("abc"))])), (0x13, "d", little(1, 8) + little(5, 8))]), { self.bson($0, limit: 50) }),
            (shape(7, little(2, 4) + shape(2, points(0, 0, 1, 1)) + shape(1, double(1) + double(2))), { self.wkt($0, limit: 50) }),
            (object([(1, array([short("x"), [0]])), (0, [3 << 2, 7])]), { self.variant($0, ["b", "a"], limit: 50) }),
            (metadata(["b", "a"]), { names in ParquetValues.Names(names[...]).flatMap { ParquetValues.variant(self.object([(1, [0])])[...], $0, limit: 50) } }),
        ]
        for (original, read) in samples {
            for _ in 0..<20_000 {
                var bytes = original
                for _ in 0...next(3) { bytes[next(bytes.count)] = UInt8(next(256)) }
                _ = read(bytes)
            }
        }
    }

    // MARK: - In a file

    private func logical(_ kind: Int) -> B.Value { .fields([(kind, .fields([]))]) }
    private func rows(_ file: [UInt8]) throws -> [String] {
        let lines = try ParquetTable.text(of: ParquetSource(bytes: file), name: "t").split(separator: "\n")
        return lines[(lines.lastIndex { $0.allSatisfy { $0 == "-" || $0 == " " } }! + 1)...].map { $0.trimmingCharacters(in: .whitespaces) }
    }
    private func text(_ type: B.Value, _ value: [UInt8]) throws -> String { try rows(B.column(type, little(value.count, 4) + value, rows: 1))[0] }

    func testColumnsOfThem() throws {
        XCTAssertEqual(try text(B.leaf("v", 6, converted: 20), document([(0x10, "x", little(1, 4))])), "{\"x\": 1}")
        XCTAssertEqual(try text(B.leaf("v", 6, logical: logical(17)), shape(1, double(1) + double(2))), "POINT (1 2)")
        XCTAssertEqual(try text(B.leaf("v", 6, logical: logical(18)), shape(1, double(1) + double(2))), "POINT (1 2)")
        XCTAssertEqual(try text(B.leaf("v", 6, logical: logical(17)), [9, 9]), "0x0909", "wrong ones are shown as they are")
    }

    private func variantGroup(_ children: Int) -> B.Value { .fields([(3, .int(1)), (4, .text("v")), (5, .int(children)), (10, logical(16))]) }
    private func chunk(_ definitions: [Int], _ width: Int, _ data: [UInt8], repetitions: [Int]? = nil) -> B.Chunk {
        B.Chunk(pages: [B.dataPage((repetitions.map { B.levels($0, width: 1) } ?? []) + B.levels(definitions, width: width) + data, values: definitions.count)], values: definitions.count)
    }
    private func binaries(_ values: [UInt8]...) -> [UInt8] { values.flatMap { little($0.count, 4) + $0 } }

    func testVariantColumn() throws {
        let file = B.file(schema: [B.group("schema", 1), variantGroup(2), B.leaf("metadata", 6), B.leaf("value", 6)], groups: [B.Group(rows: 3, chunks: [
            chunk([1, 0, 1], 1, binaries(metadata(["a"]), metadata([]))), chunk([1, 0, 1], 1, binaries(object([(0, short("x"))]), [3 << 2, 5]))])])
        XCTAssertEqual(try rows(file), ["{\"a\": \"x\"}", "null", "5"])
        XCTAssertTrue(try ParquetTable.text(of: ParquetSource(bytes: file), name: "t").contains("v       variant\n"))
    }

    /// Shredded: numbers in a column of their own, other values in `value`.
    func testShreddedVariant() throws {
        let numbers = B.file(schema: [B.group("schema", 1), variantGroup(3), B.leaf("metadata", 6), B.leaf("value", 6, 1), B.leaf("typed_value", 2, 1)],
                             groups: [B.Group(rows: 3, chunks: [chunk([1, 1, 1], 1, binaries(metadata([]), metadata([]), metadata([]))),
                                                                chunk([1, 2, 1], 2, binaries(short("x"))), chunk([2, 1, 1], 2, little(42, 8))])])
        XCTAssertEqual(try rows(numbers), ["42", "\"x\"", "null"])

        // {a: 1, b: "x"} with a column for `a`; {b: "x"}; {a: "text"}.
        let object = B.file(
            schema: [B.group("schema", 1), variantGroup(3), B.leaf("metadata", 6), B.leaf("value", 6, 1), B.group("typed_value", 1, 1),
                     B.group("a", 2), B.leaf("value", 6, 1), B.leaf("typed_value", 2, 1)],
            groups: [B.Group(rows: 3, chunks: [
                chunk([1, 1, 1], 1, binaries(metadata(["b"]), metadata(["b"]), metadata([]))),
                chunk([2, 2, 1], 2, binaries(self.object([(0, short("x"))]), self.object([(0, short("x"))]))),
                chunk([2, 2, 3], 2, binaries(short("text"))), chunk([3, 2, 2], 2, little(1, 8))])])
        XCTAssertEqual(try rows(object), ["{\"a\": 1, \"b\": \"x\"}", "{\"b\": \"x\"}", "{\"a\": \"text\"}"])

        // [1, "x"]
        let list = B.file(
            schema: [B.group("schema", 1), variantGroup(3), B.leaf("metadata", 6), B.leaf("value", 6, 1), B.group("typed_value", 1, 1, converted: 3),
                     B.group("list", 1, 2), B.group("element", 2), B.leaf("value", 6, 1), B.leaf("typed_value", 2, 1)],
            groups: [B.Group(rows: 1, chunks: [chunk([1], 1, binaries(metadata([]))), chunk([1], 2, []),
                                               chunk([3, 4], 3, binaries(short("x")), repetitions: [0, 1]), chunk([4, 3], 3, little(1, 8), repetitions: [0, 1])])])
        XCTAssertEqual(try rows(list), ["[1, \"x\"]"])
    }

    /// A quote and the accent behind it are one character for Swift, but the quote still ends the text for a reader.
    func testAQuoteBeforeACombiningMarkIsEscapedToo() {
        XCTAssertEqual(ParquetFormat.quoted(Array("\"\u{301}x".utf8)[...], limit: 50), "\"\\\"\u{301}x\"")
    }
}
