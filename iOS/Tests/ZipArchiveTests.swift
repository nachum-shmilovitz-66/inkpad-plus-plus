import Compression
import XCTest
@testable import Inkpad

/// The shared zip writer on Apple's Compression (MAC-100): entries deflate to data that inflates
/// back exactly, incompressible data is stored, and names keep their folders.
final class ZipArchiveTests: XCTestCase {
    private struct Local { var name: String; var method: Int; var crc: UInt32; var body: Data; var size: Int }

    private func locals(_ zip: Data) -> [Local] {
        let b = [UInt8](zip)
        func u16(_ i: Int) -> Int { Int(b[i]) | Int(b[i + 1]) << 8 }
        func u32(_ i: Int) -> UInt32 { UInt32(b[i]) | UInt32(b[i + 1]) << 8 | UInt32(b[i + 2]) << 16 | UInt32(b[i + 3]) << 24 }
        var out: [Local] = []
        var i = 0
        while i + 30 <= b.count, u32(i) == 0x0403_4B50 {
            let compressed = Int(u32(i + 18)), size = Int(u32(i + 22)), nameLength = u16(i + 26), extra = u16(i + 28)
            let name = String(decoding: b[(i + 30)..<(i + 30 + nameLength)], as: UTF8.self)
            let start = i + 30 + nameLength + extra
            out.append(Local(name: name, method: u16(i + 8), crc: u32(i + 14), body: Data(b[start..<(start + compressed)]), size: size))
            i = start + compressed
        }
        return out
    }

    private func inflate(_ body: Data, size: Int) -> Data {
        var out = Data(count: size)
        let n = out.withUnsafeMutableBytes { target in
            body.withUnsafeBytes { source in
                compression_decode_buffer(target.bindMemory(to: UInt8.self).baseAddress!, size,
                                          source.bindMemory(to: UInt8.self).baseAddress!, body.count, nil, COMPRESSION_ZLIB)
            }
        }
        return out.prefix(n)
    }

    /// The format counts Gregorian years 1980 to 2107 (#17): any other date must not stop the app.
    func testDatesOutsideTheFormatAreClamped() throws {
        func year(_ y: Int) throws -> Int {
            let date = try XCTUnwrap(Calendar(identifier: .gregorian).date(from: DateComponents(year: y, month: 6, day: 15, hour: 12)))
            let packed = ZipArchive.dosDateTime(date).date
            XCTAssertEqual(packed & 0x1F, 15)
            XCTAssertEqual((packed >> 5) & 0xF, 6)
            return Int(packed >> 9) + 1980
        }
        XCTAssertEqual(try year(2026), 2026)
        XCTAssertEqual(try year(1970), 1980)
        XCTAssertEqual(try year(2569), 2107, "the Buddhist calendar's 2026")
        XCTAssertEqual(try year(5787), 2107, "the Hebrew calendar's")
    }

    func testDeflatedEntriesInflateBackAndIncompressibleOnesAreStored() throws {
        let text = Data(String(repeating: "Inkpad++ feedback line\n", count: 400).utf8)
        let random = Data((0..<512).map { _ in UInt8.random(in: 0...255) })
        let zip = try ZipArchive.archive([.init(name: "logs/a.log", data: text), .init(name: "r.bin", data: random),
                                          .init(name: "empty.txt", data: Data())])
        let entries = locals(zip)
        XCTAssertEqual(entries.map(\.name), ["logs/a.log", "r.bin", "empty.txt"])
        XCTAssertEqual(entries[0].method, 8)
        XCTAssertLessThan(entries[0].body.count, text.count / 10)
        XCTAssertEqual(inflate(entries[0].body, size: entries[0].size), text)
        XCTAssertEqual(entries[0].crc, ZipArchive.crc32(text))
        XCTAssertEqual(entries[1].method, 0, "random bytes are stored")
        XCTAssertEqual(entries[1].body, random)
        XCTAssertEqual(entries[2].size, 0)
    }

    func testWriteTakesEveryFileByItsRelativePath() throws {
        let folder = FileManager.default.temporaryDirectory.appendingPathComponent("zip-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: folder.appendingPathComponent("sub"), withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: folder) }
        try Data("a".utf8).write(to: folder.appendingPathComponent("b.txt"))
        try Data("c".utf8).write(to: folder.appendingPathComponent("sub/c.txt"))
        let zip = folder.deletingLastPathComponent().appendingPathComponent("out-\(UUID().uuidString).zip")
        defer { try? FileManager.default.removeItem(at: zip) }
        try ZipArchive.write(folder: folder, to: zip)
        XCTAssertEqual(locals(try Data(contentsOf: zip)).map(\.name), ["b.txt", "sub/c.txt"])
    }
}
