import XCTest
@testable import Inkpad

/// The iOS editor screen (MAC-100): open, new, save, the unsaved-changes question, status bar
/// and title, the Language / Encoding / EOL menus.
@MainActor
final class EditorViewControllerTests: XCTestCase {
    private var folder: URL!
    private var editor: EditorViewController!
    private var asked: [String] = []
    private var answer = 0
    private var errors: [String] = []

    override func setUpWithError() throws {
        folder = FileManager.default.temporaryDirectory.appendingPathComponent("EditorTests-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        editor = EditorViewController()
        editor.asker = { [unowned self] title, _, _, handler in asked.append(title); handler(answer) }
        editor.errorPresenter = { [unowned self] title, _ in errors.append(title) }
        editor.loadViewIfNeeded()
        editor.view.frame = CGRect(x: 0, y: 0, width: 390, height: 844)
        editor.view.layoutIfNeeded()
    }

    override func tearDownWithError() throws {
        try? FileManager.default.removeItem(at: folder)
    }

    private func file(_ name: String, _ text: String) throws -> URL {
        let url = folder.appendingPathComponent(name)
        try Data(text.utf8).write(to: url)
        return url
    }

    func testStartsWithAnUntitledDocument() {
        XCTAssertEqual(editor.title, "new 1")
        XCTAssertEqual(editor.statusBar.text(.language), "Normal text file")
        XCTAssertEqual(editor.statusBar.text(.length), "length : 0    lines : 1")
        XCTAssertEqual(editor.statusBar.text(.position), "Ln : 1    Col : 1    Pos : 1")
        XCTAssertEqual(editor.statusBar.text(.typing), "INS")
        XCTAssertTrue(editor.document.view.isDescendant(of: editor.view))
    }

    func testOpenShowsTheFileInTheStatusBarAndTitle() throws {
        editor.open(try file("main.py", "print(1)\r\nprint(2)\r\n"))
        XCTAssertEqual(editor.title, "main.py")
        XCTAssertEqual(editor.statusBar.text(.language), "Python file")
        XCTAssertEqual(editor.statusBar.text(.length), "length : 20    lines : 3")
        XCTAssertEqual(editor.statusBar.text(.lineEnding), LineEnding.crlf.statusName)
        XCTAssertEqual(editor.statusBar.text(.encoding), TextEncoding.utf8.statusName)
        XCTAssertTrue(asked.isEmpty, "an unmodified document is replaced without asking")
    }

    func testEditingMarksTheTitleAndMovesThePosition() {
        editor.document.view.send(SCI_ADDTEXT, 3, string: "abc")
        editor.refresh()
        XCTAssertEqual(editor.title, "*new 1")
        XCTAssertEqual(editor.statusBar.text(.position), "Ln : 1    Col : 4    Pos : 4")
    }

    func testOpeningOverUnsavedChangesAsksAndCancelKeepsTheDocument() throws {
        editor.document.view.send(SCI_ADDTEXT, 1, string: "x")
        let before = editor.document
        answer = 2  // Cancel
        editor.open(try file("a.txt", "a"))
        XCTAssertEqual(asked, ["Save changes to \"new 1\"?"])
        XCTAssertTrue(editor.document === before)
    }

    func testDontSaveDiscardsAndOpens() throws {
        editor.document.view.send(SCI_ADDTEXT, 1, string: "x")
        answer = 1
        editor.open(try file("a.txt", "a"))
        XCTAssertEqual(editor.title, "a.txt")
    }

    func testSaveWritesAnUntitledDocumentIntoTheAppFolder() throws {
        editor.document.view.send(SCI_ADDTEXT, 5, string: "hello")
        editor.save()
        let url = try XCTUnwrap(editor.document.fileURL)
        XCTAssertEqual(url.deletingLastPathComponent().standardizedFileURL, AppEnvironment.documentsDirectory.standardizedFileURL)
        XCTAssertEqual(try String(contentsOf: url, encoding: .utf8), "hello")
        XCTAssertEqual(editor.title, url.lastPathComponent)
        try FileManager.default.removeItem(at: url)
    }

    func testSaveFailureIsReported() throws {
        let url = try file("ro.txt", "a")
        editor.open(url)
        try FileManager.default.removeItem(at: folder)
        editor.document.view.send(SCI_ADDTEXT, 1, string: "b")
        editor.save()
        XCTAssertEqual(errors, ["Cannot save ro.txt."])
    }

    func testOpenFailureIsReported() {
        editor.open(folder.appendingPathComponent("missing.txt"))
        XCTAssertEqual(errors, ["Cannot open missing.txt."])
        XCTAssertEqual(editor.title, "new 1")
    }

    func testNewReplacesWithTheNextUntitledNumber() {
        editor.newDocument()
        XCTAssertEqual(editor.title, "new 2")
    }

    func testLanguageMenuMarksTheCurrentLanguageAndSwitchesIt() throws {
        editor.setLanguage(named: "cpp")
        XCTAssertEqual(editor.statusBar.text(.language), "C++ source file")
        let menu = editor.makeLanguageMenu()
        let checked = Self.actions(in: menu).filter { $0.state == .on }.map(\.title)
        XCTAssertEqual(checked, ["C++"])
    }

    func testEncodingConversionFailureIsReported() throws {
        editor.document.view.send(SCI_SETTEXT, 0, string: "שלום")
        editor.convert(to: .ansi)
        XCTAssertEqual(errors.count, 1)
        editor.convert(to: .utf16LE)
        XCTAssertEqual(editor.statusBar.text(.encoding), TextEncoding.utf16LE.statusName)
    }

    func testEOLMenuOffersAllThreeAndMarksTheCurrent() {
        let menu = editor.makeLineEndingMenu()
        XCTAssertEqual(menu.children.count, 3)
        let checked = Self.actions(in: menu).filter { $0.state == .on }.map(\.title)
        XCTAssertEqual(checked, [editor.document.lineEnding.statusName])
    }

    private static func actions(in menu: UIMenu) -> [UIAction] {
        menu.children.flatMap { element -> [UIAction] in
            if let action = element as? UIAction { return [action] }
            if let sub = element as? UIMenu { return actions(in: sub) }
            return []
        }
    }
}
