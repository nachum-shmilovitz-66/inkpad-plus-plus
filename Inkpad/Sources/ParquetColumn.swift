import Foundation

/// What reading a file may cost. The defaults suit a view of the first rows.
struct ParquetLimits {
    /// Rows shown, and values read of one column (a row of a list column holds many).
    var rows = 10_000, entries = 1_000_000
    /// Columns shown, and cells in all.
    var columns = 1_000, cells = 500_000
    /// One page of a column, unpacked.
    #if os(iOS)
    var page = 64 << 20
    #else
    var page = 256 << 20
    #endif
    var dictionary = 4_000_000
    /// Bytes kept of the variants of one column.
    #if os(iOS)
    var raw = 16 << 20
    #else
    var raw = 64 << 20
    #endif
    /// Characters of one value, and bytes of the whole text.
    var cell = 200, text = 32 << 20
    var seconds: TimeInterval = 15
}

/// The first values of one column, as text, with the levels that say to which row each belongs.
struct ParquetColumn {
    /// Empty when every entry has a value, or when nothing repeats.
    var definitions: [UInt8] = [], repetitions: [UInt8] = []
    /// Only the values that exist: an entry below the leaf's own definition level has none.
    var values: [String] = []
    /// Rows complete in this column.
    var rows = 0
}

/// Reads one column of a file, page by page, until there are enough rows.
struct ParquetColumnReader {
    let source: ParquetSource, metadata: ParquetMetadata, leaf: ParquetNode
    let limits: ParquetLimits, deadline: Date

    private struct Page {
        var type = 0, size = 0, packedSize = 0
        var values = 0, encoding = 0, definitionEncoding = 3, repetitionEncoding = 3
        var definitionBytes = 0, repetitionBytes = 0, isPacked = true
    }

    /// The first `rows` rows; fewer only when the values of so many are more than `limits.entries`.
    func read(rows: Int) throws -> ParquetColumn {
        var column = ParquetColumn(), starts = 0, entries = 0, raw = 0
        let format = ParquetFormat(leaf, limit: limits.cell)
        groups: for group in metadata.rowGroups {
            let chunk = group.chunks[leaf.firstLeaf]
            guard !chunk.isEncrypted else { throw ParquetError.encrypted }
            guard !chunk.isElsewhere else { throw ParquetError.unsupported("a column kept in another file") }
            guard chunk.start >= 4, chunk.size >= 0, chunk.start <= source.size, chunk.size <= source.size - chunk.start else {
                throw ParquetError.damaged("the place of the column")
            }
            var position = chunk.start, seen = 0
            let end = chunk.start + chunk.size
            var dictionary: [String]?
            while seen < chunk.values, position < end {
                guard Date() < deadline else { throw ParquetError.slow }
                let (page, headerSize) = try header(at: position, end: end)
                position += headerSize
                guard page.packedSize <= end - position else { throw ParquetError.damaged("a page longer than its column") }
                defer { position += page.packedSize }
                switch page.type {
                case 2:
                    guard dictionary == nil, seen == 0 else { throw ParquetError.damaged("a second dictionary") }
                    guard page.values <= limits.dictionary, page.packedSize <= limits.page else { throw ParquetError.tooLarge("the dictionary of the column is") }
                    let bytes = try unpack(source.read(position, page.packedSize), to: page.size, codec: chunk.codec)
                    var decoder = ParquetDecoder(bytes: bytes, leaf: leaf, format: format)
                    dictionary = try decoder.plain(page.values)
                case 0, 3:
                    // One entry is one row, unless the column repeats: then a row ends where the next starts.
                    let wanted = min(page.values, leaf.repeating == 0 ? rows - starts : limits.entries - entries)
                    let before = column.values.count
                    try self.page(page, at: position, codec: chunk.codec, wanted: wanted, dictionary: dictionary, format: format, into: &column)
                    if leaf.isRaw {
                        raw += column.values[before...].reduce(0) { $0 + $1.utf8.count / 2 }
                        guard raw <= limits.raw else { throw ParquetError.tooLarge("its values are") }
                    }
                    entries += wanted
                    starts += leaf.repeating == 0 ? wanted : column.repetitions[(entries - wanted)...].reduce(0) { $0 + ($1 == 0 ? 1 : 0) }
                    seen += page.values
                    if leaf.repeating > 0, let first = column.repetitions.first, first != 0 { throw ParquetError.damaged("the levels of the column") }
                    if leaf.repeating == 0 ? starts >= rows : (starts > rows || entries >= limits.entries) { break groups }
                default: break  // an index page, or something newer
                }
            }
            guard seen >= chunk.values else { throw ParquetError.damaged("the column ends early") }
        }
        // The last row of a column that was cut at the limit is incomplete.
        let isCut = leaf.repeating > 0 && entries >= limits.entries
        column.rows = min(rows, isCut ? max(starts - 1, 0) : starts)
        return column
    }

    private func header(at position: Int, end: Int) throws -> (Page, Int) {
        // Statistics inside a header can be long; most headers take a few dozen bytes.
        for window in [512, 64 << 10, 16 << 20] {
            let count = min(window, end - position)
            var reader = ThriftReader(try source.read(position, count))
            do {
                let page = try Self.page(&reader)
                return (page, reader.position)
            } catch let error as ParquetError where error == ThriftReader.ranOut && count < end - position {
                continue
            }
        }
        throw ParquetError.damaged("a page")
    }

    private static func page(_ r: inout ThriftReader) throws -> Page {
        var page = Page()
        try r.fields { r, field, type in
            switch field {
            case 1: page.type = try r.int(type)
            case 2: page.size = try r.int(type)
            case 3: page.packedSize = try r.int(type)
            case 5 where type == 12:
                try r.fields { r, field, type in
                    switch field {
                    case 1: page.values = try r.int(type)
                    case 2: page.encoding = try r.int(type)
                    case 3: page.definitionEncoding = try r.int(type)
                    case 4: page.repetitionEncoding = try r.int(type)
                    default: try r.skip(type)
                    }
                }
            case 7 where type == 12:
                try r.fields { r, field, type in
                    switch field {
                    case 1: page.values = try r.int(type)
                    case 2: page.encoding = try r.int(type)
                    default: try r.skip(type)
                    }
                }
            case 8 where type == 12:
                try r.fields { r, field, type in
                    switch field {
                    case 1: page.values = try r.int(type)
                    case 4: page.encoding = try r.int(type)
                    case 5: page.definitionBytes = try r.int(type)
                    case 6: page.repetitionBytes = try r.int(type)
                    case 7: page.isPacked = try r.bool(type)
                    default: try r.skip(type)
                    }
                }
            default: try r.skip(type)
            }
        }
        // The format's own numbers have 32 bits; larger ones could overflow in a sum.
        guard [page.size, page.packedSize, page.values, page.definitionBytes, page.repetitionBytes].allSatisfy({ 0...Int(Int32.max) ~= $0 }) else {
            throw ParquetError.damaged("a page")
        }
        return page
    }

    private func unpack(_ bytes: [UInt8], to size: Int, codec: Int) throws -> [UInt8] {
        guard size <= limits.page else { throw ParquetError.tooLarge("a page of the column is") }
        do {
            switch codec {
            case 0: return bytes
            case 1: return try ParquetCodecs.snappy(bytes, size: size)
            case 2: return try ParquetCodecs.gzip(bytes, size: size)
            case 3: return try ParquetCodecs.lzo(bytes, size: size)
            case 4: return try ParquetCodecs.brotli(bytes, size: size)
            case 5: return try ParquetCodecs.lz4Hadoop(bytes, size: size)
            case 6: return try ParquetCodecs.zstd(bytes, size: size)
            case 7: return try ParquetCodecs.lz4Raw(bytes, size: size)
            default: throw ParquetError.unsupported("its kind of compression")
            }
        } catch is ParquetCodecs.Failure {
            throw ParquetError.damaged("compressed data")
        }
    }

    private func page(_ page: Page, at position: Int, codec: Int, wanted: Int, dictionary: [String]?, format: ParquetFormat,
                      into column: inout ParquetColumn) throws {
        guard page.packedSize <= limits.page else { throw ParquetError.tooLarge("a page of the column is") }
        var bytes = try source.read(position, page.packedSize)
        let repetitions: [UInt8], definitions: [UInt8], start: Int
        if page.type == 3 {
            // Version 2 keeps the levels in front, never compressed.
            let levels = page.repetitionBytes + page.definitionBytes
            guard levels <= bytes.count, levels <= page.size else { throw ParquetError.damaged("the levels of the column") }
            repetitions = try levelRuns(bytes[..<page.repetitionBytes], maximum: leaf.repeating, count: wanted)
            definitions = try levelRuns(bytes[page.repetitionBytes..<levels], maximum: leaf.definition, count: wanted)
            if page.isPacked, codec != 0 {
                let packed = Array(bytes[levels...])
                bytes = packed.isEmpty ? [] : try unpack(packed, to: page.size - levels, codec: codec)
                start = 0
            } else {
                start = levels
            }
        } else {
            bytes = try unpack(bytes, to: page.size, codec: codec)
            var next = 0
            repetitions = try levels(bytes, &next, encoding: page.repetitionEncoding, maximum: leaf.repeating, count: wanted, of: page.values)
            definitions = try levels(bytes, &next, encoding: page.definitionEncoding, maximum: leaf.definition, count: wanted, of: page.values)
            start = next
        }
        let present = leaf.definition == 0 ? wanted : definitions.reduce(0) { $0 + (Int($1) == leaf.definition ? 1 : 0) }
        column.repetitions += repetitions
        column.definitions += definitions
        guard present > 0 else { return }
        var decoder = ParquetDecoder(bytes: bytes, leaf: leaf, format: format)
        decoder.position = start
        column.values += try decoder.values(present, encoding: page.encoding, of: page.values, dictionary: dictionary)
    }

    /// Version 1: a length, then the runs; or, in very old files, plain bits.
    private func levels(_ bytes: [UInt8], _ next: inout Int, encoding: Int, maximum: Int, count: Int, of all: Int) throws -> [UInt8] {
        guard maximum > 0 else { return [] }
        let wrong = ParquetError.damaged("the levels of the column"), width = ParquetDecoder.bits(for: maximum)
        if encoding == 4 {
            let size = (all * width + 7) / 8
            guard size <= bytes.count - next else { throw wrong }
            defer { next += size }
            return try (0..<count).map { i in
                // The oldest encoding fills each byte from its highest bit.
                var level = 0
                for bit in i * width..<(i + 1) * width { level = level << 1 | Int(bytes[next + bit / 8] >> UInt8(7 - bit % 8)) & 1 }
                guard level <= maximum else { throw wrong }
                return UInt8(level)
            }
        }
        guard encoding == 3 else { throw ParquetError.unsupported("the encoding of its levels") }
        guard bytes.count - next >= 4 else { throw wrong }
        let size = Int(bytes[next]) | Int(bytes[next + 1]) << 8 | Int(bytes[next + 2]) << 16 | Int(bytes[next + 3]) << 24
        guard size <= bytes.count - next - 4 else { throw wrong }
        defer { next += 4 + size }
        return try levelRuns(bytes[(next + 4)..<(next + 4 + size)], maximum: maximum, count: count)
    }

    private func levelRuns(_ bytes: ArraySlice<UInt8>, maximum: Int, count: Int) throws -> [UInt8] {
        guard maximum > 0 else { return [] }
        return try ParquetDecoder.runs(bytes, width: ParquetDecoder.bits(for: maximum), count: count).map {
            guard $0 <= maximum else { throw ParquetError.damaged("the levels of the column") }
            return UInt8($0)
        }
    }
}

/// Decodes the values of one page.
struct ParquetDecoder {
    let bytes: [UInt8], leaf: ParquetNode, format: ParquetFormat
    var position = 0

    private static let ranOut = ParquetError.damaged("a page ends early")
    private var left: Int { bytes.count - position }

    init(bytes: [UInt8], leaf: ParquetNode, format: ParquetFormat) {
        self.bytes = bytes
        self.leaf = leaf
        self.format = format
    }

    static func bits(for maximum: Int) -> Int { Int.bitWidth - maximum.leadingZeroBitCount }

    /// `count` values; `all` is how many entries the page says it has.
    mutating func values(_ count: Int, encoding: Int, of all: Int, dictionary: [String]?) throws -> [String] {
        switch encoding {
        case 0: return try plain(count)
        case 2, 8:
            guard let dictionary else { throw ParquetError.damaged("its dictionary is missing") }
            guard let width = bytes[position...].first, width <= 32 else { throw Self.ranOut }
            return try Self.runs(bytes[(position + 1)...], width: Int(width), count: count).map {
                guard $0 < dictionary.count else { throw ParquetError.damaged("a value outside its dictionary") }
                return dictionary[$0]
            }
        case 3 where leaf.physical == .boolean:
            guard left >= 4 else { throw Self.ranOut }
            return try Self.runs(bytes[(position + 4)...], width: 1, count: count).map { format.bool($0 != 0) }
        case 5:
            guard leaf.physical == .int32 || leaf.physical == .int64 else { throw ParquetError.damaged("the encoding of its values") }
            let isShort = leaf.physical == .int32
            return try deltas(count, of: all).map { format.int(isShort ? Int64(Int32(truncatingIfNeeded: $0)) : $0) }
        case 6:
            let sizes = try lengths(all)
            guard count <= sizes.count else { throw Self.ranOut }
            return try sizes.prefix(count).map { format.bytes(bytes[try take($0)]) }
        case 7: return try prefixed(count, of: all)
        case 9: return try split(count)
        default: throw ParquetError.unsupported("the encoding of its values")
        }
    }

    private mutating func take(_ count: Int) throws -> Range<Int> {
        guard count >= 0, count <= left else { throw Self.ranOut }
        defer { position += count }
        return position..<position + count
    }

    private func little(_ start: Int, _ count: Int) -> UInt64 {
        var value: UInt64 = 0
        for i in (0..<count).reversed() { value = value << 8 | UInt64(bytes[start + i]) }
        return value
    }

    /// The size of a value of the leaf's type; nil when each has its own.
    private var width: Int? {
        switch leaf.physical {
        case .int32, .float: 4
        case .int64, .double: 8
        case .int96: 12
        case .fixedByteArray: leaf.typeLength
        default: nil
        }
    }

    mutating func plain(_ count: Int) throws -> [String] {
        guard count > 0 else { return [] }
        switch leaf.physical {
        case .boolean:
            guard count <= left * 8 else { throw Self.ranOut }
            return (0..<count).map { format.bool(bytes[position + $0 / 8] >> UInt8($0 % 8) & 1 != 0) }
        case .byteArray:
            guard count <= left / 4 else { throw Self.ranOut }
            return try (0..<count).map { _ in
                let size = Int(little(try take(4).lowerBound, 4))
                return format.bytes(bytes[try take(size)])
            }
        default:
            guard let width, width > 0 else { throw ParquetError.damaged("the length of its values") }
            guard count <= left / width else { throw Self.ranOut }
            return (0..<count).map { fixed(bytes[(position + $0 * width)..<(position + ($0 + 1) * width)]) }
        }
    }

    private func fixed(_ value: ArraySlice<UInt8>) -> String {
        func little() -> UInt64 { value.reversed().reduce(0) { $0 << 8 | UInt64($1) } }
        switch leaf.physical {
        case .int32: return format.int(Int64(Int32(truncatingIfNeeded: little())))
        case .int64: return format.int(Int64(bitPattern: little()))
        case .float: return format.float(Float(bitPattern: UInt32(truncatingIfNeeded: little())))
        case .double: return format.double(Double(bitPattern: little()))
        case .int96: return format.int96(value)
        default: return format.bytes(value)
        }
    }

    /// Byte stream split: the first byte of every value, then the second of every value, and so on.
    private func split(_ count: Int) throws -> [String] {
        guard let width, width > 0 else { throw ParquetError.damaged("the length of its values") }
        let stride = left / width
        guard count <= stride else { throw Self.ranOut }
        return (0..<count).map { i in fixed((0..<width).map { bytes[position + $0 * stride + i] }[...]) }
    }

    private mutating func varint() throws -> UInt64 {
        var value: UInt64 = 0
        for shift in stride(from: UInt64(0), to: 70, by: 7) {
            let b = bytes[try take(1).lowerBound]
            value |= UInt64(b & 0x7F) << shift
            if b < 0x80 { return value }
        }
        throw ParquetError.damaged("a number in a page")
    }

    private mutating func zigzag() throws -> Int64 {
        let n = try varint()
        return Int64(bitPattern: n >> 1) ^ -Int64(bitPattern: n & 1)
    }

    /// Delta binary packed: the first `count` numbers. With `count` as many as there are, `position`
    /// is behind them afterwards, where the byte array encodings go on.
    private mutating func deltas(_ count: Int, of all: Int) throws -> [Int64] {
        let wrong = ParquetError.damaged("numbers in a page")
        let block = try varint(), parts = try varint(), total = try varint()
        var value = try zigzag()
        guard block > 0, block <= 1 << 20, block % 8 == 0, parts > 0, parts <= block, block % parts == 0, (block / parts) % 8 == 0,
              total <= UInt64(all), count <= Int(total) else { throw wrong }
        guard count > 0 else { return [] }
        let perPart = Int(block / parts)
        var result = [value]
        result.reserveCapacity(min(count, 1 << 20))
        while result.count < count {
            let smallest = try zigzag()
            let widths = try take(Int(parts))
            for width in widths.map({ Int(bytes[$0]) }) where result.count < count {
                guard width <= 64 else { throw wrong }
                let start = try take(perPart / 8 * width).lowerBound
                for i in 0..<min(perPart, count - result.count) {
                    value = value &+ smallest &+ Int64(bitPattern: Self.packed(bytes, start: start, bit: i * width, width: width))
                    result.append(value)
                }
            }
        }
        return result
    }

    /// `width` bits from bit number `bit` on, the lowest first. The caller checked that they exist.
    private static func packed(_ bytes: [UInt8], start: Int, bit: Int, width: Int) -> UInt64 {
        var value: UInt64 = 0, done = 0
        while done < width {
            let at = bit + done, take = min(8 - at % 8, width - done)
            let bits = (bytes[start + at / 8] >> UInt8(at % 8)) & UInt8((1 << take) - 1)
            value |= UInt64(bits) << UInt64(done)
            done += take
        }
        return value
    }

    /// The lengths in front of the delta byte array encodings: all of them, since the texts follow.
    private mutating func lengths(_ all: Int) throws -> [Int] {
        var peek = self
        _ = try peek.varint()
        _ = try peek.varint()
        let total = try peek.varint()
        guard total <= UInt64(all) else { throw ParquetError.damaged("numbers in a page") }
        guard total <= 4_000_000 else { throw ParquetError.tooLarge("a page of the column is") }
        return try deltas(Int(total), of: all).map {
            guard $0 >= 0, $0 <= Int64(bytes.count) else { throw Self.ranOut }
            return Int($0)
        }
    }

    /// Delta byte array: each value shares its beginning with the one before.
    private mutating func prefixed(_ count: Int, of all: Int) throws -> [String] {
        let shared = try lengths(all), own = try lengths(all)
        guard shared.count == own.count, count <= own.count else { throw Self.ranOut }
        var last: [UInt8] = [], result: [String] = []
        for i in 0..<count {
            guard shared[i] <= last.count else { throw ParquetError.damaged("a text in a page") }
            last.removeLast(last.count - shared[i])
            last += bytes[try take(own[i])]
            result.append(format.bytes(last[...]))
        }
        return result
    }

    /// Parquet's mix of repeated values and bit-packed ones.
    static func runs(_ bytes: ArraySlice<UInt8>, width: Int, count: Int) throws -> [Int] {
        guard width > 0 else { return [Int](repeating: 0, count: count) }
        var result: [Int] = [], position = bytes.startIndex
        result.reserveCapacity(min(count, 1 << 20))
        let mask = (UInt64(1) << UInt64(width)) - 1
        while result.count < count {
            var head: UInt64 = 0, shift: UInt64 = 0
            while true {
                guard position < bytes.endIndex, shift < 63 else { throw ranOut }
                let b = bytes[position]
                position += 1
                head |= UInt64(b & 0x7F) << shift
                shift += 7
                if b < 0x80 { break }
            }
            let wanted = count - result.count
            if head & 1 == 0 {
                let size = (width + 7) / 8
                guard size <= bytes.endIndex - position else { throw ranOut }
                let value = (0..<size).reversed().reduce(0) { $0 << 8 | Int(bytes[position + $1]) }
                position += size
                result.append(contentsOf: repeatElement(value, count: Int(min(head >> 1, UInt64(wanted)))))
            } else {
                // Some writers leave out the unused end of the last run.
                let there = bytes.endIndex - position
                let packedValues = head >> 1 > UInt64(there) ? there * 8 / width : min(Int(head >> 1) * 8, there * 8 / width)
                var store: UInt64 = 0, stored = 0, next = position
                for _ in 0..<min(packedValues, wanted) {
                    while stored < width {
                        store |= UInt64(bytes[next]) << UInt64(stored)
                        next += 1
                        stored += 8
                    }
                    result.append(Int(store & mask))
                    store >>= UInt64(width)
                    stored -= width
                }
                if packedValues < wanted {
                    guard head >> 1 <= UInt64(there / width) else { throw ranOut }
                    position += Int(head >> 1) * width
                }
            }
        }
        return result
    }
}
