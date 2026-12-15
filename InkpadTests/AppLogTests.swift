import XCTest
@testable import Inkpad

/// The app's log file (attached by Send Feedback) and its 100 MB retention.
final class AppLogTests: XCTestCase {
    private let noon = ISO8601DateFormatter().date(from: "2026-12-15T10:00:00Z")!
    private var dir: URL!

    override func setUpWithError() throws {
        dir = FileManager.default.temporaryDirectory.appendingPathComponent("applog-\(UUID().uuidString)")
    }

    override func tearDownWithError() throws {
        try? FileManager.default.removeItem(at: dir)
    }

    private func writeLog(_ name: String, bytes: Int, modified: Date) throws {
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let url = dir.appendingPathComponent(name)
        try Data(repeating: 120, count: bytes).write(to: url)
        try FileManager.default.setAttributes([.modificationDate: modified], ofItemAtPath: url.path)
    }

    func testLinesCarryATimestampAndStayOnOneLine() throws {
        let line = AppLog.line("Update check failed:\nno network\r\n", at: noon)
        XCTAssertTrue(line.hasSuffix("  Update check failed: no network\n"), line)
        XCTAssertNotNil(line.range(of: #"^\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2} [+-]\d{2}:\d{2}  "#, options: .regularExpression), line)
        XCTAssertEqual(line.filter { $0 == "\n" }.count, 1)

        let log = AppLog(directory: dir)
        log.write("one", now: noon)
        log.write("two\nlines", now: noon)
        let text = try String(contentsOf: log.file, encoding: .utf8)
        XCTAssertEqual(text.split(separator: "\n").map { $0.components(separatedBy: "  ").last! }, ["one", "two lines"])
        XCTAssertEqual(log.file.lastPathComponent, "inkpad-app.log")
    }

    func testANewFileStartsAtTheSizeLimit() throws {
        XCTAssertEqual(AppLog.maxFileBytes, 10 * 1024 * 1024)
        let log = AppLog(directory: dir, maxFileBytes: 100)
        log.write(String(repeating: "a", count: 60), now: noon)
        log.write(String(repeating: "b", count: 60), now: noon)
        let names = LogFolder.logs(in: dir).map(\.url.lastPathComponent).sorted()
        XCTAssertEqual(names.count, 2)
        XCTAssertTrue(names.contains("inkpad-app.log"))
        XCTAssertTrue(names.contains { $0.hasPrefix("inkpad-app-20261215-") }, "\(names)")
        XCTAssertTrue(try String(contentsOf: log.file, encoding: .utf8).contains("bbb"))
    }

    func testRetentionDeletesTheOldestLogsAndKeepsOtherFiles() throws {
        XCTAssertEqual(LogFolder.retentionBytes, 100 * 1024 * 1024)
        try writeLog("a.log", bytes: 300, modified: noon.addingTimeInterval(-30))
        try writeLog("b.log", bytes: 300, modified: noon.addingTimeInterval(-20))
        try writeLog("c.log", bytes: 300, modified: noon.addingTimeInterval(-10))
        try Data(repeating: 0, count: 5000).write(to: dir.appendingPathComponent("notes.txt"))
        LogFolder.prune(dir, limit: 650, keep: dir.appendingPathComponent("a.log"))
        XCTAssertEqual(LogFolder.logs(in: dir).map(\.url.lastPathComponent), ["a.log", "c.log"])  // the one being written stays
        XCTAssertTrue(FileManager.default.fileExists(atPath: dir.appendingPathComponent("notes.txt").path))
        LogFolder.prune(dir.appendingPathComponent("missing"))  // nothing there: nothing happens
    }

    /// A new, empty log can look older than the old ones; it must never be the one deleted.
    func testTheLogBeingWrittenIsNeverDeleted() throws {
        try writeLog("old.log", bytes: 500, modified: noon)
        let log = AppLog(directory: dir, retentionBytes: 100)
        log.write("start", now: noon)
        try FileManager.default.setAttributes([.modificationDate: noon.addingTimeInterval(-1000)], ofItemAtPath: log.file.path)
        LogFolder.prune(dir, limit: 100, keep: log.file)
        XCTAssertEqual(LogFolder.logs(in: dir).map(\.url.lastPathComponent), ["inkpad-app.log"])
    }

    func testTheFirstEntryAppliesTheRetention() throws {
        try writeLog("2000-old.log", bytes: 1000, modified: noon.addingTimeInterval(-1000))
        AppLog(directory: dir, retentionBytes: 500).write("start", now: noon)
        XCTAssertEqual(LogFolder.logs(in: dir).map(\.url.lastPathComponent), ["inkpad-app.log"])
    }

    func testAFolderThatCantBeWrittenDoesNotThrow() throws {
        let blocked = FileManager.default.temporaryDirectory.appendingPathComponent("applog-blocked-\(UUID().uuidString)")
        try Data().write(to: blocked)  // a file where the folder should be
        defer { try? FileManager.default.removeItem(at: blocked) }
        AppLog(directory: blocked).write("nothing happens")
        AppLog(directory: blocked.appendingPathComponent("deeper")).write("nothing happens")
    }

    func testUnderTestTheLogStaysOutOfTheUsersLibrary() {
        XCTAssertFalse(AppLog.defaultDirectory.path.contains("/Library/Logs/"), AppLog.defaultDirectory.path)
    }
}
