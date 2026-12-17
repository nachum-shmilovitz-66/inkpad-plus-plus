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

    func testOpeningReusesAPristineUntitledTabElseAddsOne() throws {
        editor.open(try file("a.txt", "a"))
        XCTAssertEqual(editor.tabs.count, 1, "the untouched new 1 is replaced")
        editor.open(try file("b.txt", "b"))
        XCTAssertEqual(editor.tabs.count, 2)
        XCTAssertEqual(editor.tabs.activeIndex, 1)
        XCTAssertEqual(editor.tabStrip.tabs.map(\.label), ["a.txt", "b.txt"])
        XCTAssertTrue(asked.isEmpty)
    }

    func testOpeningAnOpenFileShowsItsTab() throws {
        let a = try file("a.txt", "a")
        editor.open(a)
        editor.open(try file("b.txt", "b"))
        editor.open(a)
        XCTAssertEqual(editor.tabs.count, 2)
        XCTAssertEqual(editor.title, "a.txt")
    }

    func testOnlyTheActiveEditorIsOnScreen() throws {
        editor.open(try file("a.txt", "a"))
        let first = editor.document
        editor.newDocument()
        XCTAssertFalse(first.view.isDescendant(of: editor.view))
        editor.select(0)
        XCTAssertTrue(first.view.isDescendant(of: editor.view))
        XCTAssertEqual(editor.panes[0].editorHost.subviews.filter { $0 is ScintillaView }.count, 1)
    }

    func testClosingAModifiedTabAsksAndCancelKeepsIt() {
        editor.document.view.send(SCI_ADDTEXT, 1, string: "x")
        answer = 2  // Cancel
        var closed: Bool?
        editor.close(editor.document) { closed = $0 }
        XCTAssertEqual(asked, ["Save changes to \"new 1\"?"])
        XCTAssertEqual(closed, false)
        XCTAssertEqual(editor.tabs.count, 1)
        XCTAssertEqual(editor.document.view.send(SCI_GETLENGTH), 1)
    }

    func testClosingTheLastTabLeavesANewOne() {
        editor.document.view.send(SCI_ADDTEXT, 1, string: "x")
        answer = 1  // Don't Save
        editor.close(editor.document)
        XCTAssertEqual(editor.tabs.count, 1)
        XCTAssertEqual(editor.title, "new 2")
    }

    func testCloseAllStopsAtTheFirstCancel() throws {
        editor.open(try file("a.txt", "a"))
        editor.newDocument().view.send(SCI_ADDTEXT, 1, string: "x")
        editor.open(try file("c.txt", "c"))
        answer = 2
        editor.closeAll()
        XCTAssertEqual(editor.tabs.items.map(\.displayName), ["new 2", "c.txt"], "a closed, new 2 kept, c not reached")
    }

    func testCloseOthersKeepsOnlyTheTab() throws {
        editor.open(try file("a.txt", "a"))
        let b = try XCTUnwrap(editor.open(try file("b.txt", "b")))
        editor.open(try file("c.txt", "c"))
        editor.closeOthers(than: b)
        XCTAssertEqual(editor.tabs.items.map(\.displayName), ["b.txt"])
    }

    func testNextAndPreviousTabWrap() throws {
        editor.open(try file("a.txt", "a"))
        editor.open(try file("b.txt", "b"))
        editor.selectNextTab()
        XCTAssertEqual(editor.title, "a.txt")
        editor.selectPreviousTab()
        XCTAssertEqual(editor.title, "b.txt")
    }

    func testMovingATabKeepsTheActiveDocument() throws {
        editor.open(try file("a.txt", "a"))
        editor.open(try file("b.txt", "b"))
        editor.moveTab(from: 1, to: 0)
        XCTAssertEqual(editor.tabStrip.tabs.map(\.label), ["b.txt", "a.txt"])
        XCTAssertEqual(editor.title, "b.txt")
        XCTAssertEqual(editor.tabStrip.activeIndex, 0)
    }

    func testTabLabelShowsModified() {
        editor.document.view.send(SCI_ADDTEXT, 1, string: "x")
        editor.refresh()
        XCTAssertEqual(editor.tabStrip.tabs.first?.label, "• new 1")
    }

    func testTabMenuOffersUpstreamsCloseCommands() throws {
        editor.open(try file("a.txt", "a"))
        let titles = Self.actions(in: try XCTUnwrap(editor.makeTabMenu(0))).map(\.title)
        XCTAssertEqual(Array(titles.prefix(4)), ["Close", "Close All but This", "Close All to the Left", "Close All to the Right"])
        XCTAssertTrue(titles.contains("Copy Full File Path"))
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

    func testNewAddsATabWithTheNextUntitledNumber() {
        editor.newDocument()
        XCTAssertEqual(editor.title, "new 2")
        XCTAssertEqual(editor.tabStrip.tabs.map(\.label), ["new 1", "new 2"])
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
