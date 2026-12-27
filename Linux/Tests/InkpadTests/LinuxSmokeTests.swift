import XCTest
@testable import Inkpad

/// MAC-91: the shared logic works on Linux, and the Linux-only pieces do what the Mac's do.
final class LinuxSmokeTests: XCTestCase {
    func testDecodesAndDetectsLikeTheMac() throws {
        let loaded = TextFile.decode(Data([0xEF, 0xBB, 0xBF]) + Data("a\r\nb".utf8))
        XCTAssertEqual(loaded.encoding, .utf8BOM)
        XCTAssertEqual(loaded.lineEnding, .crlf)
        XCTAssertEqual(String(decoding: loaded.utf8, as: UTF8.self), "a\r\nb")
        let ansi = TextFile.decode(Data([0x63, 0x61, 0x66, 0xE9]))  // "café" in Windows-1252
        XCTAssertEqual(String(decoding: ansi.utf8, as: UTF8.self), "café")
    }

    func testFindsUpstreamDataNextToTheBinary() throws {
        XCTAssertNotNil(LanguageCatalog.shared.language(named: "python"))
        XCTAssertEqual(LanguageCatalog.shared.language(for: URL(fileURLWithPath: "/tmp/a.py")).name, "python")
        let shebang = Data("#!/bin/bash\necho hi\n".utf8)
        XCTAssertEqual(LanguageCatalog.shared.language(for: URL(fileURLWithPath: "/tmp/script"), content: shebang).name, "bash")
        XCTAssertNotNil(StyleTheme.default.global("Default Style"))
    }

    /// Regression: a relative XDG_CONFIG_HOME put the settings into the folder the app was started in.
    func testTheConfigFolderIsAbsolute() {
        XCTAssertEqual(AppEnvironment.configFolder(["XDG_CONFIG_HOME": "/srv/config"]).path, "/srv/config")
        let usual = FileManager.default.homeDirectoryForCurrentUser.appendingPathComponent(".config").path
        for environment in [[:], ["XDG_CONFIG_HOME": ""], ["XDG_CONFIG_HOME": "config"], ["XDG_CONFIG_HOME": "../x"]] {
            XCTAssertEqual(AppEnvironment.configFolder(environment).path, usual, "\(environment)")
        }
    }

    func testMacFontsMapToMonospace() {
        XCTAssertEqual(LinuxFonts.family(for: "Menlo"), "Monospace")
        XCTAssertEqual(LinuxFonts.family(for: "Courier New"), "Monospace")
        XCTAssertEqual(LinuxFonts.family(for: "DejaVu Sans Mono"), "DejaVu Sans Mono")
        XCTAssertEqual(EditorStyler.macFontSize(10), 10)  // GTK lays out at 96 dpi like Windows
    }

    func testBookmarkBallIsRoundAndOpaqueInTheMiddle() {
        let size = 28
        let pixels = EditorStyler.bookmarkImage(points: 14, scale: 2)
        XCTAssertEqual(pixels.count, size * size * 4)
        func alpha(_ x: Int, _ y: Int) -> UInt8 { pixels[(y * size + x) * 4 + 3] }
        XCTAssertEqual(alpha(14, 14), 255)
        XCTAssertEqual(alpha(0, 0), 0)   // corners stay clear
        XCTAssertEqual(alpha(27, 27), 0)
        // Light upper left, darker lower right.
        let upperLeft = pixels[(9 * size + 9) * 4 + 2], lowerRight = pixels[(19 * size + 19) * 4 + 2]
        XCTAssertGreaterThan(upperLeft, lowerRight)
    }

    func testFoldMarksPointTheRightWay() {
        let points = 12, size = 24
        func alpha(_ p: [UInt8], _ x: Int, _ y: Int) -> UInt8 { p[(y * size + x) * 4 + 3] }
        let open = EditorStyler.foldMarkImage(.open, points: points, scale: 2, colour: 0x0000FF)
        XCTAssertEqual(alpha(open, 12, 9), 255)   // wide at the top
        XCTAssertEqual(alpha(open, 5, 15), 0)     // narrow at the bottom
        XCTAssertEqual(open[(9 * size + 12) * 4], 255)  // BGR 0x0000FF is red
        let closed = EditorStyler.foldMarkImage(.closed, points: points, scale: 2, colour: 0)
        XCTAssertEqual(alpha(closed, 9, 12), 255) // wide on the left
        XCTAssertEqual(alpha(closed, 15, 5), 0)
        let end = EditorStyler.foldMarkImage(.end, points: points, scale: 2, colour: 0)
        XCTAssertEqual(alpha(end, 7, 11), 255)    // the upright
        XCTAssertEqual(alpha(end, 16, 15), 255)   // the foot
        XCTAssertEqual(alpha(end, 16, 9), 0)
    }
}
