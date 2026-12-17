import XCTest
@testable import Inkpad

/// The libxml2-backed XMLDocument subset iOS uses for upstream's data files (MAC-100).
final class XMLShimTests: XCTestCase {
    private let sample = """
    <?xml version="1.0" encoding="UTF-8" ?>
    <NotepadPlus>
        <!-- a comment -->
        <LexerStyles>
            <LexerType name="c" desc="C" ext="">
                <WordsStyle name="DEFAULT" styleID="11" fgColor="000000" />
                <WordsStyle name="INSTRUCTION WORD" styleID="5" fgColor="0000FF">if else &amp; &lt;x&gt;</WordsStyle>
            </LexerType>
            <LexerType name="python" desc="Python" ext="" />
        </LexerStyles>
    </NotepadPlus>
    """

    func testParsesElementsAttributesAndText() throws {
        let doc = try XMLDocument(data: Data(sample.utf8))
        XCTAssertEqual(doc.rootElement()?.name, "NotepadPlus")
        let lexers = try XCTUnwrap(doc.nodes(forXPath: "/NotepadPlus/LexerStyles/LexerType") as? [XMLElement])
        XCTAssertEqual(lexers.map { $0.attribute(forName: "name")?.stringValue }, ["c", "python"])
        let styles = lexers[0].elements(forName: "WordsStyle")
        XCTAssertEqual(styles.count, 2)
        XCTAssertEqual(styles[1].attribute(forName: "fgColor")?.stringValue, "0000FF")
        XCTAssertEqual(styles[1].stringValue, "if else & <x>")
        XCTAssertNil(styles[0].attribute(forName: "bgColor"))
    }

    func testRelativePathsAndUnsupportedXPath() throws {
        let doc = try XMLDocument(data: Data(sample.utf8))
        let root = try XCTUnwrap(doc.rootElement())
        XCTAssertEqual(try root.nodes(forXPath: "LexerStyles/LexerType").count, 2)
        XCTAssertEqual(try doc.nodes(forXPath: "/Other/LexerStyles").count, 0)
        XCTAssertEqual(try doc.nodes(forXPath: "//LexerType").count, 2)
        XCTAssertEqual(try doc.nodes(forXPath: "//LexerType/WordsStyle").count, 2)
        XCTAssertThrowsError(try doc.nodes(forXPath: "/NotepadPlus//LexerType"))
        XCTAssertThrowsError(try doc.nodes(forXPath: "/NotepadPlus/LexerStyles/LexerType[@name='c']"))
    }

    func testEditAndWriteRoundTrip() throws {
        let doc = try XMLDocument(data: Data(sample.utf8), options: [.nodePreserveWhitespace])
        let lexer = try XCTUnwrap((try doc.nodes(forXPath: "/NotepadPlus/LexerStyles/LexerType")).first as? XMLElement)
        lexer.addAttribute(XMLNode.attribute(withName: "ext", stringValue: "h \"q\"") as! XMLNode)
        lexer.addAttribute(XMLNode.attribute(withName: "extra", stringValue: "1") as! XMLNode)
        let words = lexer.elements(forName: "WordsStyle")[1]
        words.stringValue = "a < b"
        let written = doc.xmlData(options: [.nodePreserveWhitespace, .nodeCompactEmptyElement])
        let text = String(decoding: written, as: UTF8.self)
        XCTAssertTrue(text.contains(#"<LexerType name="c" desc="C" ext="h &quot;q&quot;" extra="1">"#), text)
        XCTAssertTrue(text.contains("a &lt; b</WordsStyle>"))
        XCTAssertTrue(text.contains("<!-- a comment -->"))
        XCTAssertTrue(text.contains(#"<WordsStyle name="DEFAULT" styleID="11" fgColor="000000" />"#))

        let again = try XMLDocument(data: written)
        let reread = try XCTUnwrap((try again.nodes(forXPath: "/NotepadPlus/LexerStyles/LexerType")).first as? XMLElement)
        XCTAssertEqual(reread.attribute(forName: "ext")?.stringValue, "h \"q\"")
        XCTAssertEqual(reread.elements(forName: "WordsStyle")[1].stringValue, "a < b")
    }

    func testAttributeNewlinesSurviveARoundTrip() throws {
        let element = XMLElement(name: "Keywords")
        element.addAttribute(XMLNode.attribute(withName: "v", stringValue: "a\r\nb\tc") as! XMLNode)
        let doc = XMLDocument(rootElement: element)
        let again = try XMLDocument(data: doc.xmlData())
        XCTAssertEqual(again.rootElement()?.attribute(forName: "v")?.stringValue, "a\r\nb\tc")
    }

    func testMalformedXMLThrows() {
        XCTAssertThrowsError(try XMLDocument(data: Data("<a><b></a>".utf8)))
    }

    func testSafeXMLStillRefusesEntities() {
        let bomb = "<?xml version=\"1.0\"?><!DOCTYPE x [<!ENTITY a \"aaaa\">]><x>&a;</x>"
        XCTAssertThrowsError(try SafeXML.document(data: Data(bomb.utf8))) { error in
            XCTAssertEqual(error as? SafeXML.Failure, .declaresEntities)
        }
    }

    func testUpstreamDataFilesLoad() throws {
        // The bundled copies, read the way the app reads them.
        XCTAssertGreaterThan(LanguageCatalog.shared.languages.count, 80)
        XCTAssertEqual(LanguageCatalog.shared.language(for: URL(fileURLWithPath: "/x/a.py"), content: Data()).name, "python")
        XCTAssertFalse(ThemeManager.shared.current.lexerStyles.isEmpty)
    }
}
