@testable import Inkpad
import XCTest

/// #23: a Parquet file in the Linux window: its table, read-only, never saved into the file.
final class ParquetWindowTests: WindowTestCase {
    private var parquet: URL!

    override func setUpWithError() throws {
        try super.setUpWithError()
        parquet = dir.appendingPathComponent("people.parquet")
        try Data(ParquetBuilder.people).write(to: parquet)
    }

    func testATableOpensReadOnlyAndIsSavedElsewhereOnly() throws {
        let document = try XCTUnwrap(window.open(parquet))
        XCTAssertTrue(text(document).contains("Dana"))
        XCTAssertTrue(document.isTable && document.isReadOnly && !document.isModified)
        document.isReadOnlyByUser = true
        document.isReadOnlyByUser = false
        XCTAssertEqual(document.view.send(SCI_GETREADONLY), 1)
        try document.convertEncoding(to: .utf16LE)
        document.convertLineEndings(to: .crlf)
        try document.startMonitoring()
        XCTAssertFalse(document.isMonitoring || document.isModified)

        // Save asks for a name; the file itself is refused.
        var suggested: URL?
        window.fileChooser = { [unowned self] _, name in suggested = name; return self.parquet }
        XCTAssertFalse(window.save(document))
        XCTAssertEqual(questions, ["Could not save people.parquet."])
        XCTAssertEqual(suggested?.lastPathComponent, "people.txt")
        XCTAssertEqual(try Data(contentsOf: parquet), Data(ParquetBuilder.people))

        let copy = dir.appendingPathComponent("people.txt")
        window.fileChooser = { _, _ in copy }
        XCTAssertTrue(window.save(document))
        XCTAssertEqual(try String(contentsOf: copy, encoding: .utf8), text(document))
        XCTAssertFalse(document.isTable || document.isReadOnly)
    }

    func testReloadAndClone() throws {
        let document = try XCTUnwrap(window.open(parquet))
        try Data(ParquetBuilder.column(ParquetBuilder.leaf("only", 1), ParquetBuilder.little(5, 4), rows: 1)).write(to: parquet)
        try document.reload()
        XCTAssertTrue(text(document).contains("only") && !text(document).contains("Dana"))
        let clone = Document(cloneOf: document)
        XCTAssertTrue(clone.isTable && clone.isReadOnly)
        XCTAssertEqual(document.view.send(SCI_GETREADONLY), 1)
        clone.detachFromTwin()
    }
}
