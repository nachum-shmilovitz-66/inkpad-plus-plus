import XCTest
@testable import Inkpad

/// Tables among the app's other files: reading, searching, replacing.
final class ParquetFilesTests: XCTestCase {
    private var folder: URL!, parquet: URL!

    override func setUpWithError() throws {
        folder = FileManager.default.temporaryDirectory.appendingPathComponent("ParquetFilesTests-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        parquet = folder.appendingPathComponent("people.parquet")
        try Data(ParquetBuilder.people).write(to: parquet)
    }

    override func tearDownWithError() throws { try? FileManager.default.removeItem(at: folder) }

    func testLoadingTellsTablesFromTexts() throws {
        let table = try TextFile.load(parquet)
        XCTAssertTrue(table.loaded.isTable)
        XCTAssertEqual(table.loaded.encoding, .utf8)
        XCTAssertEqual(table.loaded.lineEnding, .lf)
        let text = folder.appendingPathComponent("a.c")
        try Data("int x;\r\n".utf8).write(to: text)
        let loaded = try TextFile.load(text)
        XCTAssertFalse(loaded.loaded.isTable)
        XCTAssertEqual(loaded.data, Data("int x;\r\n".utf8))
        XCTAssertEqual(TextFile.language(for: text, content: loaded.data, isTable: false).name, "c")
        XCTAssertEqual(TextFile.language(for: text, content: loaded.data, isTable: true).name, LanguageCatalog.shared.plainText.name)
        XCTAssertEqual(TextFile.tableName(for: parquet), "people.txt")
    }

    func testATableIsNeverWrittenIntoItsFileUnderAnyName() throws {
        let link = folder.appendingPathComponent("link"), hard = folder.appendingPathComponent("hard")
        try FileManager.default.createSymbolicLink(at: link, withDestinationURL: parquet)
        try FileManager.default.linkItem(at: parquet, to: hard)
        for target in [parquet!, link, hard, folder.appendingPathComponent("x/../people.parquet")] {
            XCTAssertThrowsError(try TextFile.checkTable(from: parquet, to: target), target.lastPathComponent) {
                XCTAssertEqual($0 as? TextFile.SaveError, .tableOverItsFile)
            }
        }
        XCTAssertNoThrow(try TextFile.checkTable(from: parquet, to: folder.appendingPathComponent("people.txt")))
        XCTAssertNoThrow(try TextFile.checkTable(from: nil, to: parquet))
    }

    func testFindInFilesSearchesTheTableAndReplaceLeavesIt() throws {
        let before = try Data(contentsOf: parquet)
        guard case .found(let block, _) = FindInFilesJob(text: "Dana", kind: .findAll, options: SearchOptions(), files: [parquet]).runToCompletion() else {
            return XCTFail("not found")
        }
        XCTAssertEqual(block.hitCount, 1)
        guard case .replaced(let count, let failed, _) = FindInFilesJob(text: "Dana", kind: .replace("Tali"), options: SearchOptions(),
                                                                       files: [parquet]).runToCompletion() else { return XCTFail("no replacement") }
        XCTAssertEqual(count, 0)
        XCTAssertEqual(failed, [])
        XCTAssertEqual(try Data(contentsOf: parquet), before)
    }
}

#if os(macOS)
/// A table in a tab of the Mac app.
final class ParquetTabTests: XCTestCase {
    private var folder: URL!, parquet: URL!, tab: EditorTab!

    override func setUpWithError() throws {
        folder = FileManager.default.temporaryDirectory.appendingPathComponent("ParquetTabTests-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        parquet = folder.appendingPathComponent("people.parquet")
        try Data(ParquetBuilder.people).write(to: parquet)
        tab = EditorTab(untitledNumber: 1)
        try tab.load(parquet)
    }

    override func tearDownWithError() throws {
        tab.detach()
        try? FileManager.default.removeItem(at: folder)
    }

    private var text: String { String(decoding: tab.editor.utf8Bytes(), as: UTF8.self) }

    func testItIsReadOnlyWhateverTheUserToggles() throws {
        XCTAssertTrue(text.contains("Dana"))
        XCTAssertTrue(tab.isTable && tab.isReadOnly && !tab.isModified)
        XCTAssertTrue(tab.tabLabel.hasPrefix("🔒"))
        XCTAssertEqual(tab.language.name, LanguageCatalog.shared.plainText.name)
        tab.isUserReadOnly = true
        tab.isUserReadOnly = false
        XCTAssertEqual(tab.editor.send(SCI_GETREADONLY), 1)
        try tab.convertEncoding(to: .utf16LE)
        tab.convertLineEndings(to: .crlf)
        try tab.startMonitoring()
        XCTAssertFalse(tab.isMonitoring || tab.isModified)
        XCTAssertEqual(tab.lineEnding, .lf)
    }

    func testSavingOverTheFileIsRefusedAndSaveAsMakesAnOrdinaryText() throws {
        let before = try Data(contentsOf: parquet)
        var refused: Error?, saved: Bool?
        tab.onSaveError = { refused = $0 }
        tab.saveAs(to: parquet) { saved = $0 }
        XCTAssertEqual(saved, false)
        XCTAssertEqual(refused as? TextFile.SaveError, .tableOverItsFile)
        XCTAssertEqual(try Data(contentsOf: parquet), before)

        let copy = folder.appendingPathComponent("people.txt")
        tab.saveAs(to: copy) { saved = $0 }
        XCTAssertEqual(saved, true)
        XCTAssertEqual(try String(contentsOf: copy, encoding: .utf8), text)
        XCTAssertFalse(tab.isTable || tab.isReadOnly)
        XCTAssertEqual(tab.editor.send(SCI_GETREADONLY), 0, "the text file can be edited")
        XCTAssertEqual(try Data(contentsOf: parquet), before)
    }

    func testACloneIsReadOnlyTooAndFollowsSaveAs() throws {
        let clone = EditorTab(cloneOf: tab)
        defer { clone.detach() }
        XCTAssertTrue(clone.isTable && clone.isReadOnly)
        tab.saveAs(to: folder.appendingPathComponent("people.txt"))
        XCTAssertFalse(clone.isTable || clone.isReadOnly)
    }

    func testReloadFollowsTheFile() throws {
        try Data(ParquetBuilder.column(ParquetBuilder.leaf("only", 1), ParquetBuilder.little(5, 4), rows: 1)).write(to: parquet)
        try tab.reloadFromDisk()
        XCTAssertTrue(text.contains("only") && !text.contains("Dana"))
        XCTAssertTrue(tab.isTable && !tab.isModified)
        try Data("plain".utf8).write(to: parquet)
        try tab.reloadFromDisk()
        XCTAssertEqual(text, "plain")
        XCTAssertFalse(tab.isTable || tab.isReadOnly)
    }

    func testADamagedFileSaysWhyItDoesNotOpen() throws {
        let broken = folder.appendingPathComponent("broken.parquet")
        try Data(Array("PAR1".utf8) + [UInt8](repeating: 0xEE, count: 50) + Array("PAR1".utf8)).write(to: broken)
        XCTAssertThrowsError(try EditorTab(untitledNumber: 2).load(broken)) {
            XCTAssertTrue($0.localizedDescription.hasPrefix("This Parquet file is damaged or cut off"), $0.localizedDescription)
        }
    }
}
#endif
