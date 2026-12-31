import XCTest
@testable import Inkpad

/// Files written by other programs, in every compression, encoding and type: TestData/parquet.
final class ParquetSamplesTests: XCTestCase {
    /// On Linux the tests are links in a folder deeper down.
    private static let folder: URL? = {
        var folder = URL(fileURLWithPath: #filePath)
        while folder.path != "/" {
            folder.deleteLastPathComponent()
            let samples = folder.appendingPathComponent("TestData/parquet")
            if FileManager.default.fileExists(atPath: samples.path) { return samples }
        }
        return nil
    }()

    private func table(_ text: String) -> Substring { text.range(of: "\nColumn  Type").map { text[$0.lowerBound...] } ?? "" }

    func testEverySampleShowsItsValues() throws {
        let folder = try XCTUnwrap(Self.folder)
        let files = try FileManager.default.contentsOfDirectory(at: folder, includingPropertiesForKeys: nil)
            .filter { $0.pathExtension == "parquet" && $0.lastPathComponent != "encrypted.parquet" }
        XCTAssertGreaterThan(files.count, 45)
        let common = try String(contentsOf: folder.appendingPathComponent("compression-none.txt"), encoding: .utf8)
        for file in files {
            let shown = String(decoding: try XCTUnwrap(try ParquetTable.text(of: file)), as: UTF8.self)
            if let expected = try? String(contentsOf: file.deletingPathExtension().appendingPathExtension("txt"), encoding: .utf8) {
                XCTAssertTrue(shown == expected, file.lastPathComponent)
            } else {
                XCTAssertTrue(table(shown) == table(common), file.lastPathComponent)
            }
        }
    }

    func testWhatCannotBeShownIsNamed() throws {
        let folder = try XCTUnwrap(Self.folder)
        func text(_ name: String) throws -> String { String(decoding: try ParquetTable.text(of: folder.appendingPathComponent(name)) ?? Data(), as: UTF8.self) }
        XCTAssertThrowsError(try text("encrypted.parquet")) { XCTAssertEqual($0 as? ParquetError, .encrypted) }
        XCTAssertTrue(try text("encrypted-columns-only.parquet").contains("(can't be shown: encrypted)"))
        XCTAssertTrue(try text("data-in-another-file.parquet").contains("(can't be shown: a column kept in another file isn't supported)"))
    }

    /// Damaged copies of real files: shown or refused, never a crash.
    func testDamagedSamplesNeverCrash() throws {
        let folder = try XCTUnwrap(Self.folder)
        var random = UInt64(20_270_101), limits = ParquetLimits()
        func next(_ limit: Int) -> Int {
            random ^= random << 13; random ^= random >> 7; random ^= random << 17
            return Int(random % UInt64(limit))
        }
        limits.seconds = 2
        for file in try FileManager.default.contentsOfDirectory(at: folder, includingPropertiesForKeys: nil) where file.pathExtension == "parquet" {
            let original = [UInt8](try Data(contentsOf: file))
            for _ in 0..<(original.count > 9_000 ? 8 : 60) {
                var bytes = original
                for _ in 0...next(4) { bytes[next(bytes.count)] = UInt8(next(256)) }
                _ = try? ParquetTable.text(of: ParquetSource(bytes: bytes), name: "t", limits: limits)
            }
        }
    }
}
