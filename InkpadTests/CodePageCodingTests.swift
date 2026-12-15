import XCTest
@testable import Inkpad

/// MAC-91: legacy code pages convert the same on the Mac (Core Foundation) and on Linux (iconv).
/// This file is also compiled into the Linux tests (Linux/Tests/InkpadTests links to it).
final class CodePageCodingTests: XCTestCase {
    func testHebrewRoundTrip() throws {
        let shalom = Data([0xF9, 0xEC, 0xE5, 0xED])  // "שלום" in Windows-1255
        XCTAssertEqual(CodePageCoding.decode(shalom, codePage: 1255), "שלום")
        XCTAssertEqual(CodePageCoding.encode("שלום", codePage: 1255), shalom)
    }

    func testCyrillicAndDoubleByteCodePages() {
        XCTAssertEqual(CodePageCoding.decode(Data([0xCF, 0xF0, 0xE8]), codePage: 1251), "При")
        XCTAssertEqual(CodePageCoding.decode(Data([0xF0, 0xD2, 0xC9]), codePage: 20866), "При")  // KOI8-R
        XCTAssertEqual(CodePageCoding.decode(Data([0x93, 0xFA, 0x96, 0x7B]), codePage: 932), "日本")  // Shift-JIS
    }

    func testUnrepresentableTextIsRefused() {
        XCTAssertNil(CodePageCoding.encode("日本", codePage: 1255))
        XCTAssertThrowsError(try TextFile.encode(Data("日本".utf8), as: .codePage(1255)))
    }

    func testDetectedCodePageDecodesThroughTextFile() throws {
        let decoded = try XCTUnwrap(TextFile.decodeCodePage(Data([0xF9, 0xEC, 0xE5, 0xED]), 1255))
        XCTAssertEqual(String(decoding: decoded.utf8, as: UTF8.self), "שלום")
        XCTAssertEqual(decoded.encoding, .codePage(1255))
    }

    func testEveryListedCodePageIsAvailable() {
        // The Character sets menu offers these; each must convert on this system, except the
        // known gaps: neither glibc nor Core Foundation converts OEM 720 (DOS Arabic), and
        // Core Foundation has no OEM 858 (850 with the euro sign).
        #if os(Linux)
        let knownMissing = [720]
        #else
        let knownMissing = [720, 858]
        #endif
        let missing = codePageTable.map(\.codePage).filter { !CodePageCoding.isAvailable($0) }
        XCTAssertEqual(missing, knownMissing, "code pages this system cannot convert")
    }
}
