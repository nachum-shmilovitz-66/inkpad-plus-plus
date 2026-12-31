import Foundation

/// The decompressors a Parquet file's pages need, in plain Swift: macOS, Linux and iOS share no
/// library that has them all. The files are untrusted, so a decoder either makes exactly the bytes the
/// page declares or throws. Two rules keep it so: every read goes through a checked reader, and every
/// write goes through `Output`, which never holds more than the declared size and grows only as bytes are made.
enum ParquetCodecs {
    enum Failure: Error, Equatable {
        case damaged(String)
        case tooLarge
    }

    /// Raw Snappy: the size as a varint, then literals and copies.
    static func snappy(_ input: [UInt8], size: Int) throws -> [UInt8] {
        try decode(input, size: size) { source, out in
            var declared = 0, shift = 0
            while true {
                let byte = try source.byte()
                declared |= Int(byte & 0x7F) << shift
                if byte < 0x80 { break }
                shift += 7
                guard shift < 35 else { throw Failure.damaged("has a broken size") }
            }
            guard declared == size else { throw Failure.damaged("declares another size") }
            while !source.isAtEnd {
                let tag = Int(try source.byte())
                switch tag & 3 {
                case 0:
                    var length = tag >> 2
                    if length >= 60 { length = try source.littleEndian(length - 59) }
                    try out.append(from: &source, count: length + 1)
                case 1:
                    let distance = (tag >> 5) << 8 | Int(try source.byte())
                    try out.copy(distance: distance, length: (tag >> 2) & 7 + 4, from: 0)
                case 2:
                    try out.copy(distance: try source.littleEndian(2), length: tag >> 2 + 1, from: 0)
                default:
                    try out.copy(distance: try source.littleEndian(4), length: tag >> 2 + 1, from: 0)
                }
            }
        }
    }

    /// Gzip members one after the other, or a zlib stream (some writers use it for the same codec).
    static func gzip(_ input: [UInt8], size: Int) throws -> [UInt8] {
        try decode(input, size: size) { source, out in
            if input[0] & 0x0F == 8 && input[0] >> 4 <= 7 && input.count > 1 && (Int(input[0]) << 8 | Int(input[1])) % 31 == 0 {
                guard input[1] & 0x20 == 0 else { throw Failure.damaged("uses a dictionary") }
                _ = try source.take(2)
                try inflate(&source, into: &out)
                let expected = UInt32(try source.littleEndian(4)).byteSwapped
                guard Checksum.adler32(out.bytes(from: 0)) == expected else { throw Failure.damaged("has a wrong checksum") }
                guard source.isAtEnd else { throw Failure.damaged("has data after its end") }
                return
            }
            repeat {
                try gzipHeader(&source)
                let start = out.count
                try inflate(&source, into: &out)
                guard try source.littleEndian(4) == Int(Checksum.crc32(out.bytes(from: start))) else { throw Failure.damaged("has a wrong checksum") }
                guard try source.littleEndian(4) == (out.count - start) & 0xFFFF_FFFF else { throw Failure.damaged("has a wrong size") }
            } while !source.isAtEnd
        }
    }

    /// One LZ4 block without a frame.
    static func lz4Raw(_ input: [UInt8], size: Int) throws -> [UInt8] {
        try decode(input, size: size) { source, out in try lz4Block(source, into: &out, from: 0) }
    }

    /// Parquet's deprecated LZ4 codec never said which framing it meant, so files have Hadoop's, LZ4's own or
    /// none. As Arrow does, Hadoop's is tried first: its sizes have to fit exactly, so nothing else passes for it.
    static func lz4Hadoop(_ input: [UInt8], size: Int) throws -> [UInt8] {
        if let bytes = try? decode(input, size: size, { try hadoopBlocks(&$0, into: &$1, lz4Block) }) { return bytes }
        // A raw block can't begin like a frame does: that would be a match before any output.
        if input.starts(with: [0x04, 0x22, 0x4D, 0x18]) { return try decode(input, size: size, lz4Frames) }
        return try lz4Raw(input, size: size)
    }

    /// LZO1X in Hadoop's framing, or without any.
    static func lzo(_ input: [UInt8], size: Int) throws -> [UInt8] {
        if let bytes = try? decode(input, size: size, { try hadoopBlocks(&$0, into: &$1, lzoBlock) }) { return bytes }
        return try decode(input, size: size) { source, out in try lzoBlock(source, into: &out, from: 0) }
    }

    /// One Brotli stream (RFC 7932).
    static func brotli(_ input: [UInt8], size: Int) throws -> [UInt8] {
        try decode(input, size: size) { source, out in
            var decoder = Brotli()
            try decoder.stream(&source, into: &out)
        }
    }

    /// Zstandard frames (RFC 8878) one after the other.
    static func zstd(_ input: [UInt8], size: Int) throws -> [UInt8] {
        try decode(input, size: size) { source, out in
            var decoder = Zstd()
            defer { decoder.free() }
            while !source.isAtEnd { try decoder.frame(&source, into: &out) }
        }
    }

    /// Runs one decoder and checks that it made the declared size. A page without values may have no bytes
    /// at all, not even the codec's own header, so nothing for nothing is fine.
    private static func decode(_ input: [UInt8], size: Int, _ body: (inout Source, inout Output) throws -> Void) throws -> [UInt8] {
        guard size >= 0 else { throw Failure.tooLarge }
        return try input.withUnsafeBytes { bytes in
            guard let base = bytes.baseAddress, !bytes.isEmpty else {
                guard size == 0 else { throw Failure.damaged("ends too early") }
                return []
            }
            var source = Source(base: base, end: bytes.count)
            var out = Output(limit: size)
            defer { out.free() }
            try body(&source, &out)
            guard out.count == size else { throw Failure.damaged("ends too early") }
            return [UInt8](out.bytes(from: 0))
        }
    }
}

// MARK: - Reading and writing

private typealias Failure = ParquetCodecs.Failure

/// A position in the input. Only `take` moves it, and never past the end.
private struct Source {
    let base: UnsafeRawPointer
    private(set) var position = 0
    let end: Int

    init(base: UnsafeRawPointer, end: Int) {
        self.base = base
        self.end = end
    }

    var isAtEnd: Bool { position == end }
    var left: Int { end - position }

    /// The next `count` bytes.
    @inline(__always)
    mutating func take(_ count: Int) throws -> UnsafeRawPointer {
        guard count >= 0, count <= end &- position else { throw Failure.damaged("ends too early") }
        defer { position &+= count }
        return base + position
    }

    /// The next `count` bytes as a source of their own.
    mutating func part(_ count: Int) throws -> Source { Source(base: try take(count), end: count) }

    @inline(__always)
    mutating func byte() throws -> UInt8 { try take(1).load(as: UInt8.self) }

    /// An unsigned number of 1 to 4 bytes.
    @inline(__always)
    mutating func littleEndian(_ count: Int) throws -> Int {
        let bytes = try take(count)
        var value = 0
        for i in 0..<count { value |= Int(bytes.load(fromByteOffset: i, as: UInt8.self)) &<< (8 &* i) }
        return value
    }

    mutating func bigEndian32() throws -> Int { Int(UInt32(truncatingIfNeeded: try littleEndian(4)).byteSwapped) }

    /// An unsigned number of 8 bytes; one that doesn't fit an Int can't be the size of anything here.
    mutating func size64() throws -> Int {
        guard let value = Int(exactly: loadLittleEndian64(try take(8))) else { throw Failure.tooLarge }
        return value
    }
}

@inline(__always)
private func loadLittleEndian64(_ pointer: UnsafeRawPointer) -> UInt64 { UInt64(littleEndian: pointer.loadUnaligned(as: UInt64.self)) }

@inline(__always)
private func loadLittleEndian32(_ pointer: UnsafeRawPointer) -> UInt32 { UInt32(littleEndian: pointer.loadUnaligned(as: UInt32.self)) }

/// The bytes made so far. The memory follows them (doubling, from at most 1 MB), not the declared size, and has
/// `slack` more bytes at its end, so that short copies can move whole 16-byte pieces.
private struct Output {
    private static let slack = 32
    let limit: Int
    private(set) var base: UnsafeMutableRawPointer
    private(set) var count = 0
    private var capacity: Int

    init(limit: Int) {
        self.limit = limit
        capacity = min(limit, 1 << 20)
        base = .allocate(byteCount: capacity + Output.slack, alignment: 16)
    }

    func free() { base.deallocate() }

    func bytes(from start: Int) -> UnsafeRawBufferPointer { UnsafeRawBufferPointer(start: base + start, count: count - start) }

    /// The last byte and the one before it; zeros before the start.
    var lastTwoBytes: (UInt8, UInt8) {
        (count > 0 ? base.load(fromByteOffset: count - 1, as: UInt8.self) : 0, count > 1 ? base.load(fromByteOffset: count - 2, as: UInt8.self) : 0)
    }

    /// Every write asks here first.
    @inline(__always)
    private mutating func makeRoom(_ length: Int) throws {
        guard length <= limit &- count else { throw Failure.tooLarge }
        if length > capacity &- count { grow(length) }
    }

    @inline(never)
    private mutating func grow(_ length: Int) {
        capacity = min(limit, max(capacity * 2, count + length))
        let larger = UnsafeMutableRawPointer.allocate(byteCount: capacity + Output.slack, alignment: 16)
        larger.copyMemory(from: base, byteCount: count)
        base.deallocate()
        base = larger
    }

    @inline(__always)
    mutating func append(_ byte: UInt8) throws {
        try makeRoom(1)
        base.storeBytes(of: byte, toByteOffset: count, as: UInt8.self)
        count &+= 1
    }

    mutating func append(repeating byte: UInt8, count length: Int) throws {
        try makeRoom(length)
        (base + count).initializeMemory(as: UInt8.self, repeating: byte, count: length)
        count &+= length
    }

    /// `length` bytes from memory in which `readable` bytes, no fewer, may be read.
    @inline(__always)
    mutating func append(_ bytes: UnsafeRawPointer, count length: Int, readable: Int) throws {
        try makeRoom(length)
        let target = base + count
        if length <= 16 && readable >= 16 {
            target.storeBytes(of: bytes.loadUnaligned(as: SIMD16<UInt8>.self), as: SIMD16<UInt8>.self)
        } else {
            target.copyMemory(from: bytes, byteCount: length)
        }
        count &+= length
    }

    @inline(__always)
    mutating func append(from source: inout Source, count length: Int) throws {
        let readable = source.left
        try append(try source.take(length), count: length, readable: readable)
    }

    /// Repeats `length` bytes from `distance` back, not from before `start`. The two may overlap: then the bytes
    /// repeat themselves.
    @inline(__always)
    mutating func copy(distance: Int, length: Int, from start: Int) throws {
        guard distance > 0, distance <= count &- start else { throw Failure.damaged("refers to data before its start") }
        try makeRoom(length)
        let target = base + count
        let source = UnsafeRawPointer(target - distance)
        count &+= length
        var done = 0
        if distance >= 16 {
            repeat {
                target.storeBytes(of: source.loadUnaligned(fromByteOffset: done, as: SIMD16<UInt8>.self), toByteOffset: done, as: SIMD16<UInt8>.self)
                done &+= 16
            } while done < length
        } else {
            // From `source` to `target + done` the pattern is complete, so each round can copy twice as much.
            while done < length {
                let piece = min(distance &+ done, length &- done)
                (target + done).copyMemory(from: source, byteCount: piece)
                done &+= piece
            }
        }
    }
}

// MARK: - LZ4 and LZO

extension ParquetCodecs {
    /// Hadoop's framing: the size of some output, then one or more blocks that make it, each after its own size.
    private static func hadoopBlocks(_ source: inout Source, into out: inout Output, _ block: (Source, inout Output, Int) throws -> Void) throws {
        while !source.isAtEnd {
            let goal = out.count + (try source.bigEndian32())
            if goal == out.count && source.isAtEnd { return }
            repeat {
                try block(try source.part(try source.bigEndian32()), &out, out.count)
            } while out.count < goal
            guard out.count == goal else { throw Failure.damaged("has a wrong size") }
        }
    }

    /// One LZO1X block. An instruction is a match, and its lowest bits (or those of the distance) say how many literals,
    /// 0 to 3, follow it; longer runs of literals are instructions too. What the smallest numbers mean depends on `literals`, how
    /// many came just before: 4 stands for a long run.
    private static func lzoBlock(_ block: Source, into out: inout Output, from start: Int) throws {
        var source = block, literals = 0
        var peek = source
        let first = Int(try peek.byte())
        if first > 17 {
            source = peek
            try out.append(from: &source, count: first - 17)
            literals = min(first - 17, 4)
        }
        while true {
            let code = Int(try source.byte())
            let length: Int, distance: Int, after: Int
            switch code {
            case 0..<16 where literals == 0:
                try out.append(from: &source, count: try lzoLength(code, 15, &source) + 3)
                literals = 4
                continue
            case 0..<16:
                length = literals == 4 ? 3 : 2
                distance = Int(try source.byte()) << 2 + code >> 2 + (literals == 4 ? 2049 : 1)
                after = code & 3
            case 16..<32:
                length = try lzoLength(code & 7, 7, &source) + 2
                let bits = try source.littleEndian(2)
                distance = 16384 + (code & 8) << 11 + bits >> 2
                if distance == 16384 {  // the end mark
                    guard source.isAtEnd else { throw Failure.damaged("has data after its end") }
                    return
                }
                after = bits & 3
            case 32..<64:
                length = try lzoLength(code & 31, 31, &source) + 2
                let bits = try source.littleEndian(2)
                distance = bits >> 2 + 1
                after = bits & 3
            default:
                length = code < 128 ? 3 + code >> 5 & 1 : 5 + code >> 5 & 3
                distance = Int(try source.byte()) << 3 + code >> 2 & 7 + 1
                after = code & 3
            }
            try out.copy(distance: distance, length: length, from: start)
            try out.append(from: &source, count: after)
            literals = after
        }
    }

    /// 0 means that the length is over `most`: each zero byte that follows adds 255, and the first other byte itself.
    @inline(__always)
    private static func lzoLength(_ bits: Int, _ most: Int, _ source: inout Source) throws -> Int {
        guard bits == 0 else { return bits }
        var length = most
        while true {
            let byte = try source.byte()
            if byte != 0 { return length &+ Int(byte) }
            length &+= 255
        }
    }

    /// One LZ4 block; its matches may reach back to `start` in the output.
    private static func lz4Block(_ block: Source, into out: inout Output, from start: Int) throws {
        var source = block
        while true {
            let token = Int(try source.byte())
            try out.append(from: &source, count: try lz4Length(token >> 4, &source))
            if source.isAtEnd { return }  // the last sequence has literals only
            let distance = try source.littleEndian(2)
            try out.copy(distance: distance, length: try lz4Length(token & 15, &source) + 4, from: start)
        }
    }

    /// 15 means that more bytes follow; at 255 each they can't overflow an Int.
    @inline(__always)
    private static func lz4Length(_ nibble: Int, _ source: inout Source) throws -> Int {
        var length = nibble
        guard length == 15 else { return length }
        while true {
            let byte = try source.byte()
            length &+= Int(byte)
            if byte != 255 { return length }
        }
    }

    private static func lz4Frames(_ source: inout Source, into out: inout Output) throws {
        while !source.isAtEnd {
            let magic = try source.littleEndian(4)
            if magic & ~15 == 0x184D_2A50 {  // a frame to skip
                _ = try source.take(try source.littleEndian(4))
                continue
            }
            guard magic == 0x184D_2204 else { throw Failure.damaged("isn't LZ4") }
            var descriptor = source
            let flags = try source.byte(), blockSizes = try source.byte()
            guard flags & 0xC2 == 0x40, blockSizes & 0x8F == 0, blockSizes >= 0x40 else { throw Failure.damaged("has a broken header") }
            guard flags & 1 == 0 else { throw Failure.damaged("uses a dictionary") }
            let contentSize = flags & 8 != 0 ? try source.size64() : nil
            let length = source.position - descriptor.position
            let sum = Checksum.xxh32(UnsafeRawBufferPointer(start: try descriptor.take(length), count: length))
            guard try source.byte() == UInt8(truncatingIfNeeded: sum >> 8) else { throw Failure.damaged("has a wrong checksum") }

            let largest = 1 << (8 + 2 * Int(blockSizes >> 4))
            let frameStart = out.count
            while true {
                let header = try source.littleEndian(4)
                if header == 0 { break }
                let block = try source.part(header & 0x7FFF_FFFF), start = out.count
                if header >> 31 == 1 {
                    try out.append(block.base, count: block.end, readable: block.end)
                } else {
                    try lz4Block(block, into: &out, from: flags & 0x20 != 0 ? start : frameStart)
                }
                guard out.count - start <= largest else { throw Failure.damaged("has a block that is too large") }
                if flags & 0x10 != 0 {
                    let sum = Checksum.xxh32(UnsafeRawBufferPointer(start: block.base, count: block.end))
                    guard try source.littleEndian(4) == Int(sum) else { throw Failure.damaged("has a wrong checksum") }
                }
            }
            if flags & 4 != 0 {
                guard try source.littleEndian(4) == Int(Checksum.xxh32(out.bytes(from: frameStart))) else { throw Failure.damaged("has a wrong checksum") }
            }
            if let contentSize, contentSize != out.count - frameStart { throw Failure.damaged("has a wrong size") }
        }
    }
}

// MARK: - Deflate

extension ParquetCodecs {
    private static func gzipHeader(_ source: inout Source) throws {
        var header = source
        guard try source.littleEndian(3) == 0x08_8B1F else { throw Failure.damaged("isn't gzip") }
        let flags = try source.byte()
        guard flags & 0xE0 == 0 else { throw Failure.damaged("has a broken header") }
        _ = try source.take(6)  // time, extra flags, system
        if flags & 4 != 0 { _ = try source.take(try source.littleEndian(2)) }
        for flag in [8, 16] as [UInt8] where flags & flag != 0 {  // name, comment
            while try source.byte() != 0 {}
        }
        if flags & 2 != 0 {
            let length = source.position - header.position
            let sum = Checksum.crc32(UnsafeRawBufferPointer(start: try header.take(length), count: length))
            guard try source.littleEndian(2) == Int(sum & 0xFFFF) else { throw Failure.damaged("has a wrong checksum") }
        }
    }

    /// One deflate stream (RFC 1951); leaves `source` after its last byte.
    private static func inflate(_ source: inout Source, into out: inout Output) throws {
        var bits = ForwardBits(source)
        let start = out.count
        var isLast = false, codes = PrefixCodes()
        while !isLast {
            isLast = try bits.take(1) == 1
            switch try bits.take(2) {
            case 0:
                source = bits.sourceAtNextByte()
                let length = try source.littleEndian(2)
                guard try source.littleEndian(2) == length ^ 0xFFFF else { throw Failure.damaged("has a broken block") }
                try out.append(from: &source, count: length)
                bits = ForwardBits(source)
            case 1:
                try inflateBlock(&bits, fixedCodes, into: &out, from: start)
            case 2:
                codes.removeAll()
                let roots = try deflateCodes(&bits, &codes)
                try inflateBlock(&bits, (codes, roots.literals, roots.distances), into: &out, from: start)
            default:
                throw Failure.damaged("has a broken block")
            }
        }
        source = bits.sourceAtNextByte()
    }

    private typealias DeflateCodes = (codes: PrefixCodes, literals: PrefixCodes.Root, distances: PrefixCodes.Root)

    /// The codes of blocks that bring none. They are complete, so making them can't fail.
    private static let fixedCodes: DeflateCodes? = {
        var codes = PrefixCodes()
        let lengths = [(144, 8), (112, 9), (24, 7), (8, 8)].flatMap { [Int](repeating: $0.1, count: $0.0) }
        guard let literals = try? codes.add(lengths, rootBits: 10), let distances = try? codes.add([Int](repeating: 5, count: 32), rootBits: 10) else { return nil }
        return (codes, literals, distances)
    }()

    /// The two codes at the start of a block, whose lengths are themselves coded.
    private static func deflateCodes(_ bits: inout ForwardBits, _ codes: inout PrefixCodes) throws -> (literals: PrefixCodes.Root, distances: PrefixCodes.Root) {
        let literalCount = try bits.take(5) + 257, distanceCount = try bits.take(5) + 1, lengthCount = try bits.take(4) + 4
        guard literalCount <= 286, distanceCount <= 30 else { throw Failure.damaged("has a broken code") }
        var lengths = [Int](repeating: 0, count: 19)
        for symbol in [16, 17, 18, 0, 8, 7, 9, 6, 10, 5, 11, 4, 12, 3, 13, 2, 14, 1, 15].prefix(lengthCount) {
            lengths[symbol] = try bits.take(3)
        }
        let code = try codes.add(lengths, rootBits: 7)
        lengths = []
        while lengths.count < literalCount + distanceCount {
            bits.refill()
            let symbol = try bits.symbol(codes, code)
            switch symbol {
            case 16:
                guard let last = lengths.last else { throw Failure.damaged("has a broken code") }
                lengths.append(contentsOf: repeatElement(last, count: 3 + (try bits.taken(2))))
            case 17: lengths.append(contentsOf: repeatElement(0, count: 3 + (try bits.taken(3))))
            case 18: lengths.append(contentsOf: repeatElement(0, count: 11 + (try bits.taken(7))))
            default: lengths.append(symbol)
            }
        }
        // Without a code for 256 the block could never end.
        guard lengths.count == literalCount + distanceCount, lengths[256] != 0 else { throw Failure.damaged("has a broken code") }
        return (try codes.add(lengths[..<literalCount], rootBits: 10, mayBeIncomplete: true),
                try codes.add(lengths[literalCount...], rootBits: 9, mayBeIncomplete: true))
    }

    private static func inflateBlock(_ reader: inout ForwardBits, _ block: DeflateCodes?, into out: inout Output, from start: Int) throws {
        guard let (codes, literals, distances) = block else { throw Failure.damaged("has a broken code") }
        var bits = reader  // a local copy stays in registers
        defer { reader = bits }
        try codes.cells.withUnsafeBufferPointer { cells in
            while true {
                if bits.count < 48 { bits.refill() }  // a match needs 48 bits at most
                var symbol = try bits.symbol(cells, literals)
                if symbol < 256 {
                    try out.append(UInt8(truncatingIfNeeded: symbol))
                    continue
                }
                if symbol == 256 { return }
                symbol -= 257
                guard symbol < matchLengths.count else { throw Failure.damaged("has a broken length") }
                let length = matchLengths[symbol].base + (try bits.taken(matchLengths[symbol].extra))
                symbol = try bits.symbol(cells, distances)
                guard symbol < matchDistances.count else { throw Failure.damaged("has a broken distance") }
                let distance = matchDistances[symbol].base + (try bits.taken(matchDistances[symbol].extra))
                try out.copy(distance: distance, length: length, from: start)
            }
        }
    }

    /// What a length symbol from 257 on, or a distance symbol, stands for: a base and the number of bits to add.
    private static let matchLengths = bases(from: 3, extra: [0, 0, 0, 0, 0, 0, 0, 0, 1, 1, 1, 1, 2, 2, 2, 2, 3, 3, 3, 3, 4, 4, 4, 4, 5, 5, 5, 5]) + [(258, 0)]
    private static let matchDistances = bases(from: 1, extra: [0, 0] + (0...13).flatMap { [$0, $0] })
}

// MARK: - Bits and prefix codes

/// Bits from the lowest of the first byte on. `bits` holds `count` of them, and above those either zeros or the
/// true bits that follow, so filling up may read the same byte twice.
private struct ForwardBits {
    private var source: Source
    private(set) var bits: UInt64 = 0
    private(set) var count = 0
    private var next = 0

    init(_ source: Source) {
        self.source = source
        next = source.position
    }

    /// At least 56 bits, or all that are left.
    @inline(__always)
    mutating func refill() {
        if source.end &- next >= 8 {
            bits |= loadLittleEndian64(source.base + next) &<< UInt64(truncatingIfNeeded: count)
            next &+= (63 &- count) &>> 3
            count |= 56
        } else {
            while count <= 56 && next < source.end {
                bits |= UInt64(source.base.load(fromByteOffset: next, as: UInt8.self)) &<< UInt64(truncatingIfNeeded: count)
                next &+= 1
                count &+= 8
            }
        }
    }

    /// The caller has checked that there are as many.
    @inline(__always)
    mutating func skip(_ length: Int) {
        bits &>>= UInt64(truncatingIfNeeded: length)
        count &-= length
    }

    /// Up to 24 bits, which the last `refill` has brought in.
    @inline(__always)
    mutating func taken(_ length: Int) throws -> Int {
        guard length <= count else { throw Failure.damaged("ends too early") }
        defer { skip(length) }
        return Int(truncatingIfNeeded: bits) & (1 &<< length &- 1)
    }

    mutating func take(_ length: Int) throws -> Int {
        refill()
        return try taken(length)
    }

    /// The next symbol of a code, from bits that the last `refill` has brought in.
    @inline(__always)
    mutating func symbol(_ cells: UnsafeBufferPointer<UInt32>, _ root: PrefixCodes.Root) throws -> Int {
        // `PrefixCodes.add` makes 2^bits cells at every place that it points to, so both indexes are inside.
        var cell = Int(cells[root.start &+ Int(truncatingIfNeeded: bits) & (1 &<< root.bits &- 1)])
        if cell & PrefixCodes.link != 0 {
            guard cell != PrefixCodes.unused else { throw Failure.damaged("has a broken code") }
            cell = Int(cells[cell &>> 8 &+ Int(truncatingIfNeeded: bits &>> UInt64(truncatingIfNeeded: root.bits)) & (1 &<< (cell & 15) &- 1)])
            guard cell != PrefixCodes.unused else { throw Failure.damaged("has a broken code") }
        }
        guard cell & 15 <= count else { throw Failure.damaged("ends too early") }
        skip(cell & 15)
        return cell &>> 8
    }

    mutating func symbol(_ codes: PrefixCodes, _ root: PrefixCodes.Root) throws -> Int {
        try codes.cells.withUnsafeBufferPointer { try symbol($0, root) }
    }

    /// Whether the bits up to the next whole byte are zeros, as Brotli wants them.
    var isPaddedWithZeros: Bool { bits & (1 << (count % 8) - 1) == 0 }

    /// The source from the first byte of which no bit was read.
    func sourceAtNextByte() -> Source {
        var rest = source
        // `next` counts every byte in `count`, so this is never negative nor past the end.
        _ = try? rest.take(next - count / 8 - source.position)
        return rest
    }
}

/// Canonical Huffman codes, as deflate and Brotli have them, all in one list of cells. A code begins with a table for its
/// first `bits` bits; codes that are longer go on in a second table.
private struct PrefixCodes {
    /// Where a code's first table begins; it has 2^bits cells.
    struct Root {
        var start = 0
        var bits = 0
    }

    /// Symbol << 8 | length, or for a second table: its start << 8 | `link` | its number of bits.
    private(set) var cells: [UInt32] = []
    static let link = 0x80
    static let unused = 0xFF

    mutating func removeAll() { cells.removeAll(keepingCapacity: true) }

    /// Adds a code that has a length, 0 (no code) to 15, for every symbol. Like zlib, `mayBeIncomplete` allows bit patterns without a
    /// symbol only when there is one symbol of one bit, or none at all.
    mutating func add(_ lengths: some Collection<Int>, rootBits: Int, mayBeIncomplete: Bool = false) throws -> Root {
        try add(lengths.enumerated().compactMap { $1 > 0 ? ($0, $1) : nil }, rootBits: rootBits, mayBeIncomplete: mayBeIncomplete)
    }

    /// The same for a list of the symbols that have a code, in their order. One symbol alone may have a length of 0: it takes no bits.
    mutating func add(_ codes: [(symbol: Int, length: Int)], rootBits: Int, mayBeIncomplete: Bool = false) throws -> Root {
        if codes.count == 1 && codes[0].length == 0 {
            cells.append(UInt32(codes[0].symbol << 8))
            return Root(start: cells.count - 1, bits: 0)
        }
        var counts = [Int](repeating: 0, count: 16), nextCode = counts
        for code in codes { counts[code.length] += 1 }
        var open = 1, longest = 0
        for length in 1...15 {
            nextCode[length] = (nextCode[length - 1] + counts[length - 1]) << 1
            open = open << 1 - counts[length]
            guard open >= 0 else { throw Failure.damaged("has a broken code") }
            if counts[length] > 0 { longest = length }
        }
        guard counts[0] == 0, open == 0 || (mayBeIncomplete && codes.count == counts[1]) else { throw Failure.damaged("has a broken code") }

        // A code's bits come with the highest first, so its place in a table is the code reversed.
        let places = codes.map { code in
            defer { nextCode[code.length] += 1 }
            var place = 0
            for bit in 0..<code.length where nextCode[code.length] >> bit & 1 == 1 { place |= 1 << (code.length - 1 - bit) }
            return place
        }
        let root = Root(start: cells.count, bits: min(longest, rootBits)), size = 1 << root.bits
        cells.append(contentsOf: repeatElement(UInt32(PrefixCodes.unused), count: size))
        if longest > root.bits {
            var deepest = [Int](repeating: 0, count: size)
            for (code, place) in zip(codes, places) { deepest[place & (size - 1)] = max(deepest[place & (size - 1)], code.length - root.bits) }
            for (place, bits) in deepest.enumerated() where bits > 0 {
                cells[root.start + place] = UInt32(cells.count << 8 | PrefixCodes.link | bits)
                cells.append(contentsOf: repeatElement(UInt32(PrefixCodes.unused), count: 1 << bits))
            }
        }
        for (code, place) in zip(codes, places) {
            var index = root.start + place, end = root.start + size, step = 1 << code.length
            if code.length > root.bits {
                let table = Int(cells[root.start + place & (size - 1)])
                index = table >> 8 + place >> root.bits
                end = table >> 8 + 1 << (table & 15)
                step = 1 << (code.length - root.bits)
            }
            while index < end {
                cells[index] = UInt32(code.symbol << 8 | code.length)
                index += step
            }
        }
        return root
    }
}

/// Bases that follow each other without a gap, as the tables of deflate, Brotli and Zstandard do.
private func bases(from first: Int, extra: [Int]) -> [(base: Int, extra: Int)] {
    var next = first
    return extra.map { extra in
        defer { next += 1 << extra }
        return (next, extra)
    }
}

// MARK: - Brotli

private struct Brotli {
    /// One of the three kinds of blocks a meta-block is divided into: literals, commands and distances each have their own.
    private struct Blocks {
        var types = 1
        var typeCode = PrefixCodes.Root(), countCode = PrefixCodes.Root()
        var current = 0, previous = 1
        /// How many symbols the current block still has.
        var left = Int.max
    }

    /// All codes of a meta-block, and where each begins.
    private var codes = PrefixCodes()
    private var literalCodes: [PrefixCodes.Root] = [], commandCodes: [PrefixCodes.Root] = [], distanceCodes: [PrefixCodes.Root] = []
    private var word: [UInt8] = []
    /// The last four distances, the latest first.
    private var recent = (4, 11, 15, 16)

    private static let rootBits = 9
    private static let insertLengths = bases(from: 0, extra: [0, 0, 0, 0, 0, 0, 1, 1, 2, 2, 3, 3, 4, 4, 5, 5, 6, 7, 8, 9, 10, 12, 14, 24])
    private static let copyLengths = bases(from: 2, extra: [0, 0, 0, 0, 0, 0, 0, 0, 1, 1, 2, 2, 3, 3, 4, 4, 5, 5, 6, 7, 8, 9, 10, 24])
    private static let blockCounts = bases(from: 1, extra: [2, 2, 2, 2, 3, 3, 3, 3, 4, 4, 4, 4, 5, 5, 5, 5, 6, 6, 7, 8, 9, 10, 11, 12, 13, 24])
    /// For each 64 commands: where their insert and copy lengths begin in the lists above.
    private static let commandGroups = [(0, 0), (0, 8), (0, 0), (0, 8), (8, 0), (8, 8), (0, 16), (16, 0), (8, 16), (16, 8), (16, 16)]

    /// For each context mode, what the last byte (256 numbers) and the one before it (256 more) add to a literal's context.
    private static let contexts: [UInt8] = {
        var table: [UInt8] = []
        let all = 0..<256
        table += all.map { UInt8($0 & 63) } + all.map { _ in 0 }  // the lowest 6 bits
        table += all.map { UInt8($0 >> 2) } + all.map { _ in 0 }  // the highest 6 bits
        // UTF-8: the kind of character, finer for the last byte.
        table += [0, 0, 0, 0, 0, 0, 0, 0, 0, 4, 4, 0, 0, 4, 0, 0] + [UInt8](repeating: 0, count: 16)
        table += [8, 12, 16, 12, 12, 20, 12, 16, 24, 28, 12, 12, 32, 12, 36, 12, 44, 44, 44, 44, 44, 44, 44, 44, 44, 44, 32, 32, 24, 40, 28, 12]
        for (vowel, other) in [(48, 52), (56, 60)] as [(UInt8, UInt8)] {
            table += [12] + (1...26).map { [1, 5, 9, 15, 21].contains($0) ? vowel : other } + [24, 12, 28, 12, vowel == 48 ? 12 : 0]
        }
        table += (128..<256).map { UInt8($0 & 1 + ($0 < 192 ? 0 : 2)) }
        table += all.map { byte in
            switch UInt8(byte) {
            case 0...32, 127..<224: return 0
            case UInt8(ascii: "a")...UInt8(ascii: "z"): return 3
            case UInt8(ascii: "0")...UInt8(ascii: "9"), UInt8(ascii: "A")...UInt8(ascii: "Z"), 224...: return 2
            default: return 1
            }
        }
        // Signed numbers: how far the byte is from 0.
        let sizes = all.map { byte -> UInt8 in
            switch byte {
            case 0: return 0
            case 1..<16: return 1
            case 16..<64: return 2
            case 64..<128: return 3
            case 128..<192: return 4
            case 192..<240: return 5
            case 240..<255: return 6
            default: return 7
            }
        }
        return table + sizes.map { $0 << 3 } + sizes
    }()

    mutating func stream(_ source: inout Source, into out: inout Output) throws {
        var bits = ForwardBits(source)
        let window = 1 << (try windowBits(&bits)) - 16
        var isLast = false
        while !isLast {
            isLast = try bits.take(1) == 1
            if isLast, try bits.take(1) == 1 { break }
            let nibbles = try bits.take(2) + 4
            if nibbles == 7 {  // data that isn't part of the output
                guard try bits.take(1) == 0 else { throw Failure.damaged("has a broken block") }
                let count = try bits.take(2)
                let skipped = try number(&bits, pieces: count, of: 8)
                guard bits.isPaddedWithZeros else { throw Failure.damaged("has a broken block") }
                source = bits.sourceAtNextByte()
                _ = try source.take(count == 0 ? 0 : skipped + 1)
                bits = ForwardBits(source)
                continue
            }
            let length = try number(&bits, pieces: nibbles, of: 4) + 1
            if !isLast, try bits.take(1) == 1 {  // not compressed
                guard bits.isPaddedWithZeros else { throw Failure.damaged("has a broken block") }
                source = bits.sourceAtNextByte()
                try out.append(from: &source, count: length)
                bits = ForwardBits(source)
            } else {
                guard length <= out.limit - out.count else { throw Failure.tooLarge }
                try metaBlock(&bits, length: length, window: window, into: &out)
            }
        }
        guard bits.isPaddedWithZeros else { throw Failure.damaged("has a broken end") }
        source = bits.sourceAtNextByte()
        guard source.isAtEnd else { throw Failure.damaged("has data after its end") }
    }

    private func windowBits(_ bits: inout ForwardBits) throws -> Int {
        if try bits.take(1) == 0 { return 16 }
        let large = try bits.take(3)
        if large > 0 { return 17 + large }
        let small = try bits.take(3)
        guard small != 1 else { throw Failure.damaged("has an unknown window") }  // an extension the RFC doesn't have
        return small == 0 ? 17 : 8 + small
    }

    /// A number in several pieces, the lowest first. The last one of more than the usual number may not be 0.
    private func number(_ bits: inout ForwardBits, pieces: Int, of width: Int) throws -> Int {
        var value = 0
        for piece in 0..<pieces {
            let part = try bits.take(width)
            if piece > 0 && piece == pieces - 1 && part == 0 && (width == 8 || pieces > 4) { throw Failure.damaged("has a broken block") }
            value |= part << (piece * width)
        }
        return value
    }

    // MARK: Codes

    /// 1 to 256.
    private func typeCount(_ bits: inout ForwardBits) throws -> Int {
        guard try bits.take(1) == 1 else { return 1 }
        let length = try bits.take(3)
        return 1 << length + 1 + (try bits.take(length))
    }

    /// The description of a code for `symbols` symbols, at least two.
    private mutating func readCode(_ bits: inout ForwardBits, symbols: Int) throws -> PrefixCodes.Root {
        let kind = try bits.take(2)
        if kind == 1 {  // up to four symbols, by their numbers
            let count = try bits.take(2) + 1, width = highestBit(symbols - 1) + 1
            var list: [Int] = []
            for _ in 0..<count {
                let symbol = try bits.take(width)
                guard symbol < symbols, !list.contains(symbol) else { throw Failure.damaged("has a broken code") }
                list.append(symbol)
            }
            var lengths = [[0], [1, 1], [1, 2, 2], [2, 2, 2, 2]][count - 1]
            if count == 4, try bits.take(1) == 1 { lengths = [1, 2, 3, 3] }
            return try codes.add(zip(list, lengths).map { ($0, $1) }.sorted { $0.0 < $1.0 }, rootBits: Brotli.rootBits)
        }

        // The lengths of the code are coded too. That code's own lengths come in a fixed one.
        var lengthCodes: [(symbol: Int, length: Int)] = [], space = 32
        for symbol in [1, 2, 3, 4, 0, 5, 17, 6, 16, 7, 8, 9, 10, 11, 12, 13, 14, 15].dropFirst(kind) where space > 0 {
            bits.refill()
            let next = Int(truncatingIfNeeded: bits.bits & 15)
            _ = try bits.taken([2, 2, 2, 3, 2, 2, 2, 4, 2, 2, 2, 3, 2, 2, 2, 4][next])
            let length = [0, 4, 3, 2, 0, 4, 3, 1, 0, 4, 3, 2, 0, 4, 3, 5][next]
            guard length > 0 else { continue }
            lengthCodes.append((symbol, length))
            space -= 32 >> length
        }
        guard space == 0 || lengthCodes.count == 1 else { throw Failure.damaged("has a broken code") }
        if lengthCodes.count == 1 { lengthCodes[0].length = 0 }
        var lengthCells = PrefixCodes()
        let lengthRoot = try lengthCells.add(lengthCodes.sorted { $0.symbol < $1.symbol }, rootBits: 5)

        var list: [(symbol: Int, length: Int)] = []
        var symbol = 0, last = 8, repeated = 0, repeatedLength = 0
        space = 1 << 15
        while symbol < symbols && space > 0 {
            bits.refill()
            var length = try bits.symbol(lengthCells, lengthRoot), count = 1
            if length < 16 {
                repeated = 0
                if length > 0 { last = length }
            } else {
                // 16 repeats the last length, 17 a zero. The same again right after it makes the count larger.
                let extra = length - 14
                length = length == 16 ? last : 0
                if repeatedLength != length { repeated = 0 }
                repeatedLength = length
                let before = repeated
                repeated = (repeated > 0 ? (repeated - 2) << extra : 0) + (try bits.taken(extra)) + 3
                count = repeated - before
                guard count <= symbols - symbol else { throw Failure.damaged("has a broken code") }
            }
            if length > 0 {
                for offset in 0..<count { list.append((symbol + offset, length)) }
                space -= count << (15 - length)
            }
            symbol += count
        }
        guard space == 0 else { throw Failure.damaged("has a broken code") }
        return try codes.add(list, rootBits: Brotli.rootBits)
    }

    private mutating func readBlocks(_ bits: inout ForwardBits) throws -> Blocks {
        var blocks = Blocks()
        blocks.types = try typeCount(&bits)
        if blocks.types > 1 {
            blocks.typeCode = try readCode(&bits, symbols: blocks.types + 2)
            blocks.countCode = try readCode(&bits, symbols: Brotli.blockCounts.count)
            blocks.left = try blockCount(&bits, blocks)
        }
        return blocks
    }

    private func blockCount(_ bits: inout ForwardBits, _ blocks: Blocks) throws -> Int {
        bits.refill()
        let (base, extra) = Brotli.blockCounts[try bits.symbol(codes, blocks.countCode)]
        return base + (try bits.taken(extra))
    }

    /// Begins the next block when the current one has no symbols left.
    private func nextBlock(_ bits: inout ForwardBits, _ blocks: inout Blocks) throws {
        bits.refill()
        let code = try bits.symbol(codes, blocks.typeCode)
        let next = code == 0 ? blocks.previous : code == 1 ? blocks.current + 1 : code - 2
        blocks.previous = blocks.current
        blocks.current = next == blocks.types ? 0 : next
        blocks.left = try blockCount(&bits, blocks)
    }

    /// Which code each context uses, and how many codes there are.
    private mutating func readContextMap(_ bits: inout ForwardBits, size: Int) throws -> (map: [UInt8], codes: Int) {
        let count = try typeCount(&bits)
        guard count > 1 else { return ([UInt8](repeating: 0, count: size), 1) }
        let runs = try bits.take(1) == 1 ? try bits.take(4) + 1 : 0
        let code = try readCode(&bits, symbols: count + runs)
        var map = [UInt8](repeating: 0, count: size), index = 0
        try codes.cells.withUnsafeBufferPointer { cells in
            while index < size {
                bits.refill()
                let symbol = try bits.symbol(cells, code)
                if symbol == 0 || symbol > runs {
                    if symbol > 0 { map[index] = UInt8(symbol - runs) }
                    index += 1
                } else {  // a run of zeros
                    index += 1 << symbol + (try bits.taken(symbol))
                    guard index <= size else { throw Failure.damaged("has a broken code") }
                }
            }
        }
        if try bits.take(1) == 1 {  // each number is a place in a list whose used entries move to the front
            var order = (0..<256).map { UInt8($0) }
            order.withUnsafeMutableBytes { order in
                guard let base = order.baseAddress else { return }
                for index in map.indices {
                    let place = Int(map[index]), value = order[place]  // `place` is a byte, and there are 256 entries
                    map[index] = value
                    if place > 0 {
                        (base + 1).copyMemory(from: base, byteCount: place)
                        order[0] = value
                    }
                }
            }
        }
        return (map, count)
    }

    // MARK: Data

    private mutating func metaBlock(_ reader: inout ForwardBits, length: Int, window: Int, into out: inout Output) throws {
        var bits = reader
        codes.removeAll()
        var literals = try readBlocks(&bits), commands = try readBlocks(&bits), distances = try readBlocks(&bits)
        let postfix = try bits.take(2), direct = try bits.take(4) << postfix
        var modes: [Int] = []
        for _ in 0..<literals.types { modes.append(try bits.take(2)) }
        let (literalMap, literalCount) = try readContextMap(&bits, size: literals.types * 64)
        let (distanceMap, distanceCount) = try readContextMap(&bits, size: distances.types * 4)
        literalCodes.removeAll(keepingCapacity: true)
        commandCodes.removeAll(keepingCapacity: true)
        distanceCodes.removeAll(keepingCapacity: true)
        for _ in 0..<literalCount { literalCodes.append(try readCode(&bits, symbols: 256)) }
        for _ in 0..<commands.types { commandCodes.append(try readCode(&bits, symbols: 704)) }
        for _ in 0..<distanceCount { distanceCodes.append(try readCode(&bits, symbols: 16 + direct + 48 << postfix)) }
        // Many blocks use one code for all contexts, and then need no context.
        let hasOneCode = (0..<literals.types).map { type in literalMap[type * 64..<type * 64 + 64].allSatisfy { $0 == literalMap[type * 64] } }

        var left = length
        try codes.cells.withUnsafeBufferPointer { cells in
            while left > 0 {
                if commands.left == 0 { try nextBlock(&bits, &commands) }
                commands.left -= 1
                bits.refill()
                let command = try bits.symbol(cells, commandCodes[commands.current])
                let group = Brotli.commandGroups[command >> 6]
                let insert = Brotli.insertLengths[group.0 + command >> 3 & 7], copy = Brotli.copyLengths[group.1 + command & 7]
                var insertLength = insert.base + (try bits.taken(insert.extra))
                bits.refill()
                let copyLength = copy.base + (try bits.taken(copy.extra))

                guard insertLength <= left else { throw Failure.damaged("has a block that is too large") }
                left -= insertLength
                while insertLength > 0 {
                    if literals.left == 0 { try nextBlock(&bits, &literals) }
                    let count = min(insertLength, literals.left), first = literals.current * 64
                    literals.left -= count
                    insertLength -= count
                    if hasOneCode[literals.current] {
                        let code = literalCodes[Int(literalMap[first])]
                        for _ in 0..<count {
                            if bits.count < 15 { bits.refill() }
                            try out.append(UInt8(truncatingIfNeeded: try bits.symbol(cells, code)))
                        }
                    } else {
                        var (last, before) = out.lastTwoBytes
                        let table = modes[literals.current] * 512
                        for _ in 0..<count {
                            if bits.count < 15 { bits.refill() }
                            let context = Brotli.contexts[table + Int(last)] | Brotli.contexts[table + 256 + Int(before)]
                            let byte = UInt8(truncatingIfNeeded: try bits.symbol(cells, literalCodes[Int(literalMap[first + Int(context)])]))
                            try out.append(byte)
                            (last, before) = (byte, last)
                        }
                    }
                }
                if left == 0 { break }  // the last command's copy doesn't count

                var distance = recent.0, isNew = false
                if command >= 128 {
                    if distances.left == 0 { try nextBlock(&bits, &distances) }
                    distances.left -= 1
                    bits.refill()
                    let code = try bits.symbol(cells, distanceCodes[Int(distanceMap[distances.current * 4 + min(copyLength, 5) - 2])])
                    distance = try self.distance(code, &bits, postfix: postfix, direct: direct)
                    isNew = code != 0
                }
                let reach = min(window, out.count)
                if distance <= reach {
                    guard copyLength <= left else { throw Failure.damaged("has a block that is too large") }
                    try out.copy(distance: distance, length: copyLength, from: 0)
                    left -= copyLength
                    if isNew { recent = (distance, recent.0, recent.1, recent.2) }
                } else {  // too far back: a word of the dictionary
                    try readWord(distance - reach - 1, length: copyLength)
                    guard word.count <= left else { throw Failure.damaged("has a block that is too large") }
                    for byte in word { try out.append(byte) }
                    left -= word.count
                }
            }
        }
        reader = bits
    }

    /// The first 16 codes are near the last distances, the next `direct` ones are small distances, and the rest have extra
    /// bits, with the lowest `postfix` bits in the code.
    private func distance(_ code: Int, _ bits: inout ForwardBits, postfix: Int, direct: Int) throws -> Int {
        if code < 4 { return code < 2 ? (code == 0 ? recent.0 : recent.1) : (code == 2 ? recent.2 : recent.3) }
        if code < 16 {
            let change = (code - 4) % 6 / 2 + 1
            let distance = (code < 10 ? recent.0 : recent.1) + (code & 1 == 0 ? -change : change)
            guard distance > 0 else { throw Failure.damaged("has a broken distance") }
            return distance
        }
        if code < 16 + direct { return code - 15 }
        let rest = code - 16 - direct, high = rest >> postfix
        let extra = 1 + high >> 1
        let offset = (2 + high & 1) << extra - 4 + (try bits.taken(extra))
        return offset << postfix + rest & (1 << postfix - 1) + direct + 1
    }

    /// Puts a word of the dictionary into `word`, changed as its number says.
    private mutating func readWord(_ number: Int, length: Int) throws {
        guard BrotliDictionary.words.count == BrotliDictionary.size, Brotli.wordLists.indices.contains(length), Brotli.wordLists[length].bits > 0 else {
            throw Failure.damaged("refers to data before its start")
        }
        let list = Brotli.wordLists[length], transform = number >> list.bits
        guard transform < BrotliDictionary.transforms.count else { throw Failure.damaged("refers to data before its start") }
        let (prefix, change, suffix) = BrotliDictionary.transforms[transform]
        let start = list.start + (number & (1 << list.bits - 1)) * length
        var kept = start..<start + length
        switch change {
        case .dropFirst(let count): kept = min(start + count, kept.upperBound)..<kept.upperBound
        case .dropLast(let count): kept = start..<max(start, kept.upperBound - count)
        default: break
        }
        word.removeAll(keepingCapacity: true)
        word += prefix
        word += BrotliDictionary.words[kept]
        var index = prefix.count
        let end = word.count
        switch change {
        case .firstUppercase: _ = makeUppercase(at: index, before: end)
        case .allUppercase: while index < end { index += makeUppercase(at: index, before: end) }
        default: break
        }
        word += suffix
    }

    /// Brotli's own idea of uppercase: right for ASCII and some of the letters in two bytes. Returns the character's length.
    private mutating func makeUppercase(at index: Int, before end: Int) -> Int {
        let byte = word[index]
        if byte < 0xC0 {
            if (UInt8(ascii: "a")...UInt8(ascii: "z")).contains(byte) { word[index] ^= 32 }
            return 1
        }
        if byte < 0xE0 {
            if index + 1 < end { word[index + 1] ^= 32 }
            return 2
        }
        if index + 2 < end { word[index + 2] ^= 5 }
        return 3
    }

    /// For each word length: where its words begin in the dictionary, and how many bits number them (0: none).
    private static let wordLists: [(start: Int, bits: Int)] = {
        var start = 0
        return [0, 0, 0, 0, 10, 10, 11, 11, 10, 10, 10, 10, 10, 9, 9, 8, 7, 7, 8, 7, 7, 6, 6, 5, 5].enumerated().map { length, bits in
            defer { start += bits > 0 ? length << bits : 0 }
            return (start, bits)
        }
    }()
}

// MARK: - Zstandard

/// Decodes frames. The memory for tables and literals has a fixed size and is used again for every block.
private struct Zstd {
    static let largestBlock = 128 * 1024

    private var literalLengths = Table(.literalLengths)
    private var offsets = Table(.offsets)
    private var matchLengths = Table(.matchLengths)
    private var weights = Table(.weights)
    /// By the next `huffmanLog` bits: symbol << 8 | length. A log of 0 means that there is no code yet.
    private let huffman = UnsafeMutablePointer<UInt16>.allocate(capacity: 1 << Zstd.huffmanMaxLog)
    private var huffmanLog = 0
    private static let huffmanMaxLog = 11

    /// Room for a block's literals, and 16 bytes more so that short copies can read whole pieces.
    private let literalBuffer = UnsafeMutablePointer<UInt8>.allocate(capacity: Zstd.largestBlock + 16)
    private var recent = (1, 4, 8)

    init() {
        huffman.initialize(repeating: 0, count: 1 << Zstd.huffmanMaxLog)
        literalBuffer.initialize(repeating: 0, count: Zstd.largestBlock + 16)
    }

    func free() {
        for table in [literalLengths, offsets, matchLengths, weights] { table.cells.deallocate() }
        huffman.deallocate()
        literalBuffer.deallocate()
    }

    /// One frame, or one to skip.
    mutating func frame(_ source: inout Source, into out: inout Output) throws {
        let magic = try source.littleEndian(4)
        if magic & ~15 == 0x184D_2A50 {
            _ = try source.take(try source.littleEndian(4))
            return
        }
        guard magic == 0xFD2F_B528 else { throw Failure.damaged("isn't Zstandard") }
        let descriptor = Int(try source.byte())
        guard descriptor & 8 == 0 else { throw Failure.damaged("has a broken header") }
        let isSingleSegment = descriptor & 0x20 != 0
        // The window takes no memory of its own here (all output stays), so any size will do.
        var window = 0
        if !isSingleSegment {
            let byte = Int(try source.byte())
            window = 1 << (10 + byte >> 3)
            window += window / 8 * (byte & 7)
        }
        if descriptor & 3 != 0 {
            guard try source.littleEndian([0, 1, 2, 4][descriptor & 3]) == 0 else { throw Failure.damaged("uses a dictionary") }
        }
        var contentSize: Int?
        switch descriptor >> 6 {
        case 0: contentSize = isSingleSegment ? try source.littleEndian(1) : nil
        case 1: contentSize = try source.littleEndian(2) + 256
        case 2: contentSize = try source.littleEndian(4)
        default: contentSize = try source.size64()
        }
        if let contentSize {
            guard contentSize <= out.limit - out.count else { throw Failure.tooLarge }
            if isSingleSegment { window = contentSize }
        }

        literalLengths.log = nil
        offsets.log = nil
        matchLengths.log = nil
        huffmanLog = 0
        recent = (1, 4, 8)
        let start = out.count
        let largest = min(window, Zstd.largestBlock)
        var isLast = false
        while !isLast {
            let header = try source.littleEndian(3)
            isLast = header & 1 == 1
            let size = header >> 3
            guard size <= largest else { throw Failure.damaged("has a block that is too large") }
            switch header >> 1 & 3 {
            case 0: try out.append(from: &source, count: size)
            case 1: try out.append(repeating: try source.byte(), count: size)
            case 2:
                var block = try source.part(size)
                try compressedBlock(&block, largest: largest, window: window, start: start, into: &out)
            default: throw Failure.damaged("has a broken block")
            }
        }
        if let contentSize, contentSize != out.count - start { throw Failure.damaged("has a wrong size") }
        if descriptor & 4 != 0 {
            let sum = Checksum.xxh64(out.bytes(from: start)) & 0xFFFF_FFFF
            guard try source.littleEndian(4) == Int(sum) else { throw Failure.damaged("has a wrong checksum") }
        }
    }

    // MARK: Literals

    /// A block's literals: `count` bytes, in memory of which `readable` bytes may be read.
    private struct Literals {
        var bytes: UnsafeRawPointer
        var count: Int
        var readable: Int
    }

    private mutating func literals(_ block: inout Source, largest: Int) throws -> Literals {
        let first = Int(try block.byte())
        let type = first & 3, format = first >> 2 & 3
        guard type >= 2 else {
            let size: Int
            switch format {
            case 1: size = first >> 4 | Int(try block.byte()) << 4
            case 3: size = first >> 4 | (try block.littleEndian(2)) << 4
            default: size = first >> 3
            }
            guard size <= largest else { throw Failure.damaged("has a block that is too large") }
            if type == 0 {
                let readable = block.left
                return Literals(bytes: try block.take(size), count: size, readable: readable)
            }
            literalBuffer.update(repeating: try block.byte(), count: size)
            return Literals(bytes: UnsafeRawPointer(literalBuffer), count: size, readable: Zstd.largestBlock + 16)
        }

        // Two numbers of 10, 10, 14 or 18 bits, after the first 4 bits.
        let bits = [10, 10, 14, 18][format]
        let sizes = first >> 4 | (try block.littleEndian([2, 2, 3, 4][format])) << 4
        let size = sizes & (1 << bits - 1)
        guard size <= largest else { throw Failure.damaged("has a block that is too large") }
        var streams = try block.part(sizes >> bits)
        if type == 2 { try readHuffmanCode(&streams) }
        guard huffmanLog > 0 else { throw Failure.damaged("has no code for its text") }
        if format == 0 {
            try huffmanStream(try streams.part(streams.left), into: literalBuffer, count: size)
        } else {
            guard size >= 6 else { throw Failure.damaged("has broken text") }
            let lengths = [try streams.littleEndian(2), try streams.littleEndian(2), try streams.littleEndian(2)]
            let piece = (size + 3) / 4
            for (index, length) in lengths.enumerated() {
                try huffmanStream(try streams.part(length), into: literalBuffer + index * piece, count: piece)
            }
            try huffmanStream(try streams.part(streams.left), into: literalBuffer + 3 * piece, count: size - 3 * piece)
        }
        return Literals(bytes: UnsafeRawPointer(literalBuffer), count: size, readable: Zstd.largestBlock + 16)
    }

    /// `count` symbols, which have to use up the stream exactly. `target` has room for them.
    private func huffmanStream(_ stream: Source, into target: UnsafeMutablePointer<UInt8>, count: Int) throws {
        var bits = try BackwardBits(stream)
        let table = huffman, log = huffmanLog  // an index of `log` bits is always inside the table
        var index = 0
        while index &+ 5 <= count && bits.hasFullRefill {
            bits.refill()  // 56 bits are enough for five codes of 11
            for _ in 0..<5 {
                let entry = table[bits.peek(log)]
                target[index] = UInt8(truncatingIfNeeded: entry &>> 8)
                bits.skip(Int(entry & 0xFF))
                index &+= 1
            }
        }
        while index < count {
            bits.refill()
            let entry = table[bits.peek(log)]
            target[index] = UInt8(truncatingIfNeeded: entry &>> 8)
            bits.skip(Int(entry & 0xFF))
            guard bits.count >= 0 else { throw Failure.damaged("ends too early") }
            index &+= 1
        }
        guard bits.isAtEnd else { throw Failure.damaged("has broken text") }
    }

    /// The code's description: a weight for every symbol but the last, whose weight follows from the others.
    private mutating func readHuffmanCode(_ source: inout Source) throws {
        huffmanLog = 0
        var list: [Int] = []
        let header = Int(try source.byte())
        if header >= 128 {
            while list.count < header - 127 {
                let byte = Int(try source.byte())
                list.append(byte >> 4)
                if list.count < header - 127 { list.append(byte & 15) }
            }
        } else {
            var part = try source.part(header)
            try weights.read(&part)
            list = try weights.interleavedSymbols(try part.part(part.left), atMost: 255)
        }

        var total = 0
        for weight in list where weight > 0 {
            guard weight <= Zstd.huffmanMaxLog else { throw Failure.damaged("has a broken code") }
            total += 1 << (weight - 1)
        }
        guard total > 0 else { throw Failure.damaged("has a broken code") }
        let log = highestBit(total) + 1
        let missing = 1 << log - total
        guard log <= Zstd.huffmanMaxLog, missing & (missing - 1) == 0 else { throw Failure.damaged("has a broken code") }
        list.append(highestBit(missing) + 1)
        // The two longest codes differ in their last bit only.
        guard list.contains(1) else { throw Failure.damaged("has a broken code") }

        // The weights add up to the whole table, so this fills it exactly, the longest codes first.
        var index = 0
        for weight in 1...log {
            let span = 1 << (weight - 1)
            for (symbol, other) in list.enumerated() where other == weight {
                (huffman + index).update(repeating: UInt16(symbol << 8 | (log + 1 - weight)), count: span)
                index += span
            }
        }
        huffmanLog = log
    }

    // MARK: Sequences

    private mutating func compressedBlock(_ block: inout Source, largest: Int, window: Int, start: Int, into out: inout Output) throws {
        var literals = try literals(&block, largest: largest)
        var count = Int(try block.byte())
        if count == 255 {
            count = try block.littleEndian(2) + 0x7F00
        } else if count >= 128 {
            count = (count - 128) << 8 | Int(try block.byte())
        }
        var room = largest
        if count > 0 {
            let modes = Int(try block.byte())
            guard modes & 3 == 0 else { throw Failure.damaged("has a broken block") }
            try literalLengths.prepare(mode: modes >> 6, &block)
            try offsets.prepare(mode: modes >> 4 & 3, &block)
            try matchLengths.prepare(mode: modes >> 2 & 3, &block)
            try sequences(try block.part(block.left), count: count, &literals, room: &room, window: window, start: start, into: &out)
        }
        guard block.isAtEnd else { throw Failure.damaged("has a broken block") }
        guard literals.count <= room else { throw Failure.damaged("has a block that is too large") }
        try out.append(literals.bytes, count: literals.count, readable: literals.readable)
    }

    /// Each sequence copies some literals, then a match. It makes at least 3 bytes, so their number is
    /// limited by the output even when they need no bits. `room` is what the block may still make.
    private mutating func sequences(_ stream: Source, count: Int, _ literals: inout Literals, room: inout Int,
                                    window: Int, start: Int, into out: inout Output) throws {
        var bits = try BackwardBits(stream)
        let literalCells = literalLengths.cells, literalMask = literalLengths.mask
        let offsetCells = offsets.cells, offsetMask = offsets.mask
        let matchCells = matchLengths.cells, matchMask = matchLengths.mask
        var text = literals, left = room, (first, second, third) = recent
        // Locals stay in registers. After an error nothing uses the old values any more.
        bits.refill()
        var literalState = bits.take(literalLengths.log ?? 0), offsetState = bits.take(offsets.log ?? 0), matchState = bits.take(matchLengths.log ?? 0)

        for remaining in stride(from: count, to: 0, by: -1) {
            guard bits.count >= 0 else { throw Failure.damaged("ends too early") }
            bits.refill()
            // The masks keep every state inside its table, whatever the table says.
            let literalCell = literalCells[literalState & literalMask]
            let offsetCell = offsetCells[offsetState & offsetMask]
            let matchCell = matchCells[matchState & matchMask]
            let offsetValue = Int(offsetCell.base) &+ bits.take(Int(offsetCell.extraBits))  // up to 31 bits
            if bits.count < 32 {
                guard bits.count >= 0 else { throw Failure.damaged("ends too early") }
                bits.refill()
            }
            let matchLength = Int(matchCell.base) &+ bits.take(Int(matchCell.extraBits))
            let literalLength = Int(literalCell.base) &+ bits.take(Int(literalCell.extraBits))
            if remaining > 1 {
                if bits.count < 26 {
                    guard bits.count >= 0 else { throw Failure.damaged("ends too early") }
                    bits.refill()
                }
                literalState = Int(literalCell.next) &+ bits.take(Int(literalCell.stateBits))
                matchState = Int(matchCell.next) &+ bits.take(Int(matchCell.stateBits))
                offsetState = Int(offsetCell.next) &+ bits.take(Int(offsetCell.stateBits))
            }

            // 1 to 3 name a recent offset, one further on when there are no literals.
            let offset: Int
            if offsetValue > 3 {
                offset = offsetValue &- 3
                (first, second, third) = (offset, first, second)
            } else {
                switch literalLength == 0 ? offsetValue &+ 1 : offsetValue {
                case 1: offset = first
                case 2:
                    offset = second
                    (first, second) = (offset, first)
                case 3:
                    offset = third
                    (first, second, third) = (offset, first, second)
                default:
                    offset = first &- 1  // 0 is refused by `copy`
                    (first, second, third) = (offset, first, second)
                }
            }

            guard literalLength <= text.count, literalLength &+ matchLength <= left else { throw Failure.damaged("has a broken block") }
            left &-= literalLength &+ matchLength
            try out.append(text.bytes, count: literalLength, readable: text.readable)
            text.bytes += literalLength
            text.count &-= literalLength
            text.readable &-= literalLength
            guard offset <= window else { throw Failure.damaged("refers to data before its window") }
            try out.copy(distance: offset, length: matchLength, from: start)
        }
        guard bits.isAtEnd else { throw Failure.damaged("has a broken block") }
        literals = text
        room = left
        recent = (first, second, third)
    }
}

/// Bits from the end of the stream to its start. The highest set bit of the last byte only marks where they begin.
/// `stream` has to be a part of its own, as it is read from its end to its base. `bits` has the next one on top; below its
/// `count` bits are zeros or the true bits that follow. Reading too many gives zeros and a negative `count`, so that a caller
/// can check once for several reads, before the next `refill`.
private struct BackwardBits {
    private let base: UnsafeRawPointer
    private var left: Int
    private var bits: UInt64
    private(set) var count: Int

    init(_ stream: Source) throws {
        guard stream.end > 0 else { throw Failure.damaged("ends too early") }
        let last = stream.base.load(fromByteOffset: stream.end - 1, as: UInt8.self)
        guard last != 0 else { throw Failure.damaged("has a broken end") }
        base = stream.base
        left = stream.end - 1
        count = 7 - last.leadingZeroBitCount
        bits = (UInt64(last) << 56) &<< UInt64(8 - count)
    }

    var isAtEnd: Bool { count == 0 && left == 0 }
    var hasFullRefill: Bool { left >= 8 }

    /// At least 56 bits, or all that are left. `count` may not be negative.
    @inline(__always)
    mutating func refill() {
        if left >= 8 {
            bits |= loadLittleEndian64(base + (left &- 8)) &>> UInt64(truncatingIfNeeded: count)
            left &-= (63 &- count) &>> 3
            count |= 56
        } else {
            while count <= 56 && left > 0 {
                left &-= 1
                bits |= UInt64(base.load(fromByteOffset: left, as: UInt8.self)) &<< UInt64(truncatingIfNeeded: 56 &- count)
                count &+= 8
            }
        }
    }

    /// The next `length` bits (0 to 31) as a number.
    @inline(__always)
    func peek(_ length: Int) -> Int { Int(truncatingIfNeeded: (bits &>> 1) &>> UInt64(truncatingIfNeeded: 63 &- length)) }

    @inline(__always)
    mutating func skip(_ length: Int) {
        bits &<<= UInt64(truncatingIfNeeded: length)
        count &-= length
    }

    @inline(__always)
    mutating func take(_ length: Int) -> Int {
        defer { skip(length) }
        return peek(length)
    }
}

/// An FSE decoding table (RFC 8878, section 4.1): each state gives a symbol and where to go next.
private struct Table {
    /// `base` and `extraBits` are what the symbol stands for, so that decoding needs no second table.
    struct Cell {
        var base: UInt32 = 0
        var next: UInt16 = 0
        var stateBits: UInt8 = 0
        var extraBits: UInt8 = 0
    }

    /// What a table is for: its limits, its symbols' meaning and the distribution used when a block brings none.
    struct Kind {
        let maxLog: Int
        let symbols: [(base: Int, extra: Int)]
        let predefined: [Int]
        let predefinedLog: Int

        static let literalLengths = Kind(
            maxLog: 9, symbols: bases(from: 0, extra: [Int](repeating: 0, count: 16) + [1, 1, 1, 1, 2, 2, 3, 3, 4] + (6...16)),
            predefined: [4, 3, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 1, 1, 1, 2, 2, 2, 2, 2, 2, 2, 2, 2, 3, 2, 1, 1, 1, 1, 1, -1, -1, -1, -1],
            predefinedLog: 6)
        static let offsets = Kind(
            maxLog: 8, symbols: bases(from: 1, extra: Array(0...31)),
            predefined: [1, 1, 1, 1, 1, 1, 2, 2, 2] + [Int](repeating: 1, count: 15) + [Int](repeating: -1, count: 5),
            predefinedLog: 5)
        static let matchLengths = Kind(
            maxLog: 9, symbols: bases(from: 3, extra: [Int](repeating: 0, count: 32) + [1, 1, 1, 1, 2, 2, 3, 3, 4, 4, 5] + (7...16)),
            predefined: [1, 4, 3, 2, 2, 2, 2, 2, 2] + [Int](repeating: 1, count: 37) + [Int](repeating: -1, count: 7),
            predefinedLog: 6)
        /// The weights of a Huffman code: they stand for themselves and are never predefined.
        static let weights = Kind(maxLog: 6, symbols: (0...12).map { ($0, 0) }, predefined: [], predefinedLog: 0)
    }

    private let kind: Kind
    /// 2^maxLog cells; the first 2^log of them are in use. No log: there is no table yet.
    let cells: UnsafeMutablePointer<Cell>
    var log: Int?
    var mask: Int { 1 << (log ?? 0) - 1 }

    init(_ kind: Kind) {
        self.kind = kind
        cells = .allocate(capacity: 1 << kind.maxLog)
        cells.initialize(repeating: Cell(), count: 1 << kind.maxLog)
    }

    /// The table for a block's sequences, as its mode says.
    mutating func prepare(mode: Int, _ source: inout Source) throws {
        switch mode {
        case 0: build(kind.predefined, log: kind.predefinedLog)
        case 1:
            let symbol = Int(try source.byte())
            guard symbol < kind.symbols.count else { throw Failure.damaged("has a broken table") }
            cells[0] = Cell(base: UInt32(kind.symbols[symbol].base), extraBits: UInt8(kind.symbols[symbol].extra))
            log = 0
        case 2: try read(&source)
        default: guard log != nil else { throw Failure.damaged("has no table to repeat") }
        }
    }

    /// A table's description: how many states each symbol has, in as few bits as the states still left allow.
    mutating func read(_ source: inout Source) throws {
        var bits = ForwardBits(source)
        let log = try bits.take(4) + 5
        guard log <= kind.maxLog else { throw Failure.damaged("has a broken table") }
        var left = 1 << log
        var distribution: [Int] = []
        while left > 0 {
            guard distribution.count < kind.symbols.count else { throw Failure.damaged("has a broken table") }
            // The numbers 0 to left + 1: the lowest ones have a bit less.
            let length = highestBit(left + 1)
            let short = 2 << length - 1 - (left + 1)
            var value = try bits.take(length)
            if value >= short {
                value |= try bits.take(1) << length
                if value >> length == 1 { value -= short }
            }
            let probability = value - 1  // -1: less than one state, but it gets one
            distribution.append(probability)
            left -= abs(probability)
            guard probability == 0 else { continue }
            var zeros: Int
            repeat {
                zeros = try bits.take(2)
                distribution.append(contentsOf: repeatElement(0, count: zeros))
            } while zeros == 3 && distribution.count < kind.symbols.count
        }
        guard left == 0, distribution.count <= kind.symbols.count else { throw Failure.damaged("has a broken table") }
        source = bits.sourceAtNextByte()
        build(distribution, log: log)
    }

    /// The distribution's numbers add up to 2^log, with -1 counting as 1.
    private mutating func build(_ distribution: [Int], log: Int) {
        let size = 1 << log
        var symbols = [Int](repeating: 0, count: size)
        var next = distribution.map { abs($0) }
        var end = size
        for (symbol, count) in distribution.enumerated() where count == -1 {
            end -= 1
            symbols[end] = symbol
        }
        // The step has no divisor in common with the size, so it comes to each place once.
        var place = 0
        for (symbol, count) in distribution.enumerated() where count > 0 {
            for _ in 0..<count {
                symbols[place] = symbol
                repeat { place = (place + size >> 1 + size >> 3 + 3) & (size - 1) } while place >= end
            }
        }
        for state in 0..<size {
            let symbol = symbols[state]
            let stateBits = log - highestBit(next[symbol])
            cells[state] = Cell(base: UInt32(kind.symbols[symbol].base), next: UInt16(next[symbol] << stateBits - size),
                                stateBits: UInt8(stateBits), extraBits: UInt8(kind.symbols[symbol].extra))
            next[symbol] += 1
        }
        self.log = log
    }

    /// Symbols from two states that take turns, until the bits run out in the middle of a step.
    func interleavedSymbols(_ stream: Source, atMost limit: Int) throws -> [Int] {
        var bits = try BackwardBits(stream)
        bits.refill()
        var state = bits.take(log ?? 0), other = bits.take(log ?? 0)
        guard bits.count >= 0 else { throw Failure.damaged("ends too early") }
        var symbols: [Int] = []
        while symbols.count < limit {
            let cell = cells[state & mask]
            symbols.append(Int(cell.base))
            bits.refill()
            state = Int(cell.next) + bits.take(Int(cell.stateBits))
            swap(&state, &other)
            if bits.count < 0 {
                guard symbols.count < limit else { break }
                symbols.append(Int(cells[state & mask].base))
                return symbols
            }
        }
        throw Failure.damaged("has a broken code")
    }
}

/// The place of the highest set bit of a positive number.
@inline(__always)
private func highestBit(_ value: Int) -> Int { Int.bitWidth - 1 - value.leadingZeroBitCount }

// MARK: - Checksums

private enum Checksum {
    /// Eight tables, to take eight bytes at a time.
    private static let crcTables: [UInt32] = {
        var tables = [UInt32](repeating: 0, count: 8 * 256)
        for index in 0..<256 {
            var c = UInt32(index)
            for _ in 0..<8 { c = c & 1 != 0 ? 0xEDB8_8320 ^ (c >> 1) : c >> 1 }
            tables[index] = c
        }
        for index in 256..<8 * 256 { tables[index] = tables[index - 256] >> 8 ^ tables[Int(tables[index - 256] & 0xFF)] }
        return tables
    }()

    static func crc32(_ bytes: UnsafeRawBufferPointer) -> UInt32 {
        guard let base = bytes.baseAddress else { return 0 }
        return crcTables.withUnsafeBufferPointer { tables in
            // A byte as index into one of the eight tables: always inside.
            func entry(_ table: Int, _ value: UInt64, _ shift: UInt64) -> UInt32 { tables[table &* 256 &+ Int(truncatingIfNeeded: value &>> shift & 0xFF)] }
            var c: UInt32 = 0xFFFF_FFFF, i = 0
            while bytes.count &- i >= 8 {
                let v = loadLittleEndian64(base + i) ^ UInt64(c)
                c = entry(7, v, 0) ^ entry(6, v, 8) ^ entry(5, v, 16) ^ entry(4, v, 24)
                c ^= entry(3, v, 32) ^ entry(2, v, 40) ^ entry(1, v, 48) ^ entry(0, v, 56)
                i &+= 8
            }
            while i < bytes.count {
                c = entry(0, UInt64(c) ^ UInt64(bytes[i]), 0) ^ (c &>> 8)
                i &+= 1
            }
            return c ^ 0xFFFF_FFFF
        }
    }

    static func adler32(_ bytes: UnsafeRawBufferPointer) -> UInt32 {
        var a: UInt32 = 1, b: UInt32 = 0, i = 0
        while i < bytes.count {
            let end = min(i &+ 5552, bytes.count)  // as many as fit before the sums overflow
            while i < end {
                a &+= UInt32(bytes[i])
                b &+= a
                i &+= 1
            }
            a %= 65521
            b %= 65521
        }
        return b << 16 | a
    }

    static func xxh32(_ bytes: UnsafeRawBufferPointer) -> UInt32 {
        let p1: UInt32 = 0x9E37_79B1, p2: UInt32 = 0x85EB_CA77, p3: UInt32 = 0xC2B2_AE3D, p4: UInt32 = 0x27D4_EB2F, p5: UInt32 = 0x1656_67B1
        func rotate(_ x: UInt32, _ n: UInt32) -> UInt32 { x &<< n | x &>> (32 &- n) }
        guard let base = bytes.baseAddress else { return 0x02CC_5D05 }
        var h = p5, i = 0
        if bytes.count >= 16 {
            var lanes = SIMD4<UInt32>(p1 &+ p2, p2, 0, 0 &- p1)
            while bytes.count &- i >= 16 {
                lanes &+= SIMD4(loadLittleEndian32(base + i), loadLittleEndian32(base + i + 4),
                                loadLittleEndian32(base + i + 8), loadLittleEndian32(base + i + 12)) &* p2
                lanes = (lanes &<< 13 | lanes &>> 19) &* p1
                i &+= 16
            }
            h = rotate(lanes[0], 1) &+ rotate(lanes[1], 7) &+ rotate(lanes[2], 12) &+ rotate(lanes[3], 18)
        }
        h &+= UInt32(truncatingIfNeeded: bytes.count)
        while bytes.count &- i >= 4 {
            h = rotate(h &+ loadLittleEndian32(base + i) &* p3, 17) &* p4
            i &+= 4
        }
        while i < bytes.count {
            h = rotate(h &+ UInt32(bytes[i]) &* p5, 11) &* p1
            i &+= 1
        }
        h = (h ^ h &>> 15) &* p2
        h = (h ^ h &>> 13) &* p3
        return h ^ h &>> 16
    }

    static func xxh64(_ bytes: UnsafeRawBufferPointer) -> UInt64 {
        let p1: UInt64 = 0x9E37_79B1_85EB_CA87, p2: UInt64 = 0xC2B2_AE3D_27D4_EB4F, p3: UInt64 = 0x1656_67B1_9E37_79F9
        let p4: UInt64 = 0x85EB_CA77_C2B2_AE63, p5: UInt64 = 0x27D4_EB2F_1656_67C5
        func rotate(_ x: UInt64, _ n: UInt64) -> UInt64 { x &<< n | x &>> (64 &- n) }
        func round(_ lane: UInt64, _ value: UInt64) -> UInt64 { rotate(lane &+ value &* p2, 31) &* p1 }
        guard let base = bytes.baseAddress else { return 0xEF46_DB37_51D8_E999 }
        var h = p5, i = 0
        if bytes.count >= 32 {
            var a = p1 &+ p2, b = p2, c: UInt64 = 0, d = 0 &- p1
            while bytes.count &- i >= 32 {
                a = round(a, loadLittleEndian64(base + i))
                b = round(b, loadLittleEndian64(base + i + 8))
                c = round(c, loadLittleEndian64(base + i + 16))
                d = round(d, loadLittleEndian64(base + i + 24))
                i &+= 32
            }
            h = rotate(a, 1) &+ rotate(b, 7) &+ rotate(c, 12) &+ rotate(d, 18)
            for lane in [a, b, c, d] { h = (h ^ round(0, lane)) &* p1 &+ p4 }
        }
        h &+= UInt64(bytes.count)
        while bytes.count &- i >= 8 {
            h = rotate(h ^ round(0, loadLittleEndian64(base + i)), 27) &* p1 &+ p4
            i &+= 8
        }
        if bytes.count &- i >= 4 {
            h = rotate(h ^ UInt64(loadLittleEndian32(base + i)) &* p1, 23) &* p2 &+ p3
            i &+= 4
        }
        while i < bytes.count {
            h = rotate(h ^ UInt64(bytes[i]) &* p5, 11) &* p1
            i &+= 1
        }
        h = (h ^ h &>> 33) &* p2
        h = (h ^ h &>> 29) &* p3
        return h ^ h &>> 32
    }
}
