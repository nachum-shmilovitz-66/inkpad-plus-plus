import XCTest
@testable import Inkpad

/// The Parquet viewer's decompressors. The fixtures are streams that the real tools made (zstd, lz4, brotli, gzip, zlib and liblzo2);
/// a few Brotli ones were put together by hand and checked with its library, since its encoder never makes them.
/// This file is also compiled into the Linux and iOS tests.
final class ParquetCodecsTests: XCTestCase {
    private enum Codec: CaseIterable {
        case snappy, gzip, lz4Raw, lz4Hadoop, lzo, brotli, zstd

        func decode(_ input: [UInt8], size: Int) throws -> [UInt8] {
            switch self {
            case .snappy: try ParquetCodecs.snappy(input, size: size)
            case .gzip: try ParquetCodecs.gzip(input, size: size)
            case .lz4Raw: try ParquetCodecs.lz4Raw(input, size: size)
            case .lz4Hadoop: try ParquetCodecs.lz4Hadoop(input, size: size)
            case .lzo: try ParquetCodecs.lzo(input, size: size)
            case .brotli: try ParquetCodecs.brotli(input, size: size)
            case .zstd: try ParquetCodecs.zstd(input, size: size)
            }
        }
    }

    /// A compressed stream, and the size and CRC-32 of what it has to give.
    private struct Fixture {
        let codec: Codec, name: String, size: Int, crc: UInt32, bytes: [UInt8]

        init(_ codec: Codec, _ name: String, size: Int, crc: UInt32, _ base64: String) {
            (self.codec, self.name, self.size, self.crc) = (codec, name, size, crc)
            bytes = [UInt8](Data(base64Encoded: base64) ?? Data())
        }
    }

    private func bytes(_ hex: String) -> [UInt8] {
        let digits = hex.filter { $0 != " " }.compactMap(\.hexDigitValue)
        return stride(from: 0, to: digits.count, by: 2).map { UInt8(digits[$0] << 4 | digits[$0 + 1]) }
    }

    private func text(_ bytes: [UInt8]) -> String { String(decoding: bytes, as: UTF8.self) }

    private func assertFails(_ codec: Codec, _ input: [UInt8], size: Int, _ failure: ParquetCodecs.Failure? = nil, line: UInt = #line) {
        XCTAssertThrowsError(try codec.decode(input, size: size), line: line) { error in
            if let failure { XCTAssertEqual(error as? ParquetCodecs.Failure, failure, line: line) }
        }
    }

    // MARK: Real streams

    func testStreamsOfTheRealTools() throws {
        for fixture in Self.fixtures {
            let name = "\(fixture.codec), \(fixture.name)"
            do {
                let output = try fixture.codec.decode(fixture.bytes, size: fixture.size)
                XCTAssertEqual(output.count, fixture.size, name)
                XCTAssertEqual(ZipArchive.crc32(Data(output)), fixture.crc, name)
            } catch {
                XCTFail("\(name): \(error)")
            }
        }
    }

    func testAnotherSizeIsRefused() {
        for fixture in Self.fixtures {
            for size in [0, 1, fixture.size - 1, fixture.size + 1, fixture.size * 2, Int.max, -1, Int.min] where size != fixture.size {
                XCTAssertThrowsError(try fixture.codec.decode(fixture.bytes, size: size), "\(fixture.codec), \(fixture.name), \(size)")
            }
        }
    }

    /// A page without values may have no bytes at all, not even the codec's own.
    func testNothingForNothing() {
        for codec in Codec.allCases {
            XCTAssertEqual(try codec.decode([], size: 0), [])
            assertFails(codec, [], size: 1)
            assertFails(codec, [], size: -1)
        }
    }

    // MARK: Snappy, by hand

    private func varint(_ number: Int) -> [UInt8] {
        number < 128 ? [UInt8(number)] : [UInt8(number & 127 | 128)] + varint(number >> 7)
    }

    /// A literal can say its length in the tag or in 1 to 4 bytes after it, also when fewer would do.
    func testSnappyLiterals() throws {
        XCTAssertEqual(text(try ParquetCodecs.snappy(bytes("05 10 68656c6c6f"), size: 5)), "hello")
        for count in [1, 2, 59, 60, 61, 255, 256, 257, 65535, 65536, 65537] {
            let literal = (0..<count).map { UInt8(truncatingIfNeeded: $0 * 7) }
            for form in 0...4 where count <= (form == 0 ? 60 : 1 << (8 * form)) {
                let tag: [UInt8] = form == 0 ? [UInt8((count - 1) << 2)] : [UInt8((59 + form) << 2)] + (0..<form).map { UInt8((count - 1) >> (8 * $0) & 255) }
                XCTAssertEqual(try ParquetCodecs.snappy(varint(count) + tag + literal, size: count), literal, "\(count) bytes, form \(form)")
            }
        }
    }

    func testSnappyCopies() throws {
        // "abcd", then 4 bytes from 4 back with a 1, a 2 and a 4-byte offset.
        let start = "0c61626364"
        XCTAssertEqual(text(try ParquetCodecs.snappy(bytes("08 \(start) 01 04"), size: 8)), "abcdabcd")
        XCTAssertEqual(text(try ParquetCodecs.snappy(bytes("08 \(start) 0e 0400"), size: 8)), "abcdabcd")
        XCTAssertEqual(text(try ParquetCodecs.snappy(bytes("08 \(start) 0f 04000000"), size: 8)), "abcdabcd")
        // The longest copies, over themselves.
        for distance in 1...4 {
            let expected = Array("abcd".utf8) + (0..<64).map { Array("abcd".utf8.suffix(distance))[$0 % distance] }
            XCTAssertEqual(try ParquetCodecs.snappy(bytes("44 \(start) fe") + [UInt8(distance), 0], size: 68), expected)
        }
        // The upper bits of a 1-byte copy's distance are in its tag: 1025 = 4 << 8 | 1.
        let long = (0..<1025).map { UInt8(truncatingIfNeeded: $0 * 31) }
        XCTAssertEqual(try ParquetCodecs.snappy(varint(1036) + bytes("f4 0004") + long + bytes("9d 01"), size: 1036), long + long.prefix(11))
    }

    func testBrokenSnappy() {
        assertFails(.snappy, bytes("05 10 68656c6c6f"), size: 4, .damaged("declares another size"))
        assertFails(.snappy, bytes("ffffffffffff 00"), size: 5, .damaged("has a broken size"))
        assertFails(.snappy, bytes("05 14 68656c6c6f"), size: 5, .damaged("ends too early"))
        assertFails(.snappy, bytes("05 0c 68656c6c"), size: 5, .damaged("ends too early"))
        assertFails(.snappy, bytes("04 10 68656c6c6f"), size: 4, .tooLarge)
        assertFails(.snappy, bytes("05 fc ffffffff 68"), size: 5, .damaged("ends too early"))
        assertFails(.snappy, bytes("08 0c61626364 01 05"), size: 8, .damaged("refers to data before its start"))
        assertFails(.snappy, bytes("08 0c61626364 01 00"), size: 8, .damaged("refers to data before its start"))
        assertFails(.snappy, bytes("08 0c61626364 0f ffffffff"), size: 8, .damaged("refers to data before its start"))
    }

    // MARK: What the formats don't allow

    /// Matches of every distance from 1 to 40, over themselves or not, against a plain copy.
    func testMatchesOverThemselves() throws {
        let start = (0..<40).map { UInt8(65 + $0) }
        for distance in 1...40 {
            for length in [4, 5, 15, 16, 17, 18, 31, 32, 33, 100, 273, 274] {
                var expected = start
                for _ in 0..<length { expected.append(expected[expected.count - distance]) }
                var block: [UInt8] = [0xF0 | UInt8(min(length - 4, 15)), 25] + start + [UInt8(distance), 0]
                if length >= 19 { block += length - 19 >= 255 ? [255, UInt8(length - 19 - 255)] : [UInt8(length - 19)] }
                XCTAssertEqual(try ParquetCodecs.lz4Raw(block + [0], size: expected.count), expected, "\(length) from \(distance) back")
            }
        }
    }

    func testBrokenStreams() {
        let broken = "refers to data before its start"
        assertFails(.lz4Raw, bytes("10 61 0200 00"), size: 6, .damaged(broken))
        assertFails(.lz4Raw, bytes("10 61 0000 00"), size: 6, .damaged(broken))
        assertFails(.lz4Raw, bytes("1f 61 0100") + [UInt8](repeating: 255, count: 1000) + [0, 0], size: 100, .tooLarge)
        assertFails(.lzo, bytes("12 61 40 01 110000"), size: 4, .damaged(broken))
        assertFails(.lzo, bytes("12 61 110000 00"), size: 1, .damaged("has data after its end"))
        assertFails(.lzo, bytes("12 61 20") + [UInt8](repeating: 0, count: 1000) + bytes("01 0000 110000"), size: 100, .tooLarge)

        assertFails(.gzip, bytes("504b0304 0000"), size: 1, .damaged("isn't gzip"))
        assertFails(.gzip, bytes("789c 07"), size: 1, .damaged("has a broken block"))
        assertFails(.gzip, bytes("78bb 00000000"), size: 1, .damaged("uses a dictionary"))
        assertFails(.gzip, bytes("789c 01 0100 0000 61"), size: 1, .damaged("has a broken block"))
        assertFails(.gzip, bytes("789c 4b0400 00620063"), size: 1, .damaged("has a wrong checksum"))
        XCTAssertEqual(text(try ParquetCodecs.gzip(bytes("789c 4b0400 00620062"), size: 1)), "a")
        assertFails(.gzip, bytes("789c 4b0400 00620062 00"), size: 1, .damaged("has data after its end"))

        // A frame with "a" as it is, then with a dictionary, a reserved bit, another magic number and a block after the window.
        XCTAssertEqual(text(try ParquetCodecs.zstd(bytes("28b52ffd 20 01 090000 61"), size: 1)), "a")
        assertFails(.zstd, bytes("28b52ffd 21 07 01 090000 61"), size: 1, .damaged("uses a dictionary"))
        assertFails(.zstd, bytes("28b52ffd 28 01 090000 61"), size: 1, .damaged("has a broken header"))
        assertFails(.zstd, bytes("27b52ffd 20 01 090000 61"), size: 1, .damaged("isn't Zstandard"))
        assertFails(.zstd, bytes("28b52ffd 20 01 0f0000 61"), size: 1, .damaged("has a broken block"))
        assertFails(.zstd, bytes("28b52ffd 00 00 0b2000 61"), size: 1025, .damaged("has a block that is too large"))
        assertFails(.zstd, bytes("28b52ffd e0 ffffffffffffffff 090000 61"), size: 1, .tooLarge)
        assertFails(.zstd, bytes("28b52ffd 20 01 150000 03 00"), size: 1)  // a code to use again, but there is none

        assertFails(.brotli, bytes("11 00"), size: 1, .damaged("has an unknown window"))
        assertFails(.brotli, bytes("06 00"), size: 0, .damaged("has data after its end"))
        assertFails(.brotli, bytes("86"), size: 0, .damaged("has a broken end"))
    }

    /// Input that asks for a lot of work and gives nothing has to come to an end soon.
    func testEmptyBlocksWithoutEnd() {
        func many(_ start: String, _ part: String, _ count: Int = 5000) -> [UInt8] { bytes(start) + [[UInt8]](repeating: bytes(part), count: count).joined() }
        assertFails(.zstd, many("28b52ffd 00 38", "000000"), size: 1)
        assertFails(.zstd, many("28b52ffd 00 38", "140000 0000"), size: 1)
        assertFails(.zstd, many("", "28b52ffd 20 00 010000"), size: 1)
        assertFails(.zstd, many("", "502a4d18 00000000"), size: 1)
        assertFails(.gzip, many("789c", "000000ffff"), size: 1)
        assertFails(.gzip, many("789c", "0208208000"), size: 1)
        assertFails(.gzip, many("", "1f8b0800000000000003 0300 00000000 00000000", 500), size: 1)
        assertFails(.lz4Hadoop, many("", "00000000 00000001 00"), size: 1)
        assertFails(.lzo, many("", "00000000 00000003 110000"), size: 1)
        assertFails(.lz4Hadoop, many("04224d18 60 40 82", "00000080"), size: 1)
    }

    // MARK: Damaged streams

    /// Decodes something broken: only an error or exactly the size is fine. (A trap would end the test run.)
    private func check(_ codec: Codec, _ input: [UInt8], size: Int, _ name: String) {
        if let output = try? codec.decode(input, size: size) { XCTAssertEqual(output.count, size, "\(codec), \(name)") }
    }

    private static let small = fixtures.filter { $0.size < 6000 } + [
        Fixture(.snappy, "copies", size: 24, crc: 0, "GAxhYmNkAQQOBAAPBAAAABUB"),
        Fixture(.snappy, "literal", size: 5, crc: 0, "BfAEaGVsbG8="),
    ]

    func testEveryTruncation() {
        for fixture in Self.small {
            // The checked end of each stream, and enough places inside the larger ones.
            let step = max(1, fixture.bytes.count / 60)
            for count in Set(stride(from: 0, to: fixture.bytes.count, by: step)).union(max(0, fixture.bytes.count - 12)..<fixture.bytes.count) {
                check(fixture.codec, Array(fixture.bytes.prefix(count)), size: fixture.size, "\(fixture.name), first \(count)")
            }
        }
    }

    /// The same changes on every run.
    private struct Generator {
        var state: UInt64

        mutating func next(_ limit: Int) -> Int {
            state ^= state << 13
            state ^= state >> 7
            state ^= state << 17
            return Int(state >> 33) % max(limit, 1)
        }
    }

    func testRandomChanges() {
        var random = Generator(state: 0x9E37_79B9_7F4A_7C15)
        for _ in 0..<6000 {
            let fixture = Self.small[random.next(Self.small.count)]
            var input = fixture.bytes, size = fixture.size
            for _ in 0...random.next(3) where !input.isEmpty {
                let index = random.next(random.next(3) == 0 ? min(24, input.count) : input.count)
                input[index] = random.next(2) == 0 ? input[index] ^ 1 << UInt8(random.next(8)) : UInt8(random.next(256))
            }
            if random.next(8) == 0 { size = [0, 1, size + 1, size * 2, 1 << 40, Int.max][random.next(6)] }
            check(fixture.codec, input, size: size, fixture.name)
        }
    }

    // MARK: Brotli's dictionary

    func testBrotliDictionary() {
        XCTAssertEqual(BrotliDictionary.words.count, BrotliDictionary.size)
        XCTAssertEqual(ZipArchive.crc32(Data(BrotliDictionary.words)), 0x5136_CB04)
        XCTAssertEqual(BrotliDictionary.transforms.count, 121)
        XCTAssertEqual(text(Array(BrotliDictionary.words.prefix(12))), "timedownlife")
    }

    // MARK: Fixtures

    private static let fixtures: [Fixture] = [
        Fixture(.zstd, "empty", size: 0, crc: 0x00000000, "KLUv/SQAAQAAmenYUQ=="),
        Fixture(.zstd, "rows -1", size: 1106, crc: 0xC69163D1, """
            KLUv/QRITQ4ABtxHHmBLkgfAGK+n/YhEjV9DLY5WOMMlRUgpe+gQFDVYAUYARQA4APlXGTtd5iQN5KFg8K8yZ/r2/VWmmYxrjgTkEBj7qySQo2EY6Xr1VxlrSqyBQCACABYUBvO/iq\
            KRLKaxeEgYjoloIAiTQAJWkywwCObqVUab7sp66W6zSA4YyMBUWdNlFidhd/9VFoqGZHiJOfmvooBwHAA0FgrGmNLVdo9MVc9kVsNwJBwUDQZDwARKmc1rZMf2KnNN2VpIvJzJiHaj\
            O7Yz4kazl92SKt9eZe5kaf2lF/Mmne1WKZ2W1iJpdh1VL+qSBmXu6DIRj347fJUppXcbHhVXYdJZHo1Ut5F0m69o8TbJUE+dd7j3vDsZ3qsMntLwlImPf82U1+ZHIIBCotIOh9kYRo\
            pWmAQGDpPUdliwWp90hiEmtTdkkeHLNe3005QJTycYssvY6Xy5UM2cI3dUnjXzNetCpiXxaxkmgVoQracHemfhUkq+p5YSL0Fh5l6Ks6vhI5KMRWqg+ZIjxdZAl3GmNLIJXGIolSyU\
            cnpfLUv5GthTymc4+aj5c7CVKrkUKmNPhNplYUmtN7ekIGVWycwEeW9Fd0FLDQe9n3N7ZR5mTMI=
            """),
        Fixture(.zstd, "rows -3", size: 1106, crc: 0xC69163D1, """
            KLUv/QRY7Q0ABppDHWBLCw/AjMajHtDE6FF/GKXTMZIipAgZaeASIYgDRQA+ADMACQdkWTAETNIvc5QleSgYJD5tX/ONa46E5BAYIyojkRwNw3jSK6IyxvqJNRAJRADAAmIwRFQGsi\
            iKWRQPCsMxEUuCMIkkV6tRFhYEc0VljPbvyqr3RzYK5WCRDEzVZRbnsbuJylAgDcrwnjmZqAwFhOMAYFEgizE9qe3eTVWJb1bDcAT6zOa123E/WwvPy5mMaGS/Yzs7N5pR2e1VmYzK\
            mKNbNu2pmDd/tlulPy2txWt23asXSzfG3P0yEe9EdkhlTOmpm6swf0ZoV93e5qsv3uYNWemdd7hHeUc3PCpjkJ6Gp3w+pmt+krYFTqhhQIyQ0jIjpUmhMWBCQqV2EBBDmGNTmwOHfT\
            AkjfZtbmbWCya96QT/tM1DiEu9cCR6MPLote6w+HqSMCzLIJ55hMJnWCPEGq0ZYqetvxZ6wSMryiLUcqItqskTnnherG7C8V9ZVEYkQjZQ649bqC41QLJUlrJNWbBTVOvzi0DLMcm2\
            5uE2WLsI+v5OzgIOFgNgHTY3cvkTH4TKvSbQlNNMhZSPMYJ31TlmFR5mTMI=
            """),
        Fixture(.zstd, "rows -19", size: 1106, crc: 0xC69163D1, """
            KLUv/QRoZQ0A9tc+G3BN2qBVMCiAHrxGI06ovgiklb20cmdqV9cFFj8AOQAwAIoI80gcglJ7qpbzNBNDIesbp0x97Ktl0SyDQkWzQKrRbfMK0xVdURqKINBgDmVmB2Ae51HPY+I4lq\
            o8TaIUTYnR8hevnIakUFmbnnmY+GlYDwchaQh1l6rXepRSejAQp5rfrc1ILIjA82AkhXtbZM7j7lof8cqxBJZ6r5qa8ZjN6Zr20JtbtREyfGZj4jshRDtM/m4bph01Gd+um/WJzLfP\
            vT1GX9XLX4DKRCjzZph1e8PLX98hfaIhxO9yQl9O3XdGyXpEa0+aiThNM+2IheyKKLff2ZaprwFUqCFgppDiJi5MMbsBYEZkiLQDECBCHLtRc0MTHgyNHwpYhsxSblSwubYRQtGewZ\
            FKVU1DvdA8hWk2g5N1UOCMPcLXWJi9n7OnwbXYZq0L9RDLSOeVfei+TFvFhaUqg+k7cij/gX3Jy3YWl3U9MulLoJp9G57aqVL7/9l+uWxQUrLE+nwpCmyetq1TxY+HANZ2nmTe6kFS\
            xPsIhBeepd2rDLivNLZwTZ33uJLAVAEeZkzC
            """),
        Fixture(.zstd, "rows -22, no checksum", size: 1106, crc: 0xC69163D1, """
            KLUv/QCIZQ0A9tc+G3BN2qBVMCiAHrxGI06ovgiklb20cmdqV9cFFj8AOQAwAIoI80gcglJ7qpbzNBNDIesbp0x97Ktl0SyDQkWzQKrRbfMK0xVdURqKINBgDmVmB2Ae51HPY+I4lq\
            o8TaIUTYnR8hevnIakUFmbnnmY+GlYDwchaQh1l6rXepRSejAQp5rfrc1ILIjA82AkhXtbZM7j7lof8cqxBJZ6r5qa8ZjN6Zr20JtbtREyfGZj4jshRDtM/m4bph01Gd+um/WJzLfP\
            vT1GX9XLX4DKRCjzZph1e8PLX98hfaIhxO9yQl9O3XdGyXpEa0+aiThNM+2IheyKKLff2ZaprwFUqCFgppDiJi5MMbsBYEZkiLQDECBCHLtRc0MTHgyNHwpYhsxSblSwubYRQtGewZ\
            FKVU1DvdA8hWk2g5N1UOCMPcLXWJi9n7OnwbXYZq0L9RDLSOeVfei+TFvFhaUqg+k7cij/gX3Jy3YWl3U9MulLoJp9G57aqVL7/9l+uWxQUrLE+nwpCmyetq1TxY+HANZ2nmTe6kFS\
            xPsIhBeepd2rDLivNLZwTZ33uJLAVAE=
            """),
        Fixture(.zstd, "run", size: 300000, crc: 0xF44EF25F, "KLUv/QRYVAAAEGFhAQD7/znAAgIAEGEDnwRhjV8Epg=="),
        Fixture(.zstd, "noise", size: 300, crc: 0xA67E1653, """
            KLUv/QRYYQkAh3xNNgbP1VrevT7MO2IjQkZyIFfJspdHZqZc4UqdnZg6x4CzDbdO4ZGJuUYjUkiOakOZAv2uQYS/OrTy8hLpMCe76hWQgsk9NdBWuGOsC2gYcBN9JAcgjikUF8KJ3o\
            U9H8bLsOo84Xlj5Fmlw007toV3pn0tkbtyE6b9yvUNagQuWNIX5QVTS7yKujgG1YZnjfYYsUM/ST67hGNOskj5qbrT4JTXH3hec5kneUZnsI31f+qHAnwAWF3R7WxfPSP/5p/1vk1C\
            5owbva5UKUEQWjtN7rNWpih0YsdaRSfYfk7J/VtAi4oEO8RN4x4fF6a4QTRNMQbAx1C8I5seCnQtvmFhLokrtmzzvNsewwiPrrD6+mUvSNQIMdr7ZDfIMRW9QnD0e/6tyEYDZ365zm\
            lBaQ==
            """),
        Fixture(.zstd, "several frames, one to skip", size: 500, crc: 0xF01B7316, """
            KLUv/QRYXQQAgggcHWC1zgEAgpwEVojL7OV3qAB8golp7ZaSXHwIXgInCiMUr2mPdfGrx5FQd/cLVdMMWwDae5jE6piUsvMcJLDxhT+QhCzUlWYFxwLWP4nFsYOXgd+UfxJWBJWRjl\
            yUFIY28P8k2nMavwZyGOaA5xQvLgkAREgBWoG7tNBhFubnvAX2BlVzTniWATttfBlTKk0YBQAAAGhlbGxvKLUv/SQAAQAAmenYUSi1L/0AWH0FABJLIh6AN80BqNHbbvPpgh7XrQjg\
            BE4RkkS2JLJcMAY0NQLGiXf0KNzDp7R6eXaPLtGdLO1AwOh4kyBYB8KCMMV7HFJ93tUeaA+dO1EoAc7jjZG6zB+1l3iMJAelAfg/6lLVjdYoEBRswHi8QbTFcNI7lPJiIQzYoiwKVo\
            g3CGMkTnspqVdBWwYnxJtEDQBUyAJKOW1fLZT6yrj5kV/y+N1ZCsilCGXsJEJVZRFMKDM=
            """),
        Fixture(.zstd, "many blocks that repeat tables and codes", size: 5205, crc: 0x68239C67, """
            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
            """),
        Fixture(.zstd, "small window", size: 2500, crc: 0xC47D21E9, """
            KLUv/UAAxAjMDAC2XUYccEvSBgBCxsgGszge0+mIGNCKyO7etFHUTg/lgU4AOQA3AD4V95V11mCxIBFFIsFBocFQBJDrr4o0LA4YxwCxXh5W7dAE4oAIAGBQMCBURL9p0xTNjiwax0\
            MBcafGyIKBQUBKGw0PC0WCRDQOBJJwBDh98UxvDm06llfTkkNTo/ynn/xMj7I8TX9a/Eo30b0jnmtjI4mFIyFAzMWal3s+uol493R2b3LcCke9yahU7KKSJfVmU7HYqeXuVLxloeYr\
            X6Md38H0vXmE9qJd7xXXWzl/a9552ltkWN4qNzk9vAvWcVpL/axmk/VXyJpVY7Uss47N1kOsuuyq+bSrjhWrIparaaom3b1KdFeterpKpfrKpI4VUT+EAT2oESgQRrf7WTpAQqIQJR\
            8QHCgJ8QF4ARVPOXzQbOObLfgFzGlPgequd5zjHSTeAt2KaoM0yiUgbHfOG7cNQy41TKkvIrS5QzBEkIwcM5WdGGgwyFrBhlPKIGp5Yqd/0nSgg4vtkaGeOJckFCIPoimh/r26NE+d\
            YWwEcKgCvAoAVhYrCcA74ZbbXNHZAygAJgAnAOFFvbxh65GejNRr9HDtBHoNOPGqCVTUDFOo0ditCYk1EhQNTqEFjVT9KHV/EZR6vxjHfNHKB9B+0OjXryx/rcsr2HN0vLDt3fLxiE\
            a8Bu3cajcS0g4u0Y4EthOAszM7ulO9sBMpsOuEsCvpFAiwGxqzZBcSAQPQ6B6n6CBMQjdQpYHu/EGgE2JMQRcRAl2dCh2ZJ3JbLWp3oiFFAlG4QMqQDPYQOIGYK1UdoOUvmquKSJAo\
            w7PDdMq0bM5j8hHij4KxlLAJcHB6mnqO2x8FId+HB5Nzj3rCCCCVRd+GMMhcQx7aH5c4GKjEJg07ERfmRpn2RUQGhNCvaFLzno3N5XLLKsHZM/DRaGNfEf08AKgR4ZqETlygg08na2\
            ykNcOntxUQSWX4lcMTpkuKP1C0ME47UUgjA5TB072A44Nst5ras4ZdCTUFAMJIEgugxQOkSGjcqt4TBYDnIsJ36KfMdU7mSMTHxY7WNlcTxJxN9yVsIVa51knl2E5fx5SrCil3qdSh\
            XAS3UjRcmR+OIshCwzHITAMs+BBQQ3WbNkFQ8TUSNaRBHbdCM59dYTUOqk7dXyBUy62iZwxQELckEhwNgzCV6qD+UKugppieyANMrLZVisqDiVShKNjE6HI639jwoxYh0UO36LCJ3n\
            MmnJU=
            """),
        Fixture(.zstd, "text of one repeated byte", size: 1583, crc: 0xD733C9BD, """
            KLUv/QRgIAgA1irvluzqAvoM/JzCE5pOhipHx5hNmnJIu74C+z4UvBnnISfVmbCxMebO1ks+Vjw6orNiXJPh7y29aGFNJTqfAw6zQLXRE72IrL1nIHtEOUa56qYLimRr+cZq9Q3k7q\
            iNjXfJSiTyibJl26/xQtpTIPZsS6MKeVPe4vy2wPA5qn0KL0Mak49q30LTIwN73/WSUXbKSOBlKniqA416P5DCcB2BOFcedTIvm9oq91kGJw1gbKJAO4vp8EzgmdzUdUx6jtA0Hdwr\
            dtLjWLoQQ8OUZlEa432XDPcShqi3k4xaI6EaQbuvAVO5DdOU1yYL0DEmzQGnz2FBFpD65fnyHirITWZqzhWVBADUAnh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eH\
            h4eHh4eHh4eCqoQKl2MAIjKkOnBxFAJISM8P8/ejg1Q6RmyDixWgLjGdU2AudjfSNQ7fYcnQFNj7LuAtbg09m1cNprntdhMTxjTeOFy5KEvH7hC13HqYHNbwpfTqGE4iadHmrSVlEI\
            ZuXcYzlJ6X4=
            """),
        Fixture(.zstd, "four byte values", size: 400, crc: 0x1C9D39B8, """
            KLUv/WCQANUEABIGB4IyEMcIOaVQGIRCQi4lC86sxAC72hh6mtbowgE5IEACYigsDycJKAtAAwgOCt2gFi837rqafKBY4NgOKBguUnfIgA0oACgGx5URaQBJZ5gv1B1IA9A4cghpAF\
            Fy90GXhJIWzAMIF2CYa4BH6OWixIJZgS94gpALAbcR6kguiNYZYjhoKFXWNOERHjRYVxC6Psc2gmS/vVg=
            """),
        Fixture(.gzip, "empty", size: 0, crc: 0x00000000, "H4sIAAAAAAAAAwMAAAAAAAAAAAA="),
        Fixture(.gzip, "rows -1", size: 1106, crc: 0xC69163D1, """
            H4sIAAAAAAAEA11Ty2rdMBDd5yvyAWKYhx6jZXZdFEqgP+DkumCaa4deJ5C/78iVZN3uzLx8Xlou7nXZv9x03T7W3a3bPj8QIrqf89vj0+fy6cgHyOxKlc6qRASv7n1aLqXD7tu0/J\
            ocKYPmY1jO4ZwQFI+qd88fy765EARsq+wG93S97fOfy3R1xLaP/WysZ2NkkHRMp3qADUBkd5vX/fFlev1dLmkdD6qQ1G3v81rKefhBzh5Cx00Dz4LIeNYlIvd9ub1sq2MUSLlBIm51\
            EpuPBROJ+3F72wx8hBT7Bd8mUyYQ6vWRbw4RfLpjQbEypCgQ6b6XBiqJBULqZ/XUWwkhYe/kJllgQCmIGYc7Gg22NILciROOUjEPKz4rsLQf2NfBX00Ru1wVZF/d8BrGcqhlTQq+q8\
            JxgJ8tcf9wNrdVGDh1jFoZ5RAgdjc5t7hgKCkcsyHY3FBR0NhOmS896Z4DoC/6SMuzN8W6xFJ5SsCKTxrH5GUgI51jyGDxuwMSq1h2OvzXShW/+ATUaUmLdU5HWKq+kk/kySw0g8b/\
            eKwahRKT7oop3l7qEcq7ldHinO19URHDy+A8I4LpUN+99yeG8n6s8/AX0WORxlIEAAA=
            """),
        Fixture(.gzip, "rows -6", size: 1106, crc: 0xC69163D1, """
            H4sIAAAAAAAAA11TS27dMAzc5xQ5gEDwI4nUMrsuChQFegEnzwWM5j0HfU6A3r6SI8lylhp+NEMOl4t7WbZ/brqu77fN3dZtfiBEdL/m18enj+XDkQ+Q2BWUDlQigjf3Ni2XEmH3bV\
            p+T46MwdKeLEdyUgTDHfXu5/uyrS4EAfzsGtzT9b7Nfy/T1RFzyWxtY20bI4Ponq21AWcCkd19vm2Pz9PLnxKzmh7MQM2tb/OtwGn4ICUPofOmQWdhlHXWIiL3fbk/rzfHKKCpV3DD\
            SXJ+LJxI3I/765rJR9DYO/iWqYlAqOOj3hQieD2poFgVUhSIdI7pUKssELS3tUOKEYJij6Q2ssCQ15IhxqGPxUxbmkDuwgnHUTEPJT4ZsLQPuOq3PBHu37Kv2/AWRjhU2NTA96lwHO\
            in7LhPnm3bJgz50bhYhVMIEA+KqdkFQ3HhODnBJsvEwGKrkcHTngNkgxa0+dnnifURS9UpASs/aRrVyyBGusaQAL8QiXVYuXX4EtJaJl6Buixptk66m6V9kg7mmlfI52Pw2C6t2KSP\
            P5Nsl7qb8lTCp0PB4r4CywAzIkg3i/fn+8mRh//RY5HGUgQAAA==
            """),
        Fixture(.gzip, "rows -9", size: 1106, crc: 0xC69163D1, """
            H4sIAAAAAAACA11TS27dMAzc5xQ5gEDwI4nUMrsuChQFegEnzwWM5j0HfU6A3r6SI8lylhp+NEMOl4t7WbZ/brqu77fN3dZtfiBEdL/m18enj+XDkQ+Q2BWUDlQigjf3Ni2XEmH3bV\
            p+T46MwdKeLEdyUgTDHfXu5/uyrS4EAfzsGtzT9b7Nfy/T1RFzyWxtY20bI4Ponq21AWcCkd19vm2Pz9PLnxKzmh7MQM2tb/OtwGn4ICUPofOmQWdhlHXWIiL3fbk/rzfHKKCpV3DD\
            SXJ+LJxI3I/765rJR9DYO/iWqYlAqOOj3hQieD2poFgVUhSIdI7pUKssELS3tUOKEYJij6Q2ssCQ15IhxqGPxUxbmkDuwgnHUTEPJT4ZsLQPuOq3PBHu37Kv2/AWRjhU2NTA96lwHO\
            in7LhPnm3bJgz50bhYhVMIEA+KqdkFQ3HhODnBJsvEwGKrkcHTngNkgxa0+dnnifURS9UpASs/aRrVyyBGusaQAL8QiXVYuXX4EtJaJl6Buixptk66m6V9kg7mmlfI52Pw2C6t2KSP\
            P5Nsl7qb8lTCp0PB4r4CywAzIkg3i/fn+8mRh//RY5HGUgQAAA==
            """),
        Fixture(.gzip, "run", size: 300000, crc: 0xF44EF25F, """
            H4sIAAAAAAACA+3BAQ0AAADCoKzvX8IeDigAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA\
            AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA\
            AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA\
            AAAAAAAPgxX/JO9OCTBAA=
            """),
        Fixture(.gzip, "noise", size: 300, crc: 0xA67E1653, """
            H4sIAAAAAAAAAwEsAdP+h3xNNgbP1VrevT7MO2IjQkZyIFfJspdHZqZc4UqdnZg6x4CzDbdO4ZGJuUYjUkiOakOZAv2uQYS/OrTy8hLpMCe76hWQgsk9NdBWuGOsC2gYcBN9JAcgji\
            kUF8KJ3oU9H8bLsOo84Xlj5Fmlw007toV3pn0tkbtyE6b9yvUNagQuWNIX5QVTS7yKujgG1YZnjfYYsUM/ST67hGNOskj5qbrT4JTXH3hec5kneUZnsI31f+qHAnwAWF3R7WxfPSP/\
            5p/1vk1C5owbva5UKUEQWjtN7rNWpih0YsdaRSfYfk7J/VtAi4oEO8RN4x4fF6a4QTRNMQbAx1C8I5seCnQtvmFhLokrtmzzvNsewwiPrrD6+mUvSNQIMdr7ZDfIMRW9QnD0e/6tyE\
            YDZ365UxZ+piwBAAA=
            """),
        Fixture(.gzip, "every header field", size: 300, crc: 0x09366390, """
            H4sIHgECAwQAAwYAQUICAHh5cm93cy5jc3YAYSBjb21tZW50AGLsTY87DsIwEER7TsEBRit7Hf9KOgoaJC5giJEsiI2IQeL24BA+7cyb2dnU45DqA2Eot1yRS40LKYTALp6Xq3u6Q3\
            aaPKOp8qcqI6hzuITUN4exDukYIB2T8xOsfrC3gpyY1A7bW6oFWisS71aN1TDWeO3DAMncyE+tmWuNYVJ2ou1cwK8BhjHGXJf7cDg1z824do6sQ7nE3GT/d8D7jvR3t/z7sy16/TmH\
            pMQmjfuSwUKR9S3xBJBjNgksAQAA
            """),
        Fixture(.gzip, "several members", size: 500, crc: 0xF01B7316, """
            H4sIAAAAAAAEA0WOQQqDMBBF9z2FB/iEycTEuHTXbaEXSDWFQE1KjUJvXxOkbt+895kwYQz5CzenNWbElP1FEhHu/tUMW9ggWy16RqHypMqQaC3eLkzlwri68HSQloXtq6xOue9IWK\
            q0xW0NOUFrJfaqtBrDvGT/mdwMyXtP/1lzzBrDQnXV7o4B3h8wjMXH3Dzc+AMQJxXLyAAAAB+LCAAAAAAAAAMDAAAAAAAAAAAAH4sIAAAAAAACA1WPTQrCMBCF956iBxiGTNJkkmV3\
            LgQRvEBqI4T+YmrPbws21u373vuYaU8khIWzj08P2lpkC+MUhi12UPVpDq/G9+BcidrC5GOzIhJwD11RLXEBrRU6uY+I4BJTPQ4ghUJ2eSH3nNTaN7BlCq6pG4GkQTbZUO5NdoSKcq\
            6P52iDJUMKw1zU/tFu3MDtHedVZxQa+md82LJUqDlr7e8VSwJZZOK+QqklCgWnDypZVGMsAQAA
            """),
        Fixture(.gzip, "zlib", size: 400, crc: 0x57997C73, """
            eNpNj0uOwjAQRPecggO0Wu72f8luFiONkOYChhjJgthoYpC4/cQhCdk+vy5XpQ7Oqb4g9OWRK+RS446EEPAbb/vDMz2BlEbP0Ch9qDQClYN7SF17YfgK6RKAHKPzkyw/srcCnZiogu\
            Mj1QJaSxTvVA2Hfqjxrws9EHMzl1gzxxrDKO1k2zmAxwKGYYi57k/hfG1vbta1c2gdlHvMDfvNB94r1Gtv2uxsjcad8xERfKfhVDKwkGj9esELJzn6pnUiCT/DrYzlDVqzJqjFtJ5Q\
            0sq3e702qOxmxT/kkGzE
            """),
        Fixture(.gzip, "zlib, small window", size: 400, crc: 0x57997C73, """
            GJVNj0uOwjAQRPecggO0Wu72f8luFiONkOYChhjJgthoYpC4/cQhCdk+vy5XpQ7Oqb4g9OWRK+RS446EEPAbb/vDMz2BlEbP0Ch9qDQClYN7SF17YfgK6RKAHKPzkyw/srcCnZiogu\
            Mj1QJaSxTvVA2Hfqjxrws9EHMzl1gzxxrDKO1k2zmAxwKGYYi57k/hfG1vbta1c2gdlHvMDfvNB94r1Gtv2uxsjcad8xERfKfhVDKwkGj9esELJzn6pnUiCT/DrYzlDVqzJqjFtJ5Q\
            0sq3e702qOxmxT/kkGzE
            """),
        Fixture(.gzip, "zlib, fixed codes", size: 400, crc: 0x57997C73, """
            eAHLTNFJziyp1EnMzS/NK9HJyy9J5TI0MDDQCUnNUXAsyyzTMTQx1bM00gGJGiJEjc0M9EwsdAoSM1NAMkY6HomZaYk6hhZGehaWYMXGCMWW5gZ6FgZgUROdwNLMknwdU1NjPQOIqa\
            Y6jrnFJalFKYm5OoZGRiCVMGPNoMaamRnpGZuDVZtDDTACOsDMSKc4Na9EISkxORskZwFVbmphoWduoZNfkJoHErZEssDS0kTPFO5uQyR/glwE9CdUk6Ghjk9mcVJ+no6RgbGeuSVc\
            hxFM3NAYqN4M5CZDYx3/4px8oOPN9MzN4CaYwFSaWxrqGRvCxZH9a2lqpmdijuQLAOSQbMQ=
            """),
        Fixture(.gzip, "zlib, stored", size: 400, crc: 0x57997C73, """
            eAEBkAFv/mlkLGNpdHksYW1vdW50LG5vdGUKMTAwMCxUZWwgQXZpdiwxNDUuOTIsCjEwMDEsVGVsIEF2aXYsMzYwLjQ4LHBhaWQKMTAwMixIYWlmYSwxODIuODksCjEwMDMsVGVsIE\
            F2aXYsOTcwLjgwLAoxMDA0LFF1aXRvLDU1My4wMiwKMTAwNSxBbXN0ZXJkYW0sMTIyLjgwLHBhaWQKMTAwNixIYWlmYSw2NjIuMzcsCjEwMDcsUXVpdG8sMjYwLjYyLHNlbnQgYmFj\
            awoxMDA4LEhhaWZhLDU4OC43OCxvcGVuCjEwMDksQW1zdGVyZGFtLDk5NC41OCxwYWlkCjEwMTAsVGVsIEF2aXYsNTUzLjkyLG9wZW4KMTAxMSxMaXNib24sMjAzLjc5LHBhaWQKMT\
            AxMixMaXNib24sMTMzLjk2LAoxMDEzLE9zbG8sMTI2Ljc2LG9wZW4KMTAxNCxMaXNib24sNzkxLjMxLG9wZW4KMTAxNSxBbXN0ZXJkYW0sOTU2LjQ3LHNlbnQgYmFjawrkkGzE
            """),
        Fixture(.lz4Raw, "empty", size: 0, crc: 0x00000000, "AA=="),
        Fixture(.lz4Raw, "rows -1", size: 1106, crc: 0xC69163D1, """
            8BppZCxjaXR5LGFtb3VudCxub3RlCjEwMDAsVGVsIEF2aXYsMTQ1LjkyLBYAFjEWALAzNjAuNDgscGFpZBoA4TIsSGFpZmEsMTgyLjg5LQAWMy0AYTk3MC44MBYA0jQsUXVpdG8sNT\
            UzLjBWAPAANSxBbXN0ZXJkYW0sMTIyKgAEVwATNlcAYTY2Mi4zN0EAEzdBAPABMjYwLjYyLHNlbnQgYmFja4YAEzgvALA1ODguNzgsb3BlbhcAFzlhAFU5OTQuNbgAFzHoAACSACQ5\
            MjUA9AExMSxMaXNib24sMjAzLjc5kwAkMTIYAGAxMzMuOTaUAOUxMyxPc2xvLDEyNi43NkIAFDQqAGU3OTEuMzEYAAjwAGk5NTYuNDfGACMxNuIAajE2My42MRwAFzfLAGU3MjMuNT\
            dXABY4cAFlODEwLjcwGgATOVEAYDI1Mi4wM7IAJzIwSABkODY2Ljcz4QAVMvkAKDEwKwEnMjIzAGQ0OTguMjNhABMyAAFVODMzLjJ3ACMyNI4BODQ4NRcAEzUXAFU4NzguNBYBJzI2\
            vwBCOTUuOagABO4BZTgzMi4yN6QAEzjSAFU5NTUuNs4BIzI5WwAwNjA1hgIIOgEkMzCOAWQ4MzguODZLABcz1AJgNDI1LjA0IAEUM9ACRTQyLjBjARMz6AAzMzUwoAAUM+QANzc0M8\
            0AFTPkAEs1OS4wiQASNi0CWzg0Mi41GwATN8AAVTM0Ny4x1wAUM9cCITk3LQID1wImMzkyAVo3NjYuMg0DIzQwJAEQNScCBZYBIzQxZAAhMTiVAgibABg04wEwOTkwfgJXCjEwNDP6\
            AVUyMDAuMy0CJjQ0hACANTUzLjMzLAo=
            """),
        Fixture(.lz4Raw, "rows -12", size: 1106, crc: 0xC69163D1, """
            8BppZCxjaXR5LGFtb3VudCxub3RlCjEwMDAsVGVsIEF2aXYsMTQ1LjkyLBYAFjEWALAzNjAuNDgscGFpZBoA4TIsSGFpZmEsMTgyLjg5LQAWMy0AYTk3MC44MBYA0jQsUXVpdG8sNT\
            UzLjBWAPAANSxBbXN0ZXJkYW0sMTIyKgAEVwATNlcAYTY2Mi4zNy4AEzdBAPABMjYwLjYyLHNlbnQgYmFjaxwAEzgvALA1ODguNzgsb3BlbhcAFzlhAFU5OTQuNbgAFzHoAACSACQ5\
            MjUA9QExMSxMaXNib24sMjAzLjc5MgAUMhgAcDEzMy45NiwUANUzLE9zbG8sMTI2Ljc2QgAUNCoAZTc5MS4zMRgAGDWPAFk1Ni40N8YAIzE24gBqMTYzLjYxHAAXNzwAZTcyMy41N1\
            cAFjjLAGU4MTAuNzAaABQ5MwFQNTIuMDOyACcyMEgAZDg2Ni43M+EAJTIx4QAYMCsBJzIyMwBkNDk4LjIzYQATMgABZTgzMy4yMBYAEzSOATg0ODUXABM1FwBlODc4LjQxFwAXNr8A\
            Qjk1LjmoAATuAWU4MzIuMjeMABM4FwBWOTU1LjajABQ5LwIgMDWGAgg6ASQzMNcAZDgzOC44NjQAFzPUAnA0MjUuMDQsFgAUMrwANTIuMGMBEzPoADMzNTCgABQz5AA3NzQzzQAVM+\
            QASzU5LjCJABM2LQFLNDIuNRsAEzc3AGUzNDcuMTijAATXAiE5Ny0CBGUAFjm6AFo3NjYuMg0DJDQwagMAJwIFfwElNDGqAwGVAgkzABkyKQMQMH4CABcAFzMXAFUyMDAuMy0CKTQ0\
            QANQLjMzLAo=
            """),
        Fixture(.lz4Raw, "run", size: 70000, crc: 0x1229E204, """
            H2EBAP////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////\
            //////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////\
            //////////////////////////////////////////////////////////////////////////////////////////////9pUGFhYWFh
            """),
        Fixture(.lz4Hadoop, "one block", size: 1106, crc: 0xC69163D1, """
            AAAEUgAAAoTwGmlkLGNpdHksYW1vdW50LG5vdGUKMTAwMCxUZWwgQXZpdiwxNDUuOTIsFgAWMRYAsDM2MC40OCxwYWlkGgDhMixIYWlmYSwxODIuODktABYzLQBhOTcwLjgwFgDSNC\
            xRdWl0byw1NTMuMFYA8AA1LEFtc3RlcmRhbSwxMjIqAARXABM2VwBhNjYyLjM3QQATN0EA8AEyNjAuNjIsc2VudCBiYWNrhgATOC8AsDU4OC43OCxvcGVuFwAXOWEAVTk5NC41uAAX\
            MegAAJIAJDkyNQD0ATExLExpc2JvbiwyMDMuNzmTACQxMhgAYDEzMy45NpQA5TEzLE9zbG8sMTI2Ljc2QgAUNCoAZTc5MS4zMRgACPAAaTk1Ni40N8YAIzE24gBqMTYzLjYxHAAXN8\
            sAZTcyMy41N1cAFjhwAWU4MTAuNzAaABM5UQBgMjUyLjAzsgAnMjBIAGQ4NjYuNzPhABUy+QAoMTArAScyMjMAZDQ5OC4yM2EAEzIAAVU4MzMuMncAIzI0jgE4NDg1FwATNRcAVTg3\
            OC40FgEnMja/AEI5NS45qAAE7gFlODMyLjI3pAATONIAVTk1NS42zgEjMjlbADA2MDWGAgg6ASQzMI4BZDgzOC44NksAFzPUAmA0MjUuMDQgARQz0AJFNDIuMGMBEzPoADMzNTCgAB\
            Qz5AA3NzQzzQAVM+QASzU5LjCJABI2LQJbODQyLjUbABM3wABVMzQ3LjHXABQz1wIhOTctAgPXAiYzOTIBWjc2Ni4yDQMjNDAkARA1JwIFlgEjNDFkACExOJUCCJsAGDTjATA5OTB+\
            AlcKMTA0M/oBVTIwMC4zLQImNDSEAIA1NTMuMzMsCg==
            """),
        Fixture(.lz4Hadoop, "two blocks", size: 1106, crc: 0xC69163D1, """
            AAACvAAAAbrwGmlkLGNpdHksYW1vdW50LG5vdGUKMTAwMCxUZWwgQXZpdiwxNDUuOTIsFgAWMRYAsDM2MC40OCxwYWlkGgDhMixIYWlmYSwxODIuODktABYzLQBhOTcwLjgwFgDSNC\
            xRdWl0byw1NTMuMFYA8AA1LEFtc3RlcmRhbSwxMjIqAARXABM2VwBhNjYyLjM3QQATN0EA8AEyNjAuNjIsc2VudCBiYWNrhgATOC8AsDU4OC43OCxvcGVuFwAXOWEAVTk5NC41uAAX\
            MegAAJIAJDkyNQD0ATExLExpc2JvbiwyMDMuNzmTACQxMhgAYDEzMy45NpQA5TEzLE9zbG8sMTI2Ljc2QgAUNCoAZTc5MS4zMRgACPAAaTk1Ni40N8YAIzE24gBqMTYzLjYxHAAXN8\
            sAZTcyMy41N1cAFjhwAWU4MTAuNzAaABM5UQBgMjUyLjAzsgAnMjBIAGQ4NjYuNzPhABUy+QAoMTArAScyMjMAZDQ5OC4yM2EAEzIAAVU4MzMuMncAIzI0jgE4NDg1FwATNRcAVTg3\
            OC40FgEnMja/AEI5NS45qAAE7gFlODMyLjI3pABgOCxRdWl0AAABlgAAARb0LW8sOTU1LjY4LHBhaWQKMTAyOSxIYWlmYSw2MDUuODksc2VudCBiYWNrCjEwMzAsTGlzYm9uLDgzOC\
            44NjQA8AQzMSxUZWwgQXZpdiw0MjUuMDQsLgATMkoAoDQyLjA3LG9wZW4WANEzLE9zbG8sMzUwLjkzKAATNCgAZTc0My40MSkAEzUXAFs4NTkuMIkAEjZFAFs4NDIuNRsAEzc3AFUz\
            NDcuMdcAIzM4FwBWOTc2LjSOABY5ugBpNzY2LjIy8QD0ADQwLFF1aXRvLDUyMy41MJsAIzQxTQBqMTgxLjMxMwDwAzIsQW1zdGVyZGFtLDk5MC42MeUAJzQzFwBkMjAwLjMzPgEmND\
            SEAIA1NTMuMzMsCg==
            """),
        Fixture(.lz4Hadoop, "one size for two blocks", size: 1106, crc: 0xC69163D1, """
            AAAEUgAAAbrwGmlkLGNpdHksYW1vdW50LG5vdGUKMTAwMCxUZWwgQXZpdiwxNDUuOTIsFgAWMRYAsDM2MC40OCxwYWlkGgDhMixIYWlmYSwxODIuODktABYzLQBhOTcwLjgwFgDSNC\
            xRdWl0byw1NTMuMFYA8AA1LEFtc3RlcmRhbSwxMjIqAARXABM2VwBhNjYyLjM3QQATN0EA8AEyNjAuNjIsc2VudCBiYWNrhgATOC8AsDU4OC43OCxvcGVuFwAXOWEAVTk5NC41uAAX\
            MegAAJIAJDkyNQD0ATExLExpc2JvbiwyMDMuNzmTACQxMhgAYDEzMy45NpQA5TEzLE9zbG8sMTI2Ljc2QgAUNCoAZTc5MS4zMRgACPAAaTk1Ni40N8YAIzE24gBqMTYzLjYxHAAXN8\
            sAZTcyMy41N1cAFjhwAWU4MTAuNzAaABM5UQBgMjUyLjAzsgAnMjBIAGQ4NjYuNzPhABUy+QAoMTArAScyMjMAZDQ5OC4yM2EAEzIAAVU4MzMuMncAIzI0jgE4NDg1FwATNRcAVTg3\
            OC40FgEnMja/AEI5NS45qAAE7gFlODMyLjI3pABgOCxRdWl0AAABFvQtbyw5NTUuNjgscGFpZAoxMDI5LEhhaWZhLDYwNS44OSxzZW50IGJhY2sKMTAzMCxMaXNib24sODM4Ljg2NA\
            DwBDMxLFRlbCBBdml2LDQyNS4wNCwuABMySgCgNDIuMDcsb3BlbhYA0TMsT3NsbywzNTAuOTMoABM0KABlNzQzLjQxKQATNRcAWzg1OS4wiQASNkUAWzg0Mi41GwATNzcAVTM0Ny4x\
            1wAjMzgXAFY5NzYuNI4AFjm6AGk3NjYuMjLxAPQANDAsUXVpdG8sNTIzLjUwmwAjNDFNAGoxODEuMzEzAPADMixBbXN0ZXJkYW0sOTkwLjYx5QAnNDMXAGQyMDAuMzM+ASY0NIQAgD\
            U1My4zMywK
            """),
        Fixture(.lz4Hadoop, "frame", size: 1106, crc: 0xC69163D1, """
            BCJNGGRAp3UCAADwGmlkLGNpdHksYW1vdW50LG5vdGUKMTAwMCxUZWwgQXZpdiwxNDUuOTIsFgAWMRYAsDM2MC40OCxwYWlkGgDhMixIYWlmYSwxODIuODktABYzLQBhOTcwLjgwFg\
            DSNCxRdWl0byw1NTMuMFYA8AA1LEFtc3RlcmRhbSwxMjIqAARXABM2VwBhNjYyLjM3LgATN0EA8AEyNjAuNjIsc2VudCBiYWNrHAATOC8AsDU4OC43OCxvcGVuFwAXOWEAVTk5NC41\
            uAAXMegAAJIAJDkyNQD1ATExLExpc2JvbiwyMDMuNzkyABQyGABgMTMzLjk2lADlMTMsT3NsbywxMjYuNzZCABQ0KgBlNzkxLjMxGAAI8ABpOTU2LjQ3xgAjMTbiAGoxNjMuNjEcAB\
            c3PABlNzIzLjU3VwAWOMsAZTgxMC43MBoAFDkzAVA1Mi4wM7IAJzIwSABkODY2Ljcz4QAVMvkAKDEwKwEnMjIzAGQ0OTguMjNhABMyAAFVODMzLjJ3ACMyNI4BODQ4NRcAEzUXAFU4\
            NzguNBYBJzI2vwBCOTUuOagABO4BZTgzMi4yN4wAEzgXAFY5NTUuNqMAFDkvAiAwNYYCCDoBJDMw1wBkODM4Ljg2NAAXM9QCYDQyNS4wNHgAFDPQAkU0Mi4wYwETM+gAMzM1MKAAFD\
            PkADc3NDPNABUz5ABLNTkuMIkAEzYtAUs0Mi41GwATNzcAVTM0Ny4x1wAUM9cCITk3LQIEjgAWOboAWjc2Ni4yDQMkNDBqAwAnAgV/ASU0MaoDAZUCCTMAGTIpAxAwfgIAFwAXMxcA\
            VTIwMC4zLQIpNDRAA1AuMzMsCgAAAAC79V2z
            """),
        Fixture(.lz4Hadoop, "frame with all checksums and its size", size: 1106, crc: 0xC69163D1, """
            BCJNGHRAvXUCAADwGmlkLGNpdHksYW1vdW50LG5vdGUKMTAwMCxUZWwgQXZpdiwxNDUuOTIsFgAWMRYAsDM2MC40OCxwYWlkGgDhMixIYWlmYSwxODIuODktABYzLQBhOTcwLjgwFg\
            DSNCxRdWl0byw1NTMuMFYA8AA1LEFtc3RlcmRhbSwxMjIqAARXABM2VwBhNjYyLjM3LgATN0EA8AEyNjAuNjIsc2VudCBiYWNrHAATOC8AsDU4OC43OCxvcGVuFwAXOWEAVTk5NC41\
            uAAXMegAAJIAJDkyNQD1ATExLExpc2JvbiwyMDMuNzkyABQyGABgMTMzLjk2lADlMTMsT3NsbywxMjYuNzZCABQ0KgBlNzkxLjMxGAAI8ABpOTU2LjQ3xgAjMTbiAGoxNjMuNjEcAB\
            c3PABlNzIzLjU3VwAWOMsAZTgxMC43MBoAFDkzAVA1Mi4wM7IAJzIwSABkODY2Ljcz4QAVMvkAKDEwKwEnMjIzAGQ0OTguMjNhABMyAAFVODMzLjJ3ACMyNI4BODQ4NRcAEzUXAFU4\
            NzguNBYBJzI2vwBCOTUuOagABO4BZTgzMi4yN4wAEzgXAFY5NTUuNqMAFDkvAiAwNYYCCDoBJDMw1wBkODM4Ljg2NAAXM9QCYDQyNS4wNHgAFDPQAkU0Mi4wYwETM+gAMzM1MKAAFD\
            PkADc3NDPNABUz5ABLNTkuMIkAEzYtAUs0Mi41GwATNzcAVTM0Ny4x1wAUM9cCITk3LQIEjgAWOboAWjc2Ni4yDQMkNDBqAwAnAgV/ASU0MaoDAZUCCTMAGTIpAxAwfgIAFwAXMxcA\
            VTIwMC4zLQIpNDRAA1AuMzMsCqyrCEgAAAAAu/Vdsw==
            """),
        Fixture(.lz4Hadoop, "frame with linked blocks", size: 71106, crc: 0x3100EB9B, """
            BCJNGEBAwAsBAAAfYQEA//////////////////////////////////////////////////////////////////////////////////////////////////////////////////////\
            //////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////\
            /////////////////////////////////////////////////////////////////////////////////////+dQYWFhYWGmAgAADwEA//////////////////////9u9h9pZCxjaX\
            R5LGFtb3VudCxub3RlCjEwMDAsVGVsIEF2aXYsMTQ1LjkyLAoxMDAxFgDxDjM2MC40OCxwYWlkCjEwMDIsSGFpZmEsMTgyLjg5LQAWMy0AYTk3MC44MBYA0jQsUXVpdG8sNTUzLjBW\
            APUDNSxBbXN0ZXJkYW0sMTIyLjgwVwATNlcAYTY2Mi4zN0EAEzdBAPMGMjYwLjYyLHNlbnQgYmFjawoxMDA4LwD3ATU4OC43OCxvcGVuCjEwMDlhAFU5OTQuNbgAFzHoAGQ1NTMuOT\
            I1APQBMTEsTGlzYm9uLDIwMy43OZMAJDEyGAD1CTEzMy45NiwKMTAxMyxPc2xvLDEyNi43NkIAFDQqAGU3OTEuMzEYAAjwAGk5NTYuNDfGACMxNuIAajE2My42MRwAFzfLAGU3MjMu\
            NTdXABY4cAFlODEwLjcwGgATOVEAxzI1Mi4wMywKMTAyMEgAZDg2Ni43M+EAFTL5ACgxMCsBJzIyMwBkNDk4LjIzYQATMgABVTgzMy4ydwAjMjSOATg0ODUXABM1FwBVODc4LjQWAS\
            cyNr8AQjk1LjmoAATuAWU4MzIuMjekABM4RgJlOTU1LjY4FwATOVsAaTYwNS44OToBJDMwjgFkODM4Ljg2NAAXM9QCtDQyNS4wNCwKMTAz0AJFNDIuMGMBEzPoADMzNTCgABQz5AA3\
            NzQzzQAVM+QASzU5LjCJABI2LQJbODQyLjUbABM3wABVMzQ3LjHXABQz1wIhOTctAgPXAiYzOTIBWjc2Ni4yDQMjNDAkAVU1MjMuNZYBIzQxZAAhMTiVAggkARg04wHHOTkwLjYxLA\
            oxMDQz+gFVMjAwLjMtAiY0NIQAgDU1My4zMywKAAAAAA==
            """),
        Fixture(.lz4Hadoop, "frame, stored", size: 300, crc: 0xA67E1653, """
            BCJNGGRApywBAICHfE02Bs/VWt69Psw7YiNCRnIgV8myl0dmplzhSp2dmDrHgLMNt07hkYm5RiNSSI5qQ5kC/a5BhL86tPLyEukwJ7vqFZCCyT010Fa4Y6wLaBhwE30kByCOKRQXwo\
            nehT0fxsuw6jzheWPkWaXDTTu2hXemfS2Ru3ITpv3K9Q1qBC5Y0hflBVNLvIq6OAbVhmeN9hixQz9JPruEY06ySPmputPglNcfeF5zmSd5RmewjfV/6ocCfABYXdHtbF89I//mn/W+\
            TULmjBu9rlQpQRBaO03us1amKHRix1pFJ9h+Tsn9W0CLigQ7xE3jHh8XprhBNE0xBsDHULwjmx4KdC2+YWEuiSu2bPO82x7DCI+usPr6ZS9I1Agx2vtkN8gxFb1CcPR7/q3IRgNnfr\
            kAAAAAQqJTSQ==
            """),
        Fixture(.lz4Hadoop, "two frames", size: 600, crc: 0x813EB78D, """
            BCJNGGRAp+gAAADwGmlkLGNpdHksYW1vdW50LG5vdGUKMTAwMCxUZWwgQXZpdiwxNDUuOTIsFgAWMRYAsDM2MC40OCxwYWlkGgDhMixIYWlmYSwxODIuODktABYzLQBhOTcwLjgwFg\
            DSNCxRdWl0byw1NTMuMFYA8AA1LEFtc3RlcmRhbSwxMjIqAARXABM2VwBhNjYyLjM3QQATN0EA8AEyNjAuNjIsc2VudCBiYWNrhgATOC8AsDU4OC43OCxvcGVuFwAXOWEAVTk5NC41\
            uAAXMegAAJIAJDkyNQDwBTExLExpc2JvbiwyMDMuNzkscGFpAAAAAOs1WdYEIk0YZECn2gAAAPAGZAoxMDEyLExpc2JvbiwxMzMuOTYsFADwAzMsT3NsbywxMjYuNzYsb3BlbhYAFD\
            QqAGU3OTEuMzEYAPANNSxBbXN0ZXJkYW0sOTU2LjQ3LHNlbnQgYmFjazgA6jYsUXVpdG8sMTYzLjYxHAAXNzwAZTcyMy41N1cA9QI4LFRlbCBBdml2LDgxMC43MBoAEzlRAGAyNTIu\
            MDOyACcyMEgAoDg2Ni43MyxwYWnhACQyMbcAZTEwNC41OBgAFzIzAGQ0OTguMjNhABMyAAHAODMzLjIwLG9wZW4KAAAAANAUADY=
            """),
        Fixture(.lz4Hadoop, "without a frame", size: 1106, crc: 0xC69163D1, """
            8BppZCxjaXR5LGFtb3VudCxub3RlCjEwMDAsVGVsIEF2aXYsMTQ1LjkyLBYAFjEWALAzNjAuNDgscGFpZBoA4TIsSGFpZmEsMTgyLjg5LQAWMy0AYTk3MC44MBYA0jQsUXVpdG8sNT\
            UzLjBWAPAANSxBbXN0ZXJkYW0sMTIyKgAEVwATNlcAYTY2Mi4zN0EAEzdBAPABMjYwLjYyLHNlbnQgYmFja4YAEzgvALA1ODguNzgsb3BlbhcAFzlhAFU5OTQuNbgAFzHoAACSACQ5\
            MjUA9AExMSxMaXNib24sMjAzLjc5kwAkMTIYAGAxMzMuOTaUAOUxMyxPc2xvLDEyNi43NkIAFDQqAGU3OTEuMzEYAAjwAGk5NTYuNDfGACMxNuIAajE2My42MRwAFzfLAGU3MjMuNT\
            dXABY4cAFlODEwLjcwGgATOVEAYDI1Mi4wM7IAJzIwSABkODY2Ljcz4QAVMvkAKDEwKwEnMjIzAGQ0OTguMjNhABMyAAFVODMzLjJ3ACMyNI4BODQ4NRcAEzUXAFU4NzguNBYBJzI2\
            vwBCOTUuOagABO4BZTgzMi4yN6QAEzjSAFU5NTUuNs4BIzI5WwAwNjA1hgIIOgEkMzCOAWQ4MzguODZLABcz1AJgNDI1LjA0IAEUM9ACRTQyLjBjARMz6AAzMzUwoAAUM+QANzc0M8\
            0AFTPkAEs1OS4wiQASNi0CWzg0Mi41GwATN8AAVTM0Ny4x1wAUM9cCITk3LQID1wImMzkyAVo3NjYuMg0DIzQwJAEQNScCBZYBIzQxZAAhMTiVAgibABg04wEwOTkwfgJXCjEwNDP6\
            AVUyMDAuMy0CJjQ0hACANTUzLjMzLAo=
            """),
        Fixture(.lzo, "empty", size: 0, crc: 0x00000000, "EQAA"),
        Fixture(.lzo, "rows 1", size: 1106, crc: 0xC69163D1, """
            ABxpZCxjaXR5LGFtb3VudCxub3RlCjEwMDAsVGVsIEF2aXYsMTQ1LjkyLAoxMDAxKFQACDM2MC40OCxwYWlkfAULMixIYWlmYSwxODIuODmRBTMosAADOTcwLjgwlAILNCxRdWl0by\
            w1NTMuMDKIAgw1LEFtc3RlcmRhbSwxMjJkBfkKNtgKAzY2Mi4zN5UFN8AIDTI2MC42MixzZW50IGJhY2t1EDjYBQg1ODguNzgsb3BlbnkCOSmAAQI5OTQuNSfdAjEpnANmEjky8AYN\
            MTEsTGlzYm9uLDIwMy43OeYdMTL8AgMxMzMuOTZsEgsxMyxPc2xvLDEyNi43NicFATTkBQM3OTEuMzEnXAAqvAMDOTU2LjQ3KxYDMTbEHAMxNjMuNjEsbQA3KSgDAzcyMy41NydZAT\
            govAUDODEwLjcwJ2UAOcAKAzI1Mi4wM2YWMjApHAEDODY2Ljcz4RwyJ+IDMTAqqgQyMinIAAM0OTguMjPhDDLcHwI4MzMuMifaATI01zE0ODUqWQA12AICODc4LjQnVgQyNin4AgE5\
            NS45vBT0PQM4MzIuMjcnjQI4xBoCOTU1LjYnNgcyOcsLNjA1dFAqbggzMPQxAzgzOC44NuoJMzEo3AEDNDI1LjA0fSMz/FkBNDIuMCeJBTPfHDM1MN0TM+8cNzQzKTEDMyeMAwM1OS\
            4wOSwrIQI2sEUCODQyLjUtaQA33BcCMzQ3LjEnWQMz+lo5N5BF2lozOSjkAgI3NjYuMiwyDDQwzSQ1eEQnVgY0Mc4MMTiQUippAjQqiwc5OTB0TwIKMTA0MynkBwIyMDAuMyewCAAC\
            NDQsVGVsIEF2aXYsNTUzLjMzLAoRAAA=
            """),
        Fixture(.lzo, "rows 999", size: 1106, crc: 0xC69163D1, """
            OmlkLGNpdHksYW1vdW50LG5vdGUKMTAwMCxUZWwgQXZpdiwxNDUuOTIsdQIxKFQACDM2MC40OCxwYWlkZwMyLEgGAmZhAAsCODIuODmRBTMosgA5NwILODCUAgo0LFF1aXRvLDU1My\
            4wtAoMNSxBbXN0ZXJkYW0sMTIyZAX5CjbaCjY2CgUzN5UFN8EIMkEQNgIQc2UELQIgYmFja20DONgFCDU4OC43OCxvcGVueQI5KYABAjk5NC41J90CMSmcA2QSXBzRBjEMOgpMaXNi\
            b24sMjAzLjc5J8UAMv4CMTNdBTZtEjELOk9zbAkkMQ8kLjc2JwUBNOcFNzkxBS8xJ1wAKr4DOTUKDDQ3KxYDMTbGHDE2Ahg2MSxtADcp7gA3Mg4HNTcnWQE4KCkDOAkDLghcJ2UAOe\
            kmNQRRWDJKAjIwKR4BODZZFjPhHDIn4gMxMCqqBDIyKcoANDkCWDIz4Qwy3R84RSIyJ9oBMjTXMTQ4NSpZADXZAjgGaC40J1YEMjYp+QI5RE68FPY9ODMILlAB7RE42QI5Am0uNiiJ\
            Ajn6RTA1dFAq5gQzMPoaODMOHTg27QYzKU0LNA0mLkBUdAL9WTREJieJBTPfHDM1MN0TM+8cNzQzKTEDMyeMAwE1OS4wLSECNtAlSQs1LWkAN9kGMwqELjEnWQMz+lo5N5BF8Qw5KO\
            UCN0k4MiwyDDQw5G14RCf4BVAU5HWQUivJADIroQwwdE95AjMpWQAyCtMuMyeyCDQ0LPwMRQMKEQAA
            """),
        Fixture(.lzo, "run", size: 70000, crc: 0x1229E204, """
            EmEgAAAAAAAAAOYAACAAAAAAAAAA5gAAIAAAAAAAAADmAAAgAAAAAAAAAOYAACAAAAAAAAAA5gAAIAAAAAAAAADmAAAgAAAAAAAAAOYAACAAAAAAAAAA5gAAIAAAAAAAAADmAAAgAA\
            AAAAAAAOYAACAAAAAAAAAA5gAAIAAAAAAAAADmAAAgAAAAAAAAAOYAACAAAAAAAAAA5gAAIAAAAAAAAADmAAAgAAAAAAAAAOYAACAAAAAAAAAA5gAAIAAAAAAAAADmAAAgAAAAAAAA\
            AOYAACAAAAAAAAAA5gAAIAAAAAAAAADmAAAgAAAAAAAAAOYAACAAAAAAAAAA5gAAIAAAAAAAAADmAAAgAAAAAAAAAOYAACAAAAAAAAAA5gAAIAAAAAAAAADmAAAgAAAAAAAAAOYAAC\
            AAAAAAAAAA5gAAIAAAAAAAAADmAAAgAAAAAAAAAOYAACAAAAAAAAAA5gAAIAAAAAAAAADmAAAgAAAAAAAAAOYAACAATwAAEQAA
            """),
        Fixture(.lzo, "noise", size: 300, crc: 0xA67E1653, """
            AAAbh3xNNgbP1VrevT7MO2IjQkZyIFfJspdHZqZc4UqdnZg6x4CzDbdO4ZGJuUYjUkiOakOZAv2uQYS/OrTy8hLpMCe76hWQgsk9NdBWuGOsC2gYcBN9JAcgjikUF8KJ3oU9H8bLsO\
            o84Xlj5Fmlw007toV3pn0tkbtyE6b9yvUNagQuWNIX5QVTS7yKujgG1YZnjfYYsUM/ST67hGNOskj5qbrT4JTXH3hec5kneUZnsI31f+qHAnwAWF3R7WxfPSP/5p/1vk1C5owbva5U\
            KUEQWjtN7rNWpih0YsdaRSfYfk7J/VtAi4oEO8RN4x4fF6a4QTRNMQbAx1C8I5seCnQtvmFhLokrtmzzvNsewwiPrrD6+mUvSNQIMdr7ZDfIMRW9QnD0e/6tyEYDZ365EQAA
            """),
        Fixture(.lzo, "far matches", size: 40121, crc: 0xFB8FFC94, """
            Tg2RhRrMd/KT9snlgeUMdjaKZZwnw94fqLjDcHuBHGg5LwHn2DIztBsOEqFZYGRq2AFqZ44kexheuh9pHQAgAAAAAAAAAOYAACAAAAAAAAAA5gAAIAAAAAAAAADmAAAgAAAAAAAAAO\
            YAACAAAAAAAAAA5gAAIAAAAAAAAADmAAAgAAAAAAAAAOYAACAAAAAAAAAA5gAAIAAAAAAAAADmAAAgAAAAAAAAAOYAACAAAAAAAAAA5gAAIAAAAAAAAADmAAAgAAAAAAAAAOYAACAA\
            AAAAAAAA5gAAIAAAAAAAAADmAAAgAAAAAAAAAOYAACAAAAAAAAAA5gAAIAAAAAAAAADmAAAgAAAAAAAAAOYAACAAAAAAIgEAPxgz9HERAAA=
            """),
        Fixture(.lzo, "Hadoop, one block", size: 1106, crc: 0xC69163D1, """
            AAAEUgAAAkA6aWQsY2l0eSxhbW91bnQsbm90ZQoxMDAwLFRlbCBBdml2LDE0NS45Mix1AjEoVAAIMzYwLjQ4LHBhaWRnAzIsSAYCZmEACwI4Mi44OZEFMyiyADk3Ags4MJQCCjQsUX\
            VpdG8sNTUzLjC0Cgw1LEFtc3RlcmRhbSwxMjJkBfkKNtoKNjYKBTM3lQU3wQgyQRA2AhBzZQQtAiBiYWNrbQM42AUINTg4Ljc4LG9wZW55AjkpgAECOTk0LjUn3QIxKZwDZBJcHNEG\
            MQw6Ckxpc2JvbiwyMDMuNzknxQAy/gIxM10FNm0SMQs6T3NsCSQxDyQuNzYnBQE05wU3OTEFLzEnXAAqvgM5NQoMNDcrFgMxNsYcMTYCGDYxLG0ANynuADcyDgc1NydZATgoKQM4CQ\
            MuCFwnZQA56SY1BFFYMkoCMjApHgE4NlkWM+EcMifiAzEwKqoEMjIpygA0OQJYMjPhDDLdHzhFIjIn2gEyNNcxNDg1KlkANdkCOAZoLjQnVgQyNin5AjlETrwU9j04MwguUAHtETjZ\
            AjkCbS42KIkCOfpFMDV0UCrmBDMw+ho4Mw4dODbtBjMpTQs0DSYuQFR0Av1ZNEQmJ4kFM98cMzUw3RMz7xw3NDMpMQMzJ4wDATU5LjAtIQI20CVJCzUtaQA32QYzCoQuMSdZAzP6Wj\
            k3kEXxDDko5QI3STgyLDIMNDDkbXhEJ/gFUBTkdZBSK8kAMiuhDDB0T3kCMylZADIK0y4zJ7IINDQs/AxFAwoRAAA=
            """),
        Fixture(.lzo, "Hadoop, two blocks", size: 1106, crc: 0xC69163D1, """
            AAACvAAAAb8AHGlkLGNpdHksYW1vdW50LG5vdGUKMTAwMCxUZWwgQXZpdiwxNDUuOTIsCjEwMDEoVAAIMzYwLjQ4LHBhaWR8BQsyLEhhaWZhLDE4Mi44OZEFMyiwAAM5NzAuODCUAg\
            s0LFF1aXRvLDU1My4wMogCDDUsQW1zdGVyZGFtLDEyMmQF+Qo22AoDNjYyLjM3lQU3wAgNMjYwLjYyLHNlbnQgYmFja3UQONgFCDU4OC43OCxvcGVueQI5KYABAjk5NC41J90CMSmc\
            A2YSOTLwBg0xMSxMaXNib24sMjAzLjc55h0xMvwCAzEzMy45NmwSCzEzLE9zbG8sMTI2Ljc2JwUBNOQFAzc5MS4zMSdcACq8AwM5NTYuNDcrFgMxNsQcAzE2My42MSxtADcpKAMDNz\
            IzLjU3J1kBOCi8BQM4MTAuNzAnZQA5wAoDMjUyLjAzZhYyMCkcAQM4NjYuNzPhHDIn4gMxMCqqBDIyKcgAAzQ5OC4yM+EMMtwfAjgzMy4yJ9oBMjTXMTQ4NSpZADXYAgI4NzguNCdW\
            BDI2KfgCATk1Ljm8FPQ9AAM4MzIuMjcscGFpZAoxMDI4LFF1aXQRAAAAAAGWAAABIQAqbyw5NTUuNjgscGFpZAoxMDI5LEhhaWZhLDYwNS44OSxzZW50IGJhY2sKMTAzMCxMaXNib2\
            4sODM4Ljg27AYABjMxLFRlbCBBdml2LDQyNS4wNCwKMTAzMsQJBzQyLjA3LG9wZW50AgozLE9zbG8sMzUwLjkznQQ03AQDNzQzLjQxJ6EANdgCAjg1OS4wLSECNrAIAjg0Mi41LWkA\
            N9gGAjM0Ny4xJ1oDMzjYAgI5NzYuNCg1Ajko5AIDNzY2LjIyK8ADDDQwLFF1aXRvLDUyMy41MOoTNDHQCQMxODEuMzEsyAAPMixBbXN0ZXJkYW0sOTkwLjYxchw0MylYAAMyMDAuMz\
            P0JwACNDQsVGVsIEF2aXYsNTUzLjMzLAoRAAA=
            """),
        Fixture(.lzo, "Hadoop, one size for two blocks", size: 1106, crc: 0xC69163D1, """
            AAAEUgAAAZo6aWQsY2l0eSxhbW91bnQsbm90ZQoxMDAwLFRlbCBBdml2LDE0NS45Mix1AjEoVAAIMzYwLjQ4LHBhaWRnAzIsSAYCZmEACwI4Mi44OZEFMyiyADk3Ags4MJQCCjQsUX\
            VpdG8sNTUzLjC0Cgw1LEFtc3RlcmRhbSwxMjJkBfkKNtoKNjYKBTM3lQU3wQgyQRA2AhBzZQQtAiBiYWNrbQM42AUINTg4Ljc4LG9wZW55AjkpgAECOTk0LjUn3QIxKZwDZBJcHNEG\
            MQw6Ckxpc2JvbiwyMDMuNzknxQAy/gIxM10FNm0SMQs6T3NsCSQxDyQuNzYnBQE05wU3OTEFLzEnXAAqvgM5NQoMNDcrFgMxNsYcMTYCGDYxLG0ANynuADcyDgc1NydZATgoKQM4CQ\
            MuCFwnZQA56SY1BFFYMkoCMjApHgE4NlkWM+EcMifiAzEwKqoEMjIpygA0OQJYMjPhDDLdHzhFIjIn2gEyNNcxNDg1KlkANdkCOAZoLjQnVgQyNin5AjlETrwU9j04MwguUAHtETiY\
            AhEAAAAAAQ06byw5NTUuNjgscGFpZAoxMDI5LEhhaWZhLDYwNS44OSxzZW50IGJhY2tMAw0zMCxMaXNib24sODM4Ljg27AYAATMxLFRlbCBBdml2LDQyNS4wNCx1AjLGCTQyBAQDNy\
            xvcGVudAIKMyxPc2xvLDM1MC45M50ENNwEAzc0My40MSehADXbAjg1OQwPLSECNrEIOEkLNS1pADfYBgIzNDcuMSdaAzM42wI5NzYAGSg1Ajko5gI3NgYGMjIrMQE0ADwJUXVpdG8s\
            NTIzLjUw9AZQFLAJATE4MS5QHyvIAA8yLEFtc3RlcmRhbSw5OTAuNjFyHDQzKVoAMjAIBVwgyhM0NCgPAjU1M2UDChEAAA==
            """),
        Fixture(.brotli, "empty", size: 0, crc: 0x00000000, "Pw=="),
        Fixture(.brotli, "page -q 0", size: 347, crc: 0xB1603CC8, """
            D60AAICqqqrq/26Xk4Sew92uARBqevEIgOUScfA4xFHNVMxVAVRF3VXFzMNuHnG4xCVucTgHQBwDYPE4XNUO94j/u+rfc291z6gub2O4K14sLCxsbKzqZUZ18OHDj8FgMI4zWVWDwW\
            AwGAzmUGdEKkqjcFhoJ9l7gh+aPLm4Xa0f7i7BcvCqkpaDB69p0wgkoaRFbZRkxx7VNfUxBc0uEug2DgxsETZxxEQBiWXtF7+LSgZkDZZ5u8Dd4MZGrCIxEi/W0xYFdPEKfGMjGB+5\
            thz8OXRWp4zcDNwvzoSSderwlUq20UxKGjdC53XOjYgg/fEJtbYIffQ+7h1tYDdgZhcpwx4TwnZovcsWDTiCG02DTtMSruIeR0ynUF7L1/wC5Xc+lOP8VL7LcX6eD+UD/j7f/99+gC\
            26BI4YE2l2kbSHe3Ijpux4Apehi5SdwYRmKWvjRiXrNppJydpy8Koa
            """),
        Fixture(.brotli, "page -q 1", size: 347, crc: 0xB1603CC8, """
            D60AAICqqqrq/26Xk4Sew92uARBqevEIgOUScfA4xFHNVdxVANRE3VXFzMNuHnG4xCVucTgHQBwDYPE4XNUO9wid3L/AJYwwEDwewzDMY8zYkkDrk4vbxfLh7hK8dMFUmuISguVNo5\
            CV0R6tM1pIApprXsfUWaHIYNvYC4hH2MQBE3fIomvxcqPSHYoFL7Kd4a6noVGLyIIss+W4RQWrqLA3SvBR6lo457DyNmWUppf17EwZXbfTqXQb3Wi0owFWwebcqICwlFl6hHUMIe6J\
            N7DrMa/Dxwx7TAjbvg2UPToghhvLvU3jHK7iHgdMp1Bey9f0AuV3OpTj9FS+y3F6ng7lA/4+3//ffkA8UgJiwcSvKW2Ae6YBUyYZgfIRzDI5TOjmunY0GF230Y1G1166YKoB
            """),
        Fixture(.brotli, "page -q 2", size: 347, crc: 0xB1603CC8, """
            H1oBAICqqqrq/26Xk4Sew92vARBmeokIgOUScbA4xFHdTMxUAFRFPVTFzMJuHnG4xCVucTgHQBwDYPE4XNUO94gBOBgLIjFJDHCnTTyXR+c3Z/X97QVY8U4XpRXvwBnuK4WsdFnhGp\
            RSSBzqK+5C9EYoMJhtGATEIvRhxMgeWcopZiaFwYPAsqrnHSpo+HiqlOCjbKx4dwqNNTGhVIN0qxOlXZXB5ao1SVu3UAPkTkrXFqELzoWJuIeHAZNQ4AQTRoTdsHWULLZADNeGBxPn\
            NVyGCUeMx5Bf89fyAvl32efD8pS/82F5Xvb5A/4+3//ffkAsUgRiwch2XVOMgzumEWMimYESNIETtRixXVenqRDr1XRjxTtdAA==
            """),
        Fixture(.brotli, "page -q 3", size: 347, crc: 0xB1603CC8, """
            H1oBAOB00vyMOqrZz5LQ1TwkgAHxCGS33n8v6a7/7W3P3IMwGBxCkyBJgEfYTXgI6QLI0CcXt8vVw90leOmCKbSXLkCwvKkVsjLao3VGC0lAc83rmDorFBlsE3sB8QibOGDiDll0JS\
            QBTaE7FAteZFvirqehVsvIgizlatyigjayIEutBB+l8tKFc2i9TRml7mVdnimjK4/WmUI30Y1GOxqgDTbnWrWRBVmUWXmEdQwh7ok3sOsxC0XOsMeEsO2bQNmjA2K4sdzbNC7gKu5x\
            wHQK0+v0Nb/A9DsfpuP8NH1Px/l5Pkwf8Pf5/v/2A+KREhALJrZCkW2Ae6YBUyYZgTK0kTM5TOgWunI0GF010Y1GV166YAo=
            """),
        Fixture(.brotli, "page -q 4", size: 347, crc: 0xB1603CC8, """
            H1oBAMT/utRX6M2O34HcffLrXQtISyzADdOB/4IntjxwqMIMBk3bXbK7oOmE3mzIg9rmsr4+ijREZ5lDwEzCCNss3V7VmdLLJVHhsNFGbeqRVwjLLrr2j4xBOTDFKkI8E7ISjnajUq\
            2s2o3yFoFTUkUNZlGDwas94NSai5bpGuiBno/8Ugs4BG9fNfGbv2pWI9/wu5//pw+e5VfkGrm+WCnu3H9EDZwibyLXqz1X29OU8x31sM1SEg==
            """),
        Fixture(.brotli, "page -q 5", size: 347, crc: 0xB1603CC8, """
            H1oBAMT/PPUv9C7nAcsn797aChd44QZPwFuzHbC3jeoGuzhIIH6YdDcoTShNc5s+Z5Y1wmPg5hEBlalrqUmDEl4u2BVOopBrRgL8IyMgg6dYhMA9KSPhalceFZtQTFy3AOyCJ6oge2\
            sweLUHO7XFxZFZJdwDWRUUSIZuJv0ssJ8Z9Y7vWP75ZdeiGpZrxPpgpbhzb1FD5NFErld7rnynKddLpIwJ
            """),
        Fixture(.brotli, "page -q 6", size: 347, crc: 0xB1603CC8, """
            H1oBAMT/PPUv9C7nAcsn797aChd44QZPwFuzHbC3jeoGuzhIIH6YdDcoTShNc5s+Z5Y1wmPg5hEBlalrqUmDEl4u2BVOopBrRgL8IyMgg6dYhMA9KSPhalceFZtQTFy3AOyCJ6oge2\
            sweLUHO7XFxZFZJdwDWRUUSIZuJv0ssJ8Z9Y7vWP75ZdeiGpZrxPpgpbhzb1FD5NFErld7rnynKddLpIwJ
            """),
        Fixture(.brotli, "page -q 7", size: 347, crc: 0xB1603CC8, """
            H1oBAMT/PPUv9C7nAcsn797aChd44QZPwFuzHbC3jeoGuzhIIH6YdDcoTShNc5s+Z5Y1wmPg5hEBlalrqUmDEl4u2BVOopBrRgL8IyMgg6dYhMA9KSPhalceFZtQTFy3AOyCJ6oge2\
            sweLUHO7XFxZFZJdwDWRUUSIZuJv0ssJ8Z9Y7vWP75ZdeiGpZrxPpgpbhzb1FD5NFErld7rnynKddLpIwJ
            """),
        Fixture(.brotli, "page -q 8", size: 347, crc: 0xB1603CC8, """
            H1oBAMT/PPUv9C7nAcsn797aChd44QZPwFuzHbC3jeoGuzhIIH6YdDcoTShNc5s+Z5Y1wmPg5hEBlalrqUmDEl4u2BVOopBrRgL8IyMgg6dYhMA9KSPhalceFZtQTFy3AOyCJ6oge2\
            sweLUHO7XFxZFZJdwDWRUUSIZuJv0ssJ8Z9Y7vWP75ZdeiGpZrxPpgpbhzb1FD5NFErld7rnynKddLpIwJ
            """),
        Fixture(.brotli, "page -q 9", size: 347, crc: 0xB1603CC8, """
            H1oBAMT/PPUv9C7nAesn7946RAu8cIMn4K3ZDtjbRnWDXdxdIvHDpLtBaUJpmm7zuLybTiN2BCuPCKhMXUtNGgzhZoJd4WQVcs1IgH9kBGTwFIsQuCdlJDjalUfFJhQT1y0Au+CJKs\
            jeavRu5cJObXGwZVYJ90BWBQWSoetRPfGd9KB2fMfyzy+7FlawXCPWBzPBnXsLayKPOnTcynXkO025XiJlTA==
            """),
        Fixture(.brotli, "page -q 10", size: 347, crc: 0xB1603CC8, """
            H1oBAIyUrOWZ2keQF1q8gDonvFhhcH5x6dpsuime3n6TWIJYcKHtA8MDMTLJKALnndfG+MblRJkh2Ik+Z0d3QvCyG2RgPV9Tgbje9Z8c+YvasdgsVNqmMrniGXeaKt5bTg==
            """),
        Fixture(.brotli, "page -q 11", size: 347, crc: 0xB1603CC8, """
            H1oBAIyUrOWZ2keQF1q8gDonvFhhcH5x6dpsuime3n6TWIJYcKHtA8MDMTLJKALnndfG+MblRJkh2Ik+Z0d3QvCyG2RgPV9Tgbje9Z8c+YvasdgsVNqmMrniGXeaKt5bTg==
            """),
        Fixture(.brotli, "rows", size: 1106, crc: 0xC69163D1, """
            H1EEAJwHdmPHjfePaGoyDMo0tjlvsHlJBQi3Ubck6VeKzSCIYCiTBww68IM87fmRCy1m/7u21w/T0C6kGyEetZr8YWKhbm00qEscqZq6ZmOjx2DQK/FS11FB5UmEAw0h5kVDZEZuWf\
            d9uEMnEFkt6pNNxOlCzyi86AIjUoLMuTqngDMd6bnKncGsPybc/LZdZcIRQWn16v6NMrwi4nzyrt+By40Lh6MsXg4nvLog8r9E0jYXsrza7+wj3q2KMC66GBh3YWE6KtHX5ViOeFJY\
            xV9F01tuIU5qJClvWTtJ17q08e1Mth5f9JjzlSbODhImBv6xDU5AqlllrY38Ypm0qijExUq0je0x2qAMcpERLaBP5GAzWz1IfCzJtdDqUK3w5Oui7FgPHIT0hg/+n4wSQ5pexmlNEh\
            15xnUv7gzYQLD0dwb4Anst61Ijts99rw1FPXj3gRjYwHgrDoZHnWoftGb2HdXLKiK++hP+ZRoi09ltrk9Fg2xXt3IKkUarWQbJMwZpSDfISPJ2u3vIhYYM
            """),
        Fixture(.brotli, "smallest window", size: 5205, crc: 0x68239C67, """
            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
            """),
        Fixture(.brotli, "largest window", size: 1106, crc: 0xC69163D1, """
            H1EEAMSUMczPqMU3l7ZXlHOEwgA/wf3PLaQpGiIhMUIcNZrdDRPJvx3tPxLUJR6N0EmuU5ftMvG1Ai10p4eVj2d5kpSBJuR7hfjBUXwt9y9fD4/+f/wXi8S6IDrbZClipJ1+9I3L8c\
            PH64PYOGYDdJS3s6P7ecjNv4+/PyST0MyvUo6+/fn78vv54ZuY+9vhWyi5ysKGTuLyUlToT+P8avw4TMhmzqBHtPohukWWu4HkTk2rn5VvhQL/msn5x5/HH9/Flei90DHZmNni5WmU\
            qz9ff4g10ZVFjKNeA20zmh9uFqKV5K1UOq3obbx1/FE7kZ2ajBzNmKIVt22TdChZ8665DqYKTZEOtxNtF+8edhA7cBYB78FySHjpvMdErmISElIzPQijJaG3ieUanvjR0OHNBwa62U\
            wUTVzLZDSdyHSvQJXmNhxMUfp6IzyhURvp6WE4tM1ArXWmckTqvOygIIPLLBdKBqphZuFIGDp0yWiYNKS1s9uGCS2Oy/5OV8EPRCH0tPmtEhmBLSxrY0w2jBlzZVcd6N+UkOxq0DBn\
            Is5Qh5QD
            """),
        Fixture(.brotli, "run", size: 300000, crc: 0xF44EF25F, "X9+ThF8iLB4LBDIXCQA="),
        Fixture(.brotli, "noise", size: 300, crc: 0xA67E1653, """
            j5WAh3xNNgbP1VrevT7MO2IjQkZyIFfJspdHZqZc4UqdnZg6x4CzDbdO4ZGJuUYjUkiOakOZAv2uQYS/OrTy8hLpMCe76hWQgsk9NdBWuGOsC2gYcBN9JAcgjikUF8KJ3oU9H8bLsO\
            o84Xlj5Fmlw007toV3pn0tkbtyE6b9yvUNagQuWNIX5QVTS7yKujgG1YZnjfYYsUM/ST67hGNOskj5qbrT4JTXH3hec5kneUZnsI31f+qHAnwAWF3R7WxfPSP/5p/1vk1C5owbva5U\
            KUEQWjtN7rNWpih0YsdaRSfYfk7J/VtAi4oEO8RN4x4fF6a4QTRNMQbAx1C8I5seCnQtvmFhLokrtmzzvNsewwiPrrD6+mUvSNQIMdr7ZDfIMRW9QnD0e/6tyEYDZ365Aw==
            """),
        Fixture(.brotli, "font mode", size: 2000, crc: 0x08817B35, """
            4vkAjPPAjgVmh75HgD5Pt/n3XPHvfQwNBpqQljfY3IJwY/us3RAUTNgY29vnCCLI7105295q35tU/QpTdwi7skpuheRKy5GEh2JWcdoqEtTpBhQSWVk5MRJuI1C9ioePxPmVHV03ai\
            rgEaL5l1Gv5YnIAt4eu4998nFjIg98B/9D7+aTz4/XNnD9n+4t8sJaeWBv4x9RbVcloF8fPfHG+YiBDTdQ2yRqGmCT3GmBytixLjf9f2Jm0OY6D1D+3+Up3IJQARaiv9d90+sB90Vu\
            Fk4alTwc3Uh9szi5STy9vq4xb4Kb3Qx00gb4i2Sm0NVaYtqxGvd9ot9f3KW3ZbAIcDPYyqXlWqBcfGuwVFJnkMxqcDcLTsmPOkFnr7PAfbm/L5jPZyeK6j6oprD0t7zOuFuwJ0p92e\
            YA04+JRctAPnAeWAOFhl1edNSWoi5H0GmonBsuYZYDu8Tatuz4dxa7jd85P7mwVWdtHf4fzkFUkd/oRLk+OOfpY2lWSv8iNZFBKCTZtPiCyAa2r9xQbfuJzYoMkv5T3y5kdBQSyWmE\
            W051Qi5LE6XwlcWVqcGzut/BaxLWx3e0Gvy4fnDWR0agS50c7BjL6SyqK+Vv0udPT/3Hg5a8a4Wy58Yyqrg3tmjfJkl0rm6lE9S5zT80Idr8je6YZ/ZH/0pET/LjT1isqFtiibbVbJ\
            tAUxiDgn4WiWxhHsRvN81iXAZbY6Nq9yG2U08CeQc9DVTpzY6gJ0F2jL0kqaVdt7TOzdniBg/VpvMLzpyBMm8xHe3qzTg3f8EXfopcA3VcctIALINEVQDpgXPylOxMPW590vI3+OQu\
            HNQfwf5QcgWD516gdHwO7v5Bkycdq5+ghDtHbicCBVG7AemXIdYtOye5Mr03ZqIFR7OrnmqHR/SXZCwKVU3QfVh2/QQA
            """),
        Fixture(.brotli, "many blocks and data to skip", size: 1106, crc: 0xC69163D1, """
            g8cAAMSyuXyN+vjJ4qGseyJhmAfPAa1FBnjAqT7bGjCSbzO8wKlVz+CRcKrWSpwOxWmLkQAH6uO9gtdcxWssd9dO+z/9oSFSNSCCjj0JhYLt1NAbQ3d12q+gxahUguC45rxIPg+Y/U\
            7fB2J0EuWriPb2+e7e29UNajbbaiDhlJjnMItwS0LJ/Gmc5kbDw0IZx1IoF3jVILku0tUaKMYuq1ctKjWZxF9VDE+f9eMOE6dca2RYqt69FJdSHZPP9QFtKScVGDa5KrmWnefDGhOF\
            7MQAeAwAQNyJ59cokXUXSFxEHTiWoO2HtgcUJW1BcfbsGligJ+Z3C9aZ4V5K36u4dd/8dhR8q0VwQLpwRW9bN1FSrVm7luziBOnYV9mlybFlPqAK6cGIBJ5mzkeeiVvWIBdMy0Vob7\
            zW9PEtInh6MK3vbaxM+siUchIP96oKLYiCrFSup6FRc5uU6TwGiAkAQCBn07/SCylcgaFuC/XFEMtBTPvDwSCIYCiG/GYUk/lRcBtSxx+B1hwVOjPw2mlpFHy+awwpFfWFxGAOFrmi\
            x9jVhTfSmoC23QKT6+DUf3YmKhDVShujUl6QnJY/mH7NvbndiUDunRGVFGAudoYmfM8AAw==
            """),
        Fixture(.brotli, "every transform of a word", size: 1141, crc: 0x2C2EDF81, """
            iwMAACCCwpDoplAAAAAiKIAJUBAkAAAAERSGhCgFCAAAgAgKQqIEJBAAAIAICkOC7BYaAACACIpDgtwhDAAAgAgKQuI8FDAAAAARFMBESZpIAAAAIigICdQZgAAAAIigGCTMCYMDAA\
            AQQQFMmHYXCAAAQAQFMGFOeRAAAAARFIREOmagAAAARFAYEmfFwQAAAIigGCTOecQBAAAQQUFIpBMbBwAAQASFIIH6BCwAAAARFIYEqoLAAAAARFAAE6hGhgUAACCCAphAI0AgAAAA\
            ERSGBNonYQAAAERQDBLo44UCAAAQQQFMoG4zCAAAgAgKQyIdBkAAAAAiKAyJNChgAQAAiKAoJNafBwAAAEAEhSCRIiQQAAAAERSFxMrcIQEAAIigKCTWmBENAABABIUhkWZdJAAAAB\
            EUh0TKoFEAAABEUAgS6kYABQAAIIICmFA5CkAAAAAiKAgJ9ugBAQAAIIKikGDLLVAAAAAiKAYJdQ0CAQAAEEEhSKjGFBIAAIAICkFC3ceAAAAARFAMEmr2BgIAACCCAphQdYIYAAAA\
            IiiACZXtiAQAACCCYpBQT1EEAAAAERSEBAuNhQMAABBBcUioKi4SAACACApgQtUlQwEAAIigKCTYQzgaAACACApgQrWjowEAAIigACZWIwACAACACIpDYt0bsAAAAERQHBIrxAEDAA\
            AggmKQWFsVHAAAABEUhUQr9sECAAAQQXFIrAETEgAAgAiKQqIlXAEAAACIoAAmVvUbBgAAgAgKYGIdGEIAAACIoDgk1joSBgAAQAQFIdHqQ2EAAABEUAwSK24LAQAAIIICmFivwVgA\
            AAAiKAyJtU7GAgAAEEFxSKylNiAAAIAICkNiXe5RAAAARFAAE2s8HwAAAEAEBTDBIilAAQAAiKAwJNhnAwoAAIAIikGChWqAAQAAiKAAJtiXDiwAAAARFMAEO3oCBQAAIILikGBVND\
            gAAAAiKAgJl2wGDAAAQAQFMMEW+qABAACIoDgkWJQRJAAAgAgKQsJVWcIBAAAQQVFIuJ5ZiAAAACIogAm2+gsJAABABMUhwcrWkAAAAERQGBKsdg4KAABABAUwwfrrgQAAAIigECTY\
            wSASAACACIpBgvUr4gAAAIigGCRY/iQUAACACApDgo1n4gAAAIigICTcJlAcAAAAERSDBBtCRQIAABBBcUiwg1ksAAAAERTABEuDiwIAACCCYpBgMcNYAAAAIiiACRZxGQcAAEAEBS\
            HhujKjAQAAiKAAJlgdbhgAAAARFIIEyyLHAgAAEEFhSLC+dCwAAAARFIWECw2PBQAAIIICmGC786EAAABEUBQSLmk/DgAAgAgKQuLFJUACAAAQQWFItFMIGAAAABEUgkT744ABAAAQ\
            QUFIvJwhSAAAACIoCImXxgQGAABABAUh8TK5gAEAAIigACbaBhwsAAAAERTARItUBAQAACCCopB4w5WQAAAARFAYEq3ZCgoAAEAERSHxsl4hAQAAiKAwJFrSGRAAAIAIikLihU4DAw\
            AAEEEBTLRRd1AAAAAiKAyJVuIHBgAAIIICmGhpBXEAAABEUBQSr5QhEAAAgAgKQ6J1RIIBAACIoAAm2iVPGAAAABEUg0SbE0UCAAAQQWFItOxUIAAAABEUhMSLCosGAAAgggKYaAd2\
            wQAAAERQABOtjjASAACACIpC4jVdHg==
            """),
        Fixture(.brotli, "every context mode", size: 800, crc: 0xF1BC6B51, """
            izEAAJianMw2hlh4D1hjQg9Tjh3CsyItArtXo1WJLGh1a1Z7ve4qAlEXIAXwGKEvKYr/9sqcgvrtvAsbTaTTOrkGPXoecRgDAKCpyY2iZVSjB/6TvNWQZYqZVALQh2vVD9qfUvNe9z\
            1jousSD6hwAVIA/2fqiY0X+KX1O3wJ/guny6S8xGoN5Je27ogxAACcmpwsG3dB7N1Tvq1emrarvIk4PVjfdqYVF41utB5fxpy+05iZFiAF8E70p0J0fILot2EbWv8yteGtosG2aHX7\
            xQIYAwDgqclVTjP3LEuwwHjtP0kX+Ndm0BDWCHs6TWQmQpNj9FnoZvC7NwFSAE+mWSs97uddNt+ZLOEPdUpxnb7qs+kUbtmNMQAAmJqc/lkHwEW0PAzKQaWOXwL/UK3y752qYSrq2P\
            S84oWJfoTYChUgBfDUWHsIh4uf3xjYrYC/Ev2AOD51qUe7o90kGAMAoKnJ7e5p23ruUtzymT3/CBk7YNXkv8jtugmW4V7XXFKv6B0k2U8BUgDv7bwISJXf9fRTQtr4++hJkmTfd205\
            cv3/gTEAAJyaHInZg3KTrEx5FZoqjVX2+UPt7MiLrvNPA160+i3Isn7bZusXIAXwqi0w9FwmirENNDXI/TSgdkFbH8RuSWItPRgDAOCpyTVobwMY7E8i5XjEjEG0ZoLXiyCGJ9o/HZ\
            dD/1fxQmlBmh06AVIAD8RenK0Ixawypu0V04ss9SS0Q8OlrhtF9D4=
            """),
    ]
}
