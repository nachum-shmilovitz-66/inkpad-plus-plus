import XCTest
@testable import Inkpad

/// MAC-60: theme and other XML from anywhere is read without DTDs, entities or unbounded size.
final class SafeXMLTests: XCTestCase {
    private var root: URL!

    override func setUpWithError() throws {
        root = FileManager.default.temporaryDirectory.appendingPathComponent("safexml-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
    }

    override func tearDownWithError() throws { try? FileManager.default.removeItem(at: root) }

    private let theme = """
        <?xml version="1.0" encoding="UTF-8"?>
        <NotepadPlus><GlobalStyles><WidgetStyle name="Default Style" styleID="32" fgColor="000000" bgColor="FFFFFF" fontName="Courier" fontStyle="0" fontSize="10" /></GlobalStyles></NotepadPlus>
        """

    func testAnOrdinaryThemeLoads() throws {
        let doc = try SafeXML.document(data: Data(theme.utf8))
        XCTAssertEqual(try doc.nodes(forXPath: "//WidgetStyle").count, 1)
    }

    /// Regression: an external entity pulled /etc/hosts into the theme, which saving then kept.
    func testExternalEntitiesAreRefused() {
        let xxe = """
            <?xml version="1.0"?>
            <!DOCTYPE x [<!ENTITY e SYSTEM "file:///etc/hosts">]>
            <NotepadPlus><GlobalStyles><WidgetStyle name="&e;" /></GlobalStyles></NotepadPlus>
            """
        XCTAssertThrowsError(try SafeXML.document(data: Data(xxe.utf8))) {
            XCTAssertEqual($0 as? SafeXML.Failure, .declaresEntities)
        }
        XCTAssertThrowsError(try StyleDocument(data: Data(xxe.utf8)), "the Style Configurator never sees it")
    }

    /// Regression: 1 KB of nested entities expanded to 600 MB and hung every launch.
    func testEntityBombsAreRefusedAtOnce() {
        var bomb = "<?xml version=\"1.0\"?>\n<!DOCTYPE lolz [\n<!ENTITY lol \"lol\">\n"
        for level in 1...9 {
            bomb += "<!ENTITY lol\(level) \"" + String(repeating: "&lol\(level == 1 ? "" : String(level - 1));", count: 10) + "\">\n"
        }
        bomb += "]>\n<NotepadPlus>&lol9;</NotepadPlus>"
        let start = Date()
        XCTAssertThrowsError(try SafeXML.document(data: Data(bomb.utf8)))
        XCTAssertLessThan(Date().timeIntervalSince(start), 1)
    }

    func testDeclarationsAreFoundInAnyCaseAndInUTF16() {
        for text in ["<!doctype x><a/>", "<a/><!Entity x \"y\">"] {
            XCTAssertThrowsError(try SafeXML.document(data: Data(text.utf8)), text)
        }
        let utf16 = "<?xml version=\"1.0\" encoding=\"UTF-16\"?><!DOCTYPE x [<!ENTITY e SYSTEM \"file:///etc/hosts\">]><a>&e;</a>"
        XCTAssertThrowsError(try SafeXML.document(data: utf16.data(using: .utf16LittleEndian)!))
    }

    /// Regression: the same declarations in UTF-7 or EBCDIC aren't ASCII, so they passed, and libxml2
    /// converted the file: a theme of 530 bytes became 1 GB.
    func testOtherEncodingsAreRefused() {
        func assertRefused(_ data: Data, _ what: String, line: UInt = #line) {
            XCTAssertThrowsError(try SafeXML.document(data: data), what, line: line) {
                XCTAssertEqual($0 as? SafeXML.Failure, .unsupportedEncoding, what, line: line)
            }
        }
        let hidden = "+ADwAIQ-DOCTYPE x +AFsAPAAh-ENTITY e +ACI-lol+ACIAPgBdAD4APA-a+AD4AJg-e+ADsAPA-/a+AD4-"
        for encoding in ["UTF-7", "utf-7", "IBM037", "EBCDIC-CP-US", "UTF-32", "ISO-2022-JP", "SHIFT_JIS", "UTF-8//IGNORE"] {
            assertRefused(Data("<?xml version=\"1.0\" encoding=\"\(encoding)\"?>\(hidden)".utf8), encoding)
            assertRefused(Data("<?xml version='1.0'\n\tencoding = '\(encoding)' standalone='yes' ?><a/>".utf8), encoding)
            assertRefused(Data([0xEF, 0xBB, 0xBF]) + Data("<?xml version=\"1.0\" encoding=\"\(encoding)\"?><a/>".utf8), encoding)
            assertRefused("<?xml version=\"1.0\" encoding=\"\(encoding)\"?><a/>".data(using: .utf16LittleEndian)!, encoding)
        }
        // Declarations that could be read in two ways.
        assertRefused(Data("<?xml version=\"encoding='UTF-8'\" encoding=\"UTF-7\"?><a/>".utf8), "two encodings")
        assertRefused(Data("<?xml version=\"1.0\" standalone=\"yes\" encoding=\"UTF-7\"?><a/>".utf8), "another order")
        assertRefused(Data(("<?xml version=\"1.0\"" + String(repeating: " ", count: 2000) + "encoding=\"UTF-7\"?><a/>").utf8), "far away")
        // Starts that aren't ASCII's or UTF-16's.
        assertRefused(Data([0x4C, 0x6F, 0xA7, 0x94, 0x93, 0x40]), "<?xml in EBCDIC")
        assertRefused(Data("+ADw-a/+AD4-".utf8), "UTF-7")
        assertRefused(Data([0x3C, 0, 0, 0, 0x61, 0, 0, 0]), "UTF-32, little endian")
        assertRefused(Data([0, 0, 0, 0x3C, 0, 0, 0, 0x61]), "UTF-32, big endian")
        assertRefused(Data([0xFF, 0xFE, 0, 0, 0x3C, 0, 0, 0]), "UTF-32 with a mark")
        assertRefused(Data("no XML".utf8), "text")
        assertRefused(Data(), "nothing")
    }

    func testTheUsualEncodingsStillLoad() throws {
        for encoding in ["UTF-8", "utf-8", "US-ASCII", "ISO-8859-1", "iso-8859-15", "Windows-1252", "windows-1255"] {
            let doc = try SafeXML.document(data: Data("<?xml version=\"1.0\" encoding=\"\(encoding)\" ?>\r\n<a b=\"1\"/>".utf8))
            XCTAssertEqual(doc.rootElement()?.name, "a", encoding)
        }
        XCTAssertNoThrow(try SafeXML.document(data: Data(" \r\n\t<a/>".utf8)), "whitespace first")
        XCTAssertNoThrow(try SafeXML.document(data: Data("<?xml-stylesheet href=\"x\"?><a/>".utf8)), "not a declaration")
        XCTAssertNoThrow(try SafeXML.document(data: Data([0xEF, 0xBB, 0xBF]) + Data(theme.utf8)), "UTF-8 with a mark")
        let utf16 = "<?xml version=\"1.0\" encoding=\"UTF-16\"?><a/>"
        XCTAssertNoThrow(try SafeXML.document(data: Data([0xFF, 0xFE]) + utf16.data(using: .utf16LittleEndian)!))
        XCTAssertNoThrow(try SafeXML.document(data: Data([0xFE, 0xFF]) + utf16.data(using: .utf16BigEndian)!))
    }

    func testOversizedFilesAreNotRead() throws {
        let big = root.appendingPathComponent("big.xml")
        try Data(count: SafeXML.maximumSize + 1).write(to: big)
        XCTAssertThrowsError(try SafeXML.document(contentsOf: big)) {
            XCTAssertEqual($0 as? SafeXML.Failure, .tooLarge(SafeXML.maximumSize + 1))
        }
    }

    func testEveryBundledUpstreamFileStillLoads() throws {
        var files = [UpstreamData.url("langs.model.xml"), UpstreamData.url("stylers.model.xml")].compactMap { $0 }
        for folder in ["themes", "functionList"] {
            let dir = try XCTUnwrap(UpstreamData.url(folder))
            files += try FileManager.default.contentsOfDirectory(at: dir, includingPropertiesForKeys: nil).filter { $0.pathExtension == "xml" }
        }
        XCTAssertGreaterThan(files.count, 60)
        for file in files {
            XCTAssertNoThrow(try SafeXML.document(contentsOf: file), file.lastPathComponent)
        }
    }

    /// Regression: the bad theme was remembered before it was read, so every launch hung on it.
    func testABadThemeIsNeverRemembered() throws {
        let suite = "app.inkpad.Inkpad.tests.safexml-\(UUID().uuidString)"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { UserDefaults.standard.removePersistentDomain(forName: suite) }
        let themes = root.appendingPathComponent("themes")
        try FileManager.default.createDirectory(at: themes, withIntermediateDirectories: true)
        try Data("<!DOCTYPE x [<!ENTITY e \"e\">]><NotepadPlus/>".utf8).write(to: themes.appendingPathComponent("Evil.xml"))
        try Data(theme.utf8).write(to: themes.appendingPathComponent("Good.xml"))
        let manager = ThemeManager(defaults: defaults, bundledDirectory: nil, supportDirectory: root)
        manager.select("Good")
        XCTAssertEqual(manager.selectedName, "Good")
        manager.select("Evil")
        XCTAssertEqual(manager.selectedName, "Good", "refused, the previous theme stays")
        XCTAssertFalse(manager.theme(named: "Evil").isLoaded)
    }
}
