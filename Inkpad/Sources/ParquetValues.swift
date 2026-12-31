import Foundation

/// Values with a format of their own inside a Parquet column, as text: BSON documents, geometries (WKB)
/// and variants. Each gives nil for bytes that don't follow it; the caller shows those as they are.
///
/// Every step adds at least one character, and the text ends at the limit, so a wrong value (offsets that
/// lead to the same place again and again) can't take long.
struct ParquetValues {
    private struct Wrong: Error {}
    static let maximumDepth = 60

    private(set) var text = "", length = 0
    private let limit: Int
    var isFull: Bool { length > limit }

    private init(_ limit: Int) { self.limit = limit }

    private mutating func add(_ part: String) {
        text += part
        length += part.unicodeScalars.count
    }

    private mutating func quoted(_ value: ArraySlice<UInt8>) { add(ParquetFormat.quoted(value, limit: limit)) }

    private static func text(_ limit: Int, _ body: (inout ParquetValues) throws -> Void) -> String? {
        var values = ParquetValues(limit)
        do { try body(&values) } catch { return nil }
        return values.isFull ? String(String.UnicodeScalarView(values.text.unicodeScalars.prefix(limit))) + "…" : values.text
    }

    /// Reads from the front of some bytes.
    private struct Cursor {
        var rest: ArraySlice<UInt8>

        mutating func take(_ count: Int) throws -> ArraySlice<UInt8> {
            guard count >= 0, count <= rest.count else { throw Wrong() }
            defer { rest = rest.dropFirst(count) }
            return rest.prefix(count)
        }

        mutating func number(_ count: Int, bigEndian: Bool = false) throws -> UInt64 {
            let bytes = try take(count)
            return bigEndian ? bytes.reduce(0) { $0 << 8 | UInt64($1) } : bytes.reversed().reduce(0) { $0 << 8 | UInt64($1) }
        }

        mutating func byte() throws -> UInt8 { try take(1).first! }
        mutating func int32() throws -> Int { Int(Int32(truncatingIfNeeded: try number(4))) }
        mutating func int64() throws -> Int64 { Int64(bitPattern: try number(8)) }
        mutating func double(bigEndian: Bool = false) throws -> Double { Double(bitPattern: try number(8, bigEndian: bigEndian)) }

        /// Up to a zero byte.
        mutating func name() throws -> ArraySlice<UInt8> {
            guard let end = rest.firstIndex(of: 0) else { throw Wrong() }
            defer { rest = rest[(end + 1)...] }
            return rest[..<end]
        }
    }

    // MARK: - BSON

    static func bson(_ bytes: ArraySlice<UInt8>, limit: Int) -> String? {
        text(limit) { values in
            var cursor = Cursor(rest: bytes)
            try values.document(&cursor, isArray: false, depth: 0)
            guard values.isFull || cursor.rest.isEmpty else { throw Wrong() }
        }
    }

    private mutating func document(_ cursor: inout Cursor, isArray: Bool, depth: Int) throws {
        guard depth < Self.maximumDepth else { throw Wrong() }
        var peek = cursor
        var inside = Cursor(rest: try cursor.take(try peek.int32()))
        _ = try inside.int32()
        add(isArray ? "[" : "{")
        var isFirst = true
        while !isFull {
            let type = try inside.byte()
            if type == 0 { break }
            let name = try inside.name()
            if !isFirst { add(", ") }
            isFirst = false
            if !isArray {
                quoted(name)
                add(": ")
            }
            try element(type, &inside, depth)
        }
        add(isArray ? "]" : "}")
    }

    private mutating func element(_ type: UInt8, _ cursor: inout Cursor, _ depth: Int) throws {
        func text() throws -> ArraySlice<UInt8> {
            let bytes = try cursor.take(try cursor.int32())
            guard bytes.last == 0 else { throw Wrong() }
            return bytes.dropLast()
        }
        switch type {
        case 0x01: add("\(try cursor.double())")
        case 0x02, 0x0D, 0x0E: quoted(try text())
        case 0x03: try document(&cursor, isArray: false, depth: depth + 1)
        case 0x04: try document(&cursor, isArray: true, depth: depth + 1)
        case 0x05:
            let size = try cursor.int32()
            _ = try cursor.byte()  // the kind of the bytes
            add(ParquetFormat.hex(try cursor.take(size), limit: limit))
        case 0x06, 0x0A: add("null")
        case 0x07: add(ParquetFormat.hex(try cursor.take(12), limit: limit))
        case 0x08: add(try cursor.byte() == 0 ? "false" : "true")
        case 0x09: add(ParquetFormat.timestamp(try cursor.int64(), .millis))
        case 0x0B:
            let pattern = try cursor.name(), options = try cursor.name()
            add("/" + ParquetFormat.clean(String(decoding: pattern.prefix((limit + 1) * 4), as: UTF8.self), limit: limit) + "/"
                + ParquetFormat.clean(String(decoding: options.prefix(100), as: UTF8.self), limit: limit))
        case 0x0C:
            quoted(try text())
            add(" " + ParquetFormat.hex(try cursor.take(12), limit: limit))
        case 0x0F:
            _ = try cursor.int32()
            quoted(try text())
            add(" ")
            try document(&cursor, isArray: false, depth: depth + 1)
        case 0x10: add("\(try cursor.int32())")
        case 0x11: add("\(try cursor.number(8))")
        case 0x12: add("\(try cursor.int64())")
        case 0x13: add(Self.decimal128(low: try cursor.number(8), high: try cursor.number(8)))
        case 0x7F: add("MaxKey")
        case 0xFF: add("MinKey")
        default: throw Wrong()
        }
    }

    /// IEEE 754 decimal128 with a binary coefficient, as BSON has it.
    private static func decimal128(low: UInt64, high: UInt64) -> String {
        let isNegative = high >> 63 != 0, sign = isNegative ? "-" : ""
        if high >> 58 & 31 == 31 { return "nan" }
        if high >> 58 & 31 == 30 { return sign + "inf" }
        // A coefficient of the second form is larger than the format allows, and counts as zero.
        let isSecond = high >> 61 & 3 == 3
        let exponent = Int((isSecond ? high >> 47 : high >> 49) & 0x3FFF) - 6176
        let top = isSecond ? 0 : high & 0x1_FFFF_FFFF_FFFF
        let bytes = (0..<16).map { UInt8(truncatingIfNeeded: ($0 < 8 ? top : isSecond ? 0 : low) >> UInt64(56 - $0 % 8 * 8)) }
        let digits = ParquetFormat.magnitude(bytes[...])
        if exponent == 0 || -200 ... -1 ~= exponent { return ParquetFormat.decimal(digits, isNegative: isNegative, scale: -exponent) }
        return "\(sign)\(digits)E\(exponent > 0 ? "+" : "")\(exponent)"
    }

    // MARK: - Geometry

    /// Well-known binary as well-known text: "POINT (34.78 32.08)".
    static func geometry(_ bytes: ArraySlice<UInt8>, limit: Int) -> String? {
        text(limit) { values in
            var cursor = Cursor(rest: bytes)
            try values.shape(&cursor, depth: 0)
            guard values.isFull || cursor.rest.isEmpty else { throw Wrong() }
        }
    }

    private static let shapes = ["", "POINT", "LINESTRING", "POLYGON", "MULTIPOINT", "MULTILINESTRING", "MULTIPOLYGON", "GEOMETRYCOLLECTION"]

    /// `isPart`: of a MULTI… shape, which names the kind once for all its parts.
    private mutating func shape(_ cursor: inout Cursor, depth: Int, isPart: Bool = false) throws {
        guard depth < Self.maximumDepth else { throw Wrong() }
        let order = try cursor.byte()
        guard order <= 1 else { throw Wrong() }
        let big = order == 0, code = try cursor.number(4, bigEndian: big)
        // Z and M: the standard adds thousands to the kind, PostGIS sets its highest bits.
        let plain = Int(code & 0x1FFF_FFFF), kind = plain % 1000, group = plain / 1000
        guard 1...7 ~= kind, group <= 3 else { throw Wrong() }
        let hasZ = group == 1 || group == 3 || code & 0x8000_0000 != 0, hasM = group >= 2 || code & 0x4000_0000 != 0
        if code & 0x2000_0000 != 0 { _ = try cursor.take(4) }
        let size = 2 + (hasZ ? 1 : 0) + (hasM ? 1 : 0)
        if !isPart { add(Self.shapes[kind] + (hasZ || hasM ? " " : "") + (hasZ ? "Z" : "") + (hasM ? "M" : "") + " ") }

        func point(_ values: inout ParquetValues, _ cursor: inout Cursor) throws {
            let numbers = try (0..<size).map { _ in try cursor.double(bigEndian: big) }
            values.add(numbers.allSatisfy(\.isNaN) ? "EMPTY" : numbers.map(ParquetFormat.coordinate).joined(separator: " "))
        }
        func list(_ values: inout ParquetValues, _ cursor: inout Cursor, _ body: (inout ParquetValues, inout Cursor) throws -> Void) throws {
            let count = try cursor.number(4, bigEndian: big)
            guard count > 0 else { return values.add("EMPTY") }
            values.add("(")
            var next: UInt64 = 0
            while next < count, !values.isFull {
                if next > 0 { values.add(", ") }
                try body(&values, &cursor)
                next += 1
            }
            values.add(")")
        }
        switch kind {
        case 1:
            var peek = cursor
            let isEmpty = try (0..<size).allSatisfy { _ in try peek.double(bigEndian: big).isNaN }
            if !isEmpty { add("(") }
            try point(&self, &cursor)
            if !isEmpty { add(")") }
        case 2: try list(&self, &cursor, point)
        case 3: try list(&self, &cursor) { try list(&$0, &$1, point) }
        default: try list(&self, &cursor) { try $0.shape(&$1, depth: depth + 1, isPart: kind != 7) }
        }
    }

    // MARK: - Variant

    /// The names a variant's objects use, in the metadata that goes with each value.
    struct Names {
        private let bytes: ArraySlice<UInt8>, count: Int, offsetSize: Int

        init?(_ bytes: ArraySlice<UInt8>) {
            var cursor = Cursor(rest: bytes)
            guard let head = try? cursor.byte(), head & 15 == 1 else { return nil }
            offsetSize = Int(head >> 6) + 1
            guard let count = try? cursor.number(offsetSize), count < UInt64(cursor.rest.count) / UInt64(offsetSize) else { return nil }
            self.count = Int(count)
            self.bytes = cursor.rest
        }

        fileprivate func name(_ index: UInt64) throws -> ArraySlice<UInt8> {
            guard index < UInt64(count) else { throw Wrong() }
            var cursor = Cursor(rest: bytes.dropFirst(Int(index) * offsetSize))
            let start = try cursor.number(offsetSize), end = try cursor.number(offsetSize)
            let texts = bytes.dropFirst((count + 1) * offsetSize)
            guard start <= end, end <= UInt64(texts.count) else { throw Wrong() }
            return texts.dropFirst(Int(start)).prefix(Int(end - start))
        }
    }

    static func variant(_ bytes: ArraySlice<UInt8>, _ names: Names, limit: Int) -> String? {
        text(limit) { try $0.variant(bytes, names, depth: 0) }
    }

    /// The fields of an object, without its braces: what a partly shredded object keeps apart. Nil for another value.
    static func variantFields(_ bytes: ArraySlice<UInt8>, _ names: Names, limit: Int) -> String? {
        guard let first = bytes.first, first & 3 == 2 else { return nil }
        return text(limit) { try $0.object(bytes, names, depth: 0) }
    }

    private mutating func variant(_ bytes: ArraySlice<UInt8>, _ names: Names, depth: Int) throws {
        guard depth < Self.maximumDepth else { throw Wrong() }
        guard !isFull else { return }
        var cursor = Cursor(rest: bytes)
        let first = try cursor.byte(), head = Int(first >> 2)
        switch first & 3 {
        case 0: try primitive(head, &cursor)
        case 1: quoted(try cursor.take(head))
        case 2:
            add("{")
            try object(bytes, names, depth: depth)
            add("}")
        default:
            add("[")
            let size = head & 3 + 1, count = try cursor.number(head & 4 != 0 ? 4 : 1)
            guard count < UInt64(cursor.rest.count) else { throw Wrong() }
            let data = cursor.rest.dropFirst((Int(count) + 1) * size)
            var next: UInt64 = 0
            while next < count, !isFull {
                if next > 0 { add(", ") }
                let offset = try cursor.number(size)
                guard offset < UInt64(data.count) else { throw Wrong() }
                try variant(data.dropFirst(Int(offset)), names, depth: depth + 1)
                next += 1
            }
            add("]")
        }
    }

    private mutating func object(_ bytes: ArraySlice<UInt8>, _ names: Names, depth: Int) throws {
        var cursor = Cursor(rest: bytes)
        let head = Int(try cursor.byte() >> 2), offsetSize = head & 3 + 1, idSize = head >> 2 & 3 + 1
        let count = try cursor.number(head & 16 != 0 ? 4 : 1)
        guard count < UInt64(cursor.rest.count) else { throw Wrong() }
        var offsets = Cursor(rest: cursor.rest.dropFirst(Int(count) * idSize))
        let data = offsets.rest.dropFirst((Int(count) + 1) * offsetSize)
        var next: UInt64 = 0
        while next < count, !isFull {
            if next > 0 { add(", ") }
            quoted(try names.name(try cursor.number(idSize)))
            add(": ")
            let offset = try offsets.number(offsetSize)
            guard offset < UInt64(data.count) else { throw Wrong() }
            try variant(data.dropFirst(Int(offset)), names, depth: depth + 1)
            next += 1
        }
    }

    private mutating func primitive(_ type: Int, _ cursor: inout Cursor) throws {
        func decimal(_ size: Int) throws -> String {
            let scale = Int(try cursor.byte()), value = Array(try cursor.take(size).reversed())
            guard scale <= 38 else { throw Wrong() }
            return ParquetFormat.decimal(ParquetFormat.magnitude(value[...]), isNegative: value[0] >= 0x80, scale: scale)
        }
        switch type {
        case 0: add("null")
        case 1: add("true")
        case 2: add("false")
        case 3: add("\(Int8(bitPattern: try cursor.byte()))")
        case 4: add("\(Int16(truncatingIfNeeded: try cursor.number(2)))")
        case 5: add("\(try cursor.int32())")
        case 6: add("\(try cursor.int64())")
        case 7: add("\(try cursor.double())")
        case 8: add(try decimal(4))
        case 9: add(try decimal(8))
        case 10: add(try decimal(16))
        case 11: add(ParquetFormat.date(Int64(try cursor.int32())))
        // A column says in its type whether its times are UTC; a variant's value has to say it itself.
        case 12: add(ParquetFormat.timestamp(try cursor.int64(), .micros) + " UTC")
        case 13: add(ParquetFormat.timestamp(try cursor.int64(), .micros))
        case 14: add("\(Float(bitPattern: UInt32(truncatingIfNeeded: try cursor.number(4))))")
        case 15: add(ParquetFormat.hex(try cursor.take(try cursor.int32()), limit: limit))
        case 16: quoted(try cursor.take(try cursor.int32()))
        case 17: add(ParquetFormat.time(try cursor.int64(), .micros))
        case 18: add(ParquetFormat.timestamp(try cursor.int64(), .nanos) + " UTC")
        case 19: add(ParquetFormat.timestamp(try cursor.int64(), .nanos))
        case 20: add(ParquetFormat.uuid(try cursor.take(16)))
        default: throw Wrong()
        }
    }
}
