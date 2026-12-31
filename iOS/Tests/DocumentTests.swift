import XCTest
@testable import Inkpad

/// The iOS document (MAC-100): byte-exact load and save through file coordination, encodings,
/// line endings, language by extension, new-file names.
final class DocumentTests: XCTestCase {
    private var folder: URL!

    override func setUpWithError() throws {
        folder = FileManager.default.temporaryDirectory.appendingPathComponent("DocumentTests-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
    }

    override func tearDownWithError() throws {
        try? FileManager.default.removeItem(at: folder)
    }

    private func file(_ name: String, _ bytes: [UInt8]) throws -> URL {
        let url = folder.appendingPathComponent(name)
        try Data(bytes).write(to: url)
        return url
    }

    func testUTF8WithCRLFRoundTripsByteExact() throws {
        let bytes = Array("int x;\r\n// שלום\r\n".utf8)
        let url = try file("a.c", bytes)
        let doc = Document(untitledNumber: 1)
        try doc.load(url)
        XCTAssertEqual(doc.lineEnding, .crlf)
        XCTAssertEqual(doc.format.encoding, .utf8)
        XCTAssertEqual(doc.language.name, "c")
        XCTAssertFalse(doc.isModified)
        XCTAssertEqual(doc.displayName, "a.c")
        try doc.save()
        XCTAssertEqual(Array(try Data(contentsOf: url)), bytes)
    }

    func testUTF16LEWithBOMRoundTrips() throws {
        var bytes: [UInt8] = [0xFF, 0xFE]
        for unit in "héllo\n".utf16 { bytes += [UInt8(unit & 0xFF), UInt8(unit >> 8)] }
        let url = try file("u.txt", bytes)
        let doc = Document(untitledNumber: 1)
        try doc.load(url)
        XCTAssertEqual(doc.format.encoding, .utf16LE)
        XCTAssertEqual(doc.text, "héllo\n")
        try doc.save()
        XCTAssertEqual(Array(try Data(contentsOf: url)), bytes)
    }

    func testANSIRoundTrips() throws {
        let bytes: [UInt8] = Array("caf".utf8) + [0xE9, 0x0A]  // "café" in Windows-1252
        let url = try file("w.txt", bytes)
        let doc = Document(untitledNumber: 1)
        try doc.load(url)
        XCTAssertEqual(doc.format.encoding, .ansi)
        XCTAssertEqual(doc.text, "café\n")
        try doc.save()
        XCTAssertEqual(Array(try Data(contentsOf: url)), bytes)
    }

    func testEditMarksModifiedAndSaveClearsIt() throws {
        let url = try file("e.txt", Array("one\n".utf8))
        let doc = Document(untitledNumber: 1)
        try doc.load(url)
        doc.view.send(SCI_APPENDTEXT, 3, string: "two")
        XCTAssertTrue(doc.isModified)
        try doc.save()
        XCTAssertFalse(doc.isModified)
        XCTAssertEqual(try String(contentsOf: url, encoding: .utf8), "one\ntwo")
    }

    func testConvertEncodingMarksModifiedAndWritesTheNewEncoding() throws {
        let url = try file("c.txt", Array("abc".utf8))
        let doc = Document(untitledNumber: 1)
        try doc.load(url)
        try doc.convertEncoding(to: .utf8BOM)
        XCTAssertTrue(doc.isModified)
        try doc.save()
        XCTAssertEqual(Array(try Data(contentsOf: url)), [0xEF, 0xBB, 0xBF] + Array("abc".utf8))
    }

    func testConvertLineEndingsRewritesEveryLine() throws {
        let url = try file("l.txt", Array("a\nb\nc".utf8))
        let doc = Document(untitledNumber: 1)
        try doc.load(url)
        doc.convertLineEndings(to: .crlf)
        XCTAssertEqual(doc.lineEnding, .crlf)
        XCTAssertEqual(doc.text, "a\r\nb\r\nc")
        doc.view.send(SCI_UNDO)
        XCTAssertEqual(doc.text, "a\nb\nc", "one undoable edit")
    }

    func testSaveWithoutAFileThrows() {
        XCTAssertThrowsError(try Document(untitledNumber: 3).save())
    }

    func testSuggestedNewFileNameFollowsLanguageAndAvoidsExistingFiles() throws {
        let doc = Document(untitledNumber: 2)
        XCTAssertEqual(doc.displayName, "new 2")
        XCTAssertEqual(doc.suggestedNewFileURL(in: folder).lastPathComponent, "new 2.txt")
        doc.setLanguage(try XCTUnwrap(LanguageCatalog.shared.language(named: "python")))
        XCTAssertEqual(doc.suggestedNewFileURL(in: folder).lastPathComponent, "new 2.py")
        try Data().write(to: folder.appendingPathComponent("new 2.py"))
        XCTAssertNotEqual(doc.suggestedNewFileURL(in: folder).lastPathComponent, "new 2.py")
    }

    func testWriteToANewURLMovesTheDocumentThere() throws {
        let doc = Document(untitledNumber: 1)
        doc.view.send(SCI_APPENDTEXT, 2, string: "hi")
        let url = folder.appendingPathComponent("moved.json")
        try doc.write(to: url)
        XCTAssertEqual(doc.fileURL, url)
        XCTAssertFalse(doc.isModified)
        XCTAssertEqual(try String(contentsOf: url, encoding: .utf8), "hi")
    }

    func testExportCopyHasTheTextAndTheFileName() throws {
        let url = try file("x.md", Array("# t\n".utf8))
        let doc = Document(untitledNumber: 1)
        try doc.load(url)
        let copy = try doc.exportCopy()
        XCTAssertEqual(copy.lastPathComponent, "x.md")
        XCTAssertNotEqual(copy, url)
        XCTAssertEqual(try String(contentsOf: copy, encoding: .utf8), "# t\n")
    }

    func testReadOnlyByUserBlocksEdits() throws {
        let doc = Document(untitledNumber: 1)
        doc.isReadOnlyByUser = true
        doc.view.send(SCI_APPENDTEXT, 1, string: "x")
        XCTAssertEqual(doc.view.send(SCI_GETLENGTH), 0)
        XCTAssertEqual(doc.tabLabel, "🔒 new 1")
    }

    // MARK: - Parquet (#23)

    func testAParquetFileIsATableThatIsNeverWrittenBack() throws {
        let url = try file("people.parquet", ParquetBuilder.people)
        let doc = Document(untitledNumber: 1)
        try doc.load(url)
        XCTAssertTrue(doc.text.contains("Dana"))
        XCTAssertTrue(doc.isTable && doc.isReadOnly && !doc.isModified)
        doc.isReadOnlyByUser = true
        doc.isReadOnlyByUser = false
        XCTAssertEqual(doc.view.send(SCI_GETREADONLY), 1)
        try doc.convertEncoding(to: .utf16LE)
        doc.convertLineEndings(to: .crlf)
        XCTAssertFalse(doc.isModified)
        XCTAssertThrowsError(try doc.save()) { XCTAssertEqual($0 as? TextFile.SaveError, .tableOverItsFile) }
        XCTAssertEqual(try Data(contentsOf: url), Data(ParquetBuilder.people))

        let clone = Document(cloneOf: doc)
        XCTAssertTrue(clone.isTable && clone.isReadOnly)
        XCTAssertEqual(doc.view.send(SCI_GETREADONLY), 1)
        clone.detachFromTwin()

        let copy = try doc.exportCopy()
        defer { Document.removeExport(copy) }
        XCTAssertEqual(copy.lastPathComponent, "people.txt")
        XCTAssertEqual(try String(contentsOf: copy, encoding: .utf8), doc.text)
        try doc.write(to: folder.appendingPathComponent("people.txt"))
        XCTAssertFalse(doc.isTable || doc.isReadOnly)
        XCTAssertEqual(doc.view.send(SCI_GETREADONLY), 0)
    }

    func testReloadingATable() throws {
        let url = try file("people.parquet", ParquetBuilder.people)
        let doc = Document(untitledNumber: 1)
        try doc.load(url)
        try Data("plain".utf8).write(to: url)
        try doc.reload()
        XCTAssertEqual(doc.text, "plain")
        XCTAssertFalse(doc.isTable || doc.isReadOnly)
    }
}
