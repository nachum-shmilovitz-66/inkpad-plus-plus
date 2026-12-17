import XCTest
@testable import Inkpad

/// Scintilla on UIKit (MAC-100): the engine answers messages, holds UTF-8 byte-exact and lexes.
final class EngineTests: XCTestCase {
    func testTextRoundTripsByteExact() {
        let view = ScintillaView(frame: CGRect(x: 0, y: 0, width: 320, height: 480))
        let bytes = Data("שלום, world\r\n\u{0}é\n".utf8)
        view.setUTF8Bytes(bytes)
        XCTAssertEqual(view.utf8Bytes(), bytes)
        XCTAssertEqual(view.send(SCI_GETLENGTH), bytes.count)
    }
}

/// Scrolling (MAC-100): Scintilla scrolls itself by whole lines; the scroll view only supplies the
/// gesture, and the canvas follows it.
final class EngineScrollTests: XCTestCase {
    private func makeView(lines: Int) -> ScintillaView {
        let view = ScintillaView(frame: CGRect(x: 0, y: 0, width: 320, height: 480))
        let text = (1...lines).map { "line \($0)" }.joined(separator: "\n")
        view.setUTF8Bytes(Data(text.utf8))
        view.layoutIfNeeded()
        return view
    }

    func testContentSizeCoversEveryLine() {
        let view = makeView(lines: 500)
        let lineHeight = CGFloat(view.send(SCI_TEXTHEIGHT, 0))
        XCTAssertGreaterThanOrEqual(view.scrollView.contentSize.height, lineHeight * 500)
    }

    func testScrollingTheScrollViewMovesTheTopLine() {
        let view = makeView(lines: 500)
        let lineHeight = CGFloat(view.send(SCI_TEXTHEIGHT, 0))
        view.scrollView.contentOffset = CGPoint(x: 0, y: lineHeight * 100 + 3)
        XCTAssertEqual(view.send(SCI_GETFIRSTVISIBLELINE), 100)
        XCTAssertEqual(view.contentView.frame.minY, lineHeight * 100, accuracy: 0.5, "the canvas sits at the top line")
    }

    func testGoingToALineScrollsTheScrollView() {
        let view = makeView(lines: 500)
        let lineHeight = CGFloat(view.send(SCI_TEXTHEIGHT, 0))
        view.send(SCI_SETFIRSTVISIBLELINE, 250)
        XCTAssertEqual(view.scrollView.contentOffset.y, lineHeight * 250, accuracy: 0.5)
    }

    func testLexingThroughLexilla() {
        let view = ScintillaView(frame: CGRect(x: 0, y: 0, width: 320, height: 480))
        let lexer = CreateLexer("cpp")
        view.send(SCI_SETILEXER, 0, Int(bitPattern: lexer))
        view.send(SCI_SETKEYWORDS, 0, string: "int return")
        view.setUTF8Bytes(Data("int x; // c".utf8))
        view.send(SCI_COLOURISE, 0, -1)
        XCTAssertEqual(view.send(SCI_GETSTYLEAT, 0), Int(SCE_C_WORD))
        XCTAssertEqual(view.send(SCI_GETSTYLEAT, 8), Int(SCE_C_COMMENTLINE))
    }
}
