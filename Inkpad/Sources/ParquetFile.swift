import Foundation

/// #23: reading Parquet files, to show them as a table of text. Everything in such a file comes from
/// outside, so every number in it is checked against a limit and the bytes that are really there
/// before it is used; what doesn't fit throws a ParquetError.
enum ParquetError: LocalizedError, Equatable {
    case damaged(String)
    case unsupported(String)
    case tooLarge(String)
    case encrypted
    case slow

    /// The reason alone, for one column among others.
    var reason: String {
        switch self {
        case .damaged(let what): "damaged: \(what)"
        case .unsupported(let what): "\(what) isn't supported"
        case .tooLarge(let what): "\(what) too large"
        case .encrypted: "encrypted"
        case .slow: "reading it takes too long"
        }
    }

    var errorDescription: String? {
        switch self {
        case .damaged(let what): "This Parquet file is damaged or cut off (\(what)), so \(AppName.display) can't show its table."
        case .unsupported(let what): "\(AppName.display) can't show this Parquet file: \(what) isn't supported."
        case .tooLarge(let what): "\(AppName.display) can't show this Parquet file: \(what) too large."
        case .encrypted: "This Parquet file is encrypted, so \(AppName.display) can't show its table."
        case .slow: "Reading this Parquet file takes too long."
        }
    }
}

/// The bytes of a file, read piece by piece: a Parquet file can be many gigabytes, and a view of its
/// first rows needs only a few of them. Reads may come from several threads at once.
final class ParquetSource {
    let size: Int
    private let readBytes: (Int, UnsafeMutableRawBufferPointer) -> Int
    private let onClose: () -> Void

    /// Nil when it can't be opened or isn't a plain file.
    init?(url: URL) {
        // Not blocking: opening a named pipe would otherwise wait for its writer.
        let descriptor = open(url.path, O_RDONLY | O_NONBLOCK | O_CLOEXEC)
        guard descriptor >= 0 else { return nil }
        var info = stat()
        guard fstat(descriptor, &info) == 0, info.st_mode & S_IFMT == S_IFREG else { close(descriptor); return nil }
        size = Int(info.st_size)
        readBytes = { offset, buffer in pread(descriptor, buffer.baseAddress, buffer.count, off_t(offset)) }
        onClose = { close(descriptor) }
    }

    init(bytes: [UInt8]) {
        size = bytes.count
        readBytes = { offset, buffer in
            let end = min(offset + buffer.count, bytes.count)
            guard offset < end else { return 0 }
            buffer.copyBytes(from: bytes[offset..<end])
            return end - offset
        }
        onClose = {}
    }

    deinit { onClose() }

    /// Exactly `count` bytes at `offset`.
    func read(_ offset: Int, _ count: Int) throws -> [UInt8] {
        guard offset >= 0, count >= 0, offset <= size, count <= size - offset else { throw ParquetError.damaged("data outside the file") }
        guard count > 0 else { return [] }
        return try [UInt8](unsafeUninitializedCapacity: count) { buffer, done in
            while done < count {
                let n = readBytes(offset + done, UnsafeMutableRawBufferPointer(rebasing: UnsafeMutableRawBufferPointer(buffer)[done..<count]))
                if n < 0, errno == EINTR { continue }
                guard n > 0 else { throw ParquetError.damaged("the file became shorter") }
                done += n
            }
        }
    }
}

/// Thrift's compact protocol, in which Parquet writes its metadata.
struct ThriftReader {
    private let bytes: [UInt8]
    private(set) var position: Int
    private var depth = 0

    init(_ bytes: [UInt8], at position: Int = 0) {
        self.bytes = bytes
        self.position = position
    }

    static let ranOut = ParquetError.damaged("its description ends early")
    private static let wrong = ParquetError.damaged("its description")
    private var left: Int { bytes.count - position }

    private mutating func byte() throws -> UInt8 {
        guard position < bytes.count else { throw Self.ranOut }
        position += 1
        return bytes[position - 1]
    }

    mutating func varint() throws -> UInt64 {
        var value: UInt64 = 0
        for shift in stride(from: UInt64(0), to: 70, by: 7) {
            let b = try byte()
            value |= UInt64(b & 0x7F) << shift
            if b < 0x80 { return value }
        }
        throw Self.wrong
    }

    private mutating func zigzag() throws -> Int64 {
        let n = try varint()
        return Int64(bitPattern: n >> 1) ^ -Int64(bitPattern: n & 1)
    }

    /// Calls `body` with each field's number and type; it has to read or `skip` the value.
    mutating func fields(_ body: (inout ThriftReader, Int, UInt8) throws -> Void) throws {
        guard depth < 32 else { throw Self.wrong }
        depth += 1
        defer { depth -= 1 }
        var number = 0
        while true {
            let head = try byte()
            if head == 0 { return }
            if head >> 4 == 0 {
                guard let n = Int16(exactly: try zigzag()) else { throw Self.wrong }
                number = Int(n)
            } else {
                number += Int(head >> 4)
            }
            try body(&self, number, head & 15)
        }
    }

    /// A list's elements; `body` gets their type.
    mutating func list(_ type: UInt8, _ body: (inout ThriftReader, UInt8) throws -> Void) throws {
        guard type == 9 || type == 10 else { throw Self.wrong }
        let head = try byte()
        let count = head >> 4 == 15 ? try varint() : UInt64(head >> 4)
        guard count <= UInt64(left) else { throw Self.ranOut }  // an element takes a byte at least
        for _ in 0..<Int(count) { try body(&self, head & 15) }
    }

    mutating func int(_ type: UInt8) throws -> Int {
        switch type {
        case 3: return Int(Int8(bitPattern: try byte()))
        case 4, 5, 6: return Int(try zigzag())
        default: throw Self.wrong
        }
    }

    func bool(_ type: UInt8) throws -> Bool {
        guard type == 1 || type == 2 else { throw Self.wrong }
        return type == 1
    }

    mutating func text(_ type: UInt8) throws -> String {
        guard type == 8 else { throw Self.wrong }
        let count = try varint()
        guard count <= UInt64(left) else { throw Self.ranOut }
        defer { position += Int(count) }
        return String(decoding: bytes[position..<position + Int(count)], as: UTF8.self)
    }

    mutating func skip(_ type: UInt8, inList: Bool = false) throws {
        switch type {
        case 1, 2: if inList { _ = try byte() }
        case 3: _ = try byte()
        case 4, 5, 6: _ = try varint()
        case 7: try advance(8)
        case 8:
            let count = try varint()
            guard count <= UInt64(left) else { throw Self.ranOut }
            position += Int(count)
        case 9, 10:
            guard depth < 32 else { throw Self.wrong }
            depth += 1
            defer { depth -= 1 }
            try list(type) { try $0.skip($1, inList: true) }
        case 11:
            guard depth < 32 else { throw Self.wrong }
            depth += 1
            defer { depth -= 1 }
            let count = try varint()
            guard count <= UInt64(left) else { throw Self.ranOut }
            guard count > 0 else { return }
            let types = try byte()
            for _ in 0..<Int(count) {
                try skip(types >> 4, inList: true)
                try skip(types & 15, inList: true)
            }
        case 12: try fields { try $0.skip($2) }
        case 13: try advance(16)
        default: throw Self.wrong
        }
    }

    private mutating func advance(_ count: Int) throws {
        guard count <= left else { throw Self.ranOut }
        position += count
    }
}

/// How a column's stored values are to be read (Parquet's logical types, and the older converted types).
enum ParquetLogicalType: Equatable {
    enum Unit: Equatable { case millis, micros, nanos }
    case text, json, bson, list, map, date, uuid, float16, interval, empty, variant, geometry, geography
    case decimal(precision: Int, scale: Int)
    case time(Unit)
    case timestamp(Unit, utc: Bool)
    case integer(bits: Int, signed: Bool)
}

enum ParquetPhysicalType: Int {
    case boolean = 0, int32, int64, int96, float, double, byteArray, fixedByteArray
}

/// A column of the table, or a group of them.
final class ParquetNode {
    enum Repetition: Int { case required = 0, optional, repeated }
    let name: String
    let repetition: Repetition
    let physical: ParquetPhysicalType?  // nil for a group
    let typeLength: Int
    let logical: ParquetLogicalType?
    /// The levels at which a value of this node exists, and at which it repeats (Dremel's levels).
    let definition: Int, repeating: Int
    let firstLeaf: Int
    private let isInVariant: Bool
    fileprivate(set) var children: [ParquetNode] = []
    fileprivate(set) var leafCount = 1
    /// Part of a list, a map or a struct: its texts are put in quotes.
    let isNested: Bool
    /// Bytes of a variant: only together do its columns make a value, so they are kept as they are.
    let isRaw: Bool
    var leaves: Range<Int> { firstLeaf..<firstLeaf + leafCount }

    fileprivate init(_ element: ParquetMetadata.Element, parent: ParquetNode?, firstLeaf: Int) {
        name = element.name
        repetition = element.repetition
        physical = element.physical
        typeLength = element.typeLength
        logical = element.logical
        definition = (parent?.definition ?? 0) + (element.repetition == .required ? 0 : 1)
        repeating = (parent?.repeating ?? 0) + (element.repetition == .repeated ? 1 : 0)
        isInVariant = parent.map { $0.isInVariant || $0.logical == .variant } ?? false
        isRaw = isInVariant && element.physical == .byteArray && ["metadata", "value"].contains(element.name)
        isNested = parent != nil || element.repetition == .repeated || element.physical == nil
        self.firstLeaf = firstLeaf
    }
}

/// The description at the end of a Parquet file.
struct ParquetMetadata {
    struct Chunk {
        var codec = 0, values = 0, size = 0, dataOffset = 0
        var dictionaryOffset: Int?
        var isEncrypted = false, isElsewhere = false
        var start: Int { dictionaryOffset.map { $0 > 0 && $0 < dataOffset ? $0 : dataOffset } ?? dataOffset }
    }
    struct RowGroup { var rows = 0; var chunks: [Chunk] = [] }

    fileprivate struct Element {
        var name = "", repetition = ParquetNode.Repetition.required, physical: ParquetPhysicalType?
        var typeLength = 0, childCount = 0, converted: Int?, scale = 0, precision = 0, logical: ParquetLogicalType?
    }

    private(set) var rows = 0
    private(set) var rowGroupCount = 0
    /// Only those that hold the first rows; the others are counted.
    private(set) var rowGroups: [RowGroup] = []
    private(set) var createdBy = ""
    private(set) var fields: [ParquetNode] = []
    private(set) var leaves: [ParquetNode] = []

    static let magic = Array("PAR1".utf8), encryptedMagic = Array("PARE".utf8)
    static let maximumFooter = 128 << 20, maximumElements = 100_000, maximumDepth = 60

    /// Whether the file starts and ends like a Parquet file.
    static func isParquet(_ source: ParquetSource) -> Bool {
        guard source.size >= 12, let head = try? source.read(0, 4), let tail = try? source.read(source.size - 4, 4) else { return false }
        return (head == magic && (tail == magic || tail == encryptedMagic)) || (head == encryptedMagic && tail == encryptedMagic)
    }

    /// `firstRows`: how many rows will be read at most.
    init(_ source: ParquetSource, firstRows: Int) throws {
        guard Self.isParquet(source) else { throw ParquetError.damaged("no Parquet mark at its start and end") }
        let tail = try source.read(source.size - 8, 8)
        guard Array(tail[4...]) == Self.magic else { throw ParquetError.encrypted }
        let length = Int(tail[0]) | Int(tail[1]) << 8 | Int(tail[2]) << 16 | Int(tail[3]) << 24
        guard length > 0, length <= source.size - 12 else { throw ParquetError.damaged("the length of its description") }
        guard length <= Self.maximumFooter else { throw ParquetError.tooLarge("its description is") }
        var reader = ThriftReader(try source.read(source.size - 8 - length, length))

        var elements: [Element] = [], groups: [RowGroup] = [], groupCount = 0, rowsSoFar = 0, total = 0, creator = "", encrypted = false
        try reader.fields { r, field, type in
            switch field {
            case 2: try r.list(type) { r, type in
                guard elements.count < Self.maximumElements else { throw ParquetError.tooLarge("its number of columns is") }
                elements.append(try Self.element(&r, type))
            }
            case 3: total = try r.int(type)
            case 4: try r.list(type) { r, type in
                groupCount += 1
                guard rowsSoFar < firstRows else { return try r.skip(type) }
                let group = try Self.rowGroup(&r, type)
                rowsSoFar += group.rows
                if group.rows > 0 { groups.append(group) }
            }
            case 6: creator = try r.text(type)
            case 8: encrypted = true; try r.skip(type)
            default: try r.skip(type)
            }
        }
        guard total >= 0 else { throw ParquetError.damaged("its number of rows") }
        rows = total
        rowGroupCount = groupCount
        rowGroups = groups
        createdBy = creator
        try buildSchema(elements)
        guard groups.allSatisfy({ $0.chunks.count == leaves.count }) else {
            throw encrypted ? ParquetError.encrypted : ParquetError.damaged("the columns of a row group")
        }
    }

    private mutating func buildSchema(_ elements: [Element]) throws {
        let wrong = ParquetError.damaged("the description of its columns")
        guard let root = elements.first, root.childCount >= 0, root.childCount < elements.count else { throw wrong }
        var next = 1, leaves: [ParquetNode] = []
        /// The elements are listed depth first, each group with its number of children.
        func build(_ parent: ParquetNode?, _ depth: Int) throws -> ParquetNode {
            guard next < elements.count, depth < Self.maximumDepth else { throw wrong }
            let element = elements[next]
            next += 1
            let node = ParquetNode(element, parent: parent, firstLeaf: leaves.count)
            if element.physical != nil {
                leaves.append(node)
            } else {
                guard element.childCount > 0, element.childCount < elements.count else { throw wrong }
                for _ in 0..<element.childCount { node.children.append(try build(node, depth + 1)) }
                node.leafCount = leaves.count - node.firstLeaf
            }
            return node
        }
        for _ in 0..<root.childCount { fields.append(try build(nil, 0)) }
        guard next == elements.count else { throw wrong }
        self.leaves = leaves
    }

    private static func element(_ r: inout ThriftReader, _ type: UInt8) throws -> Element {
        guard type == 12 else { throw ParquetError.damaged("the description of its columns") }
        var e = Element()
        try r.fields { r, field, type in
            switch field {
            case 1:
                guard let physical = ParquetPhysicalType(rawValue: try r.int(type)) else { throw ParquetError.damaged("a column's type") }
                e.physical = physical
            case 2: e.typeLength = try r.int(type)
            case 3:
                guard let repetition = ParquetNode.Repetition(rawValue: try r.int(type)) else { throw ParquetError.damaged("a column's kind") }
                e.repetition = repetition
            case 4: e.name = try r.text(type)
            case 5: e.childCount = try r.int(type)
            case 6: e.converted = try r.int(type)
            case 7: e.scale = try r.int(type)
            case 8: e.precision = try r.int(type)
            case 10: e.logical = try logicalType(&r, type)
            default: try r.skip(type)
            }
        }
        if e.childCount > 0 { e.physical = nil }
        if e.logical == nil { e.logical = convertedType(e) }
        return e
    }

    private static func logicalType(_ r: inout ThriftReader, _ type: UInt8) throws -> ParquetLogicalType? {
        guard type == 12 else { throw ParquetError.damaged("a column's type") }
        var result: ParquetLogicalType?
        try r.fields { r, field, type in
            // Every member of this union is a struct, most of them without fields.
            var numbers: [Int: Int] = [:], flags: [Int: Bool] = [:], unit = ParquetLogicalType.Unit.millis
            guard type == 12 else { return try r.skip(type) }
            try r.fields { r, inner, type in
                switch type {
                case 1, 2: flags[inner] = try r.bool(type)
                case 3, 4, 5, 6: numbers[inner] = try r.int(type)
                case 12 where inner == 2 && (field == 7 || field == 8):
                    try r.fields { r, choice, type in
                        unit = choice == 3 ? .nanos : choice == 2 ? .micros : .millis
                        try r.skip(type)
                    }
                default: try r.skip(type)
                }
            }
            switch field {
            case 1, 4: result = .text
            case 2: result = .map
            case 3: result = .list
            case 5: result = .decimal(precision: numbers[2] ?? 0, scale: numbers[1] ?? 0)
            case 6: result = .date
            case 7: result = .time(unit)
            case 8: result = .timestamp(unit, utc: flags[1] ?? false)
            case 10: result = .integer(bits: numbers[1] ?? 64, signed: flags[2] ?? true)
            case 11: result = .empty
            case 12: result = .json
            case 13: result = .bson
            case 14: result = .uuid
            case 15: result = .float16
            case 16: result = .variant
            case 17: result = .geometry
            case 18: result = .geography
            default: break  // a newer one: the values are shown as they are stored
            }
        }
        return result
    }

    private static func convertedType(_ e: Element) -> ParquetLogicalType? {
        switch e.converted {
        case 0, 4: .text
        case 1, 2: .map
        case 3: .list
        case 5: .decimal(precision: e.precision, scale: e.scale)
        case 6: .date
        case 7: .time(.millis)
        case 8: .time(.micros)
        case 9: .timestamp(.millis, utc: true)
        case 10: .timestamp(.micros, utc: true)
        case 11: .integer(bits: 8, signed: false)
        case 12: .integer(bits: 16, signed: false)
        case 13: .integer(bits: 32, signed: false)
        case 14: .integer(bits: 64, signed: false)
        case 15: .integer(bits: 8, signed: true)
        case 16: .integer(bits: 16, signed: true)
        case 17: .integer(bits: 32, signed: true)
        case 18: .integer(bits: 64, signed: true)
        case 19: .json
        case 20: .bson
        case 21: .interval
        default: nil
        }
    }

    private static func rowGroup(_ r: inout ThriftReader, _ type: UInt8) throws -> RowGroup {
        guard type == 12 else { throw ParquetError.damaged("a row group") }
        var group = RowGroup()
        try r.fields { r, field, type in
            switch field {
            case 1: try r.list(type) { r, type in group.chunks.append(try chunk(&r, type)) }
            case 3: group.rows = try r.int(type)
            default: try r.skip(type)
            }
        }
        guard 0...(1 << 48) ~= group.rows else { throw ParquetError.damaged("the number of rows in a row group") }
        return group
    }

    private static func chunk(_ r: inout ThriftReader, _ type: UInt8) throws -> Chunk {
        guard type == 12 else { throw ParquetError.damaged("the place of a column") }
        var chunk = Chunk(), isDescribed = false
        try r.fields { r, field, type in
            switch field {
            case 1: chunk.isElsewhere = !(try r.text(type)).isEmpty
            case 3:
                guard type == 12 else { throw ParquetError.damaged("the place of a column") }
                isDescribed = true
                try r.fields { r, field, type in
                    switch field {
                    case 4: chunk.codec = try r.int(type)
                    case 5: chunk.values = try r.int(type)
                    case 7: chunk.size = try r.int(type)
                    case 9: chunk.dataOffset = try r.int(type)
                    case 11: chunk.dictionaryOffset = try r.int(type)
                    default: try r.skip(type)
                    }
                }
            case 8, 9: chunk.isEncrypted = true; try r.skip(type)
            default: try r.skip(type)
            }
        }
        if !isDescribed { chunk.isEncrypted = true }
        return chunk
    }
}
