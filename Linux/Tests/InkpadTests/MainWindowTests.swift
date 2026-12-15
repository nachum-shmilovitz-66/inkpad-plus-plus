@testable import Inkpad
import XCTest

/// The Linux window with real GTK widgets and real files (MAC-92): tabs, closing, the session,
/// recent files, the status bar's conversions and File Status Auto-Detection. Runs on an X display
/// (build-linux.sh starts Xvfb when there is none); skipped where GTK cannot open one.
final class MainWindowTests: XCTestCase {
    private static let gtkReady: Bool = gtk_init_check(nil, nil) != 0

    private var dir: URL!
    private var window: MainWindow!
    /// Every question the window asked, and the answer the test gives.
    private var questions: [String] = []
    private var answer: (String) -> Int32 = { _ in 0 }
    private var chosenFile: URL?

    override func setUpWithError() throws {
        try XCTSkipUnless(Self.gtkReady, "GTK has no display")
        dir = FileManager.default.temporaryDirectory.appendingPathComponent("inkpad-window-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        RecentFilesStore.shared.clear()
        AppEnvironment.defaults.removeObject(forKey: FileStatusPreferences.updateSilentlyKey)
        window = makeWindow()
    }

    override func tearDownWithError() throws {
        if let window { gtk_widget_destroy(window.window) }
        window = nil
        drainMainLoop()
        if let dir { try? FileManager.default.removeItem(at: dir) }
    }

    private func makeWindow() -> MainWindow {
        let window = MainWindow()
        window.sessionURL = dir.appendingPathComponent("session.json")
        window.asker = { [unowned self] text, _, _, _ in
            self.questions.append(text)
            return self.answer(text)
        }
        window.fileChooser = { [unowned self] _, _ in self.chosenFile }
        return window
    }

    private func file(_ name: String, _ text: String) throws -> URL {
        let url = dir.appendingPathComponent(name)
        try Data(text.utf8).write(to: url)
        return url
    }

    private func type(_ text: String, in document: Document) {
        document.view.send(SCI_ADDTEXT, text.utf8.count, pointer: text)
    }

    // MARK: Tabs

    func testNewDocumentsAreNumberedAndTheLastIsActive() {
        let first = window.newDocument()
        let second = window.newDocument()
        XCTAssertEqual(window.documents.count, 2)
        XCTAssertTrue(window.activeDocument === second)
        XCTAssertEqual(window.tabLabelText(first), "new 1")
        XCTAssertEqual(window.tabLabelText(second), "new 2")
        XCTAssertEqual(window.title, "new 2 - \(AppName.display)")
    }

    func testOpeningReplacesAnUntouchedNewDocument() throws {
        window.newDocument()
        let url = try file("a.py", "print(1)\n")
        let document = try XCTUnwrap(window.open(url))
        XCTAssertEqual(window.documents.count, 1)
        XCTAssertEqual(document.text, "print(1)\n")
        XCTAssertEqual(window.title, "\(url.path) - \(AppName.display)")
        XCTAssertEqual(window.statusText(.language), "Python file")
        XCTAssertEqual(window.statusText(.encoding), "UTF-8")
        XCTAssertEqual(window.statusText(.lineEnding), "Unix (LF)")
    }

    func testOpeningAnEditedNewDocumentAddsATab() throws {
        type("draft", in: window.newDocument())
        window.open(try file("a.txt", "x"))
        XCTAssertEqual(window.documents.count, 2)
    }

    func testOpeningAnOpenFileSelectsItsTab() throws {
        let a = try file("a.txt", "a"), b = try file("b.txt", "b")
        let first = window.open(a)
        window.open(b)
        XCTAssertTrue(window.open(a) === first)
        XCTAssertEqual(window.documents.count, 2)
        XCTAssertTrue(window.activeDocument === first)
    }

    func testAMissingFileReportsAndAddsNoTab() {
        window.newDocument()
        type("keep", in: window.activeDocument!)
        XCTAssertNil(window.open(dir.appendingPathComponent("nope.txt")))
        XCTAssertEqual(window.documents.count, 1)
        XCTAssertEqual(questions, ["Could not open nope.txt."])
    }

    func testEditsMarkTheTabAndTheTitle() throws {
        let document = try XCTUnwrap(window.open(try file("a.txt", "a")))
        type("b", in: document)
        XCTAssertEqual(window.tabLabelText(document), "• a.txt")
        XCTAssertTrue(window.title.hasPrefix("*"))
        XCTAssertTrue(window.save(document))
        XCTAssertEqual(window.tabLabelText(document), "a.txt")
        XCTAssertFalse(window.title.hasPrefix("*"))
    }

    func testCtrlTabCyclesThroughTheTabs() {
        let first = window.newDocument(), second = window.newDocument(), third = window.newDocument()
        let ctrl = GDK_CONTROL_MASK.rawValue, shift = GDK_SHIFT_MASK.rawValue
        XCTAssertTrue(window.handleKey(keyval: GDK_KEY_Tab, state: ctrl))
        XCTAssertTrue(window.activeDocument === first)  // wraps around
        XCTAssertTrue(window.handleKey(keyval: GDK_KEY_Tab, state: ctrl))
        XCTAssertTrue(window.activeDocument === second)
        XCTAssertTrue(window.handleKey(keyval: GDK_KEY_ISO_Left_Tab, state: ctrl | shift))
        XCTAssertTrue(window.activeDocument === first)
        XCTAssertTrue(window.handleKey(keyval: GDK_KEY_ISO_Left_Tab, state: ctrl | shift))
        XCTAssertTrue(window.activeDocument === third)
        XCTAssertFalse(window.handleKey(keyval: GDK_KEY_Tab, state: 0))
    }

    // MARK: Closing

    func testClosingAnUnsavedTabAsksAndCancelKeepsIt() {
        let document = window.newDocument()
        type("text", in: document)
        answer = { _ in 0 }  // Cancel
        XCTAssertFalse(window.close(document))
        XCTAssertEqual(questions, ["Save changes to new 1?"])
        XCTAssertTrue(window.documents.items.contains { $0 === document })
    }

    func testDontSaveClosesAndTheLastTabLeavesANewDocument() {
        let document = window.newDocument()
        type("text", in: document)
        answer = { _ in 2 }  // Don't Save
        XCTAssertTrue(window.close(document))
        XCTAssertEqual(window.documents.count, 1)
        XCTAssertFalse(window.activeDocument === document)
        XCTAssertEqual(window.activeDocument?.displayName, "new 2")
    }

    func testClosingTheActiveTabActivatesItsRightNeighbour() {
        let first = window.newDocument(), second = window.newDocument(), third = window.newDocument()
        window.select(1)
        window.close(second)
        XCTAssertTrue(window.activeDocument === third)
        window.close(third)
        XCTAssertTrue(window.activeDocument === first)
    }

    func testSaveOnCloseWritesThroughSaveAs() throws {
        let document = window.newDocument()
        type("hello", in: document)
        chosenFile = dir.appendingPathComponent("saved.txt")
        answer = { _ in 1 }  // Save
        XCTAssertTrue(window.close(document))
        XCTAssertEqual(try String(contentsOf: chosenFile!, encoding: .utf8), "hello")
    }

    func testQuitAsksAboutEveryUnsavedDocumentAndStopsOnCancel() {
        let a = window.newDocument(), b = window.newDocument()
        type("a", in: a)
        type("b", in: b)
        answer = { text in text == "Save changes to new 1?" ? 2 : 0 }
        XCTAssertFalse(window.closeAllForQuit())
        XCTAssertEqual(questions, ["Save changes to new 1?", "Save changes to new 2?"])
        XCTAssertEqual(window.documents.count, 2)  // quitting closes nothing itself
    }

    // MARK: Session

    func testTheSessionRestoresFilesActiveTabCaretAndLanguage() throws {
        let a = try file("a.txt", "one\ntwo\nthree\n"), b = try file("b.log", "log")
        let first = try XCTUnwrap(window.open(a))
        window.open(b)
        first.setLanguage(try XCTUnwrap(LanguageCatalog.shared.language(named: "python")))
        first.bookmarks = [1]
        window.select(0)
        first.view.send(SCI_GOTOPOS, 5)
        window.newDocument()  // untitled documents are not part of the session
        window.select(0)
        window.saveSession()

        let state = try XCTUnwrap(SessionStore.load(from: window.sessionURL))
        XCTAssertEqual(state.documents.map(\.path), [a.standardizedFileURL.path, b.standardizedFileURL.path])

        let restoredWindow = makeWindow()
        defer { gtk_widget_destroy(restoredWindow.window) }
        XCTAssertTrue(restoredWindow.restore(state))
        XCTAssertEqual(restoredWindow.documents.items.map { $0.fileURL?.lastPathComponent }, ["a.txt", "b.log"])
        let restored = try XCTUnwrap(restoredWindow.activeDocument)
        XCTAssertEqual(restored.fileURL?.lastPathComponent, "a.txt")
        XCTAssertEqual(restored.caretPosition, 5)
        XCTAssertEqual(restored.language.name, "python")
        XCTAssertEqual(restored.bookmarks, [1])
    }

    func testRestoringSkipsMissingFilesAndFailsWhenNoneAreLeft() throws {
        let gone = SessionState(documents: [.init(path: dir.appendingPathComponent("gone.txt").path)])
        XCTAssertFalse(window.restore(gone))
        XCTAssertTrue(window.documents.isEmpty)

        let kept = try file("kept.txt", "k")
        XCTAssertTrue(window.restore(SessionState(documents: [.init(path: dir.appendingPathComponent("gone.txt").path),
                                                              .init(path: kept.path)], activeIndex: 1)))
        XCTAssertEqual(window.documents.count, 1)
        XCTAssertEqual(window.activeDocument?.fileURL?.lastPathComponent, "kept.txt")
    }

    // MARK: Recent files

    func testOpeningAndSavingAsFillRecentFiles() throws {
        let a = try file("a.txt", "a")
        window.open(a)
        let document = window.newDocument()
        chosenFile = dir.appendingPathComponent("b.txt")
        XCTAssertTrue(window.saveAs(document))
        XCTAssertEqual(RecentFilesStore.shared.files.paths, [chosenFile!.standardizedFileURL.path, a.standardizedFileURL.path])
        XCTAssertEqual(window.recentMenuTitles, ["1: \(chosenFile!.standardizedFileURL.path)",
                                                 "2: \(a.standardizedFileURL.path)", "", "_Clear Recent Files List"])  // "" is the separator
        RecentFilesStore.shared.clear()
        window.refreshRecentFiles()
        XCTAssertEqual(window.recentMenuTitles, ["_Clear Recent Files List"])
    }

    // MARK: Status bar conversions

    func testConvertingTheEncodingMarksTheDocumentAndSavesInIt() throws {
        let url = try file("a.txt", "abc")
        let document = try XCTUnwrap(window.open(url))
        XCTAssertEqual(window.encodingMenuItems().filter(\.isCurrent).map(\.title), ["UTF-8"])
        window.convertActive(to: TextEncoding.utf16LE)
        XCTAssertEqual(window.statusText(.encoding), "UTF-16 LE BOM")
        XCTAssertTrue(document.isModified)
        XCTAssertTrue(window.save(document))
        XCTAssertEqual(try Data(contentsOf: url), Data([0xFF, 0xFE, 0x61, 0, 0x62, 0, 0x63, 0]))
    }

    func testAnEncodingThatCannotHoldTheTextIsRefused() throws {
        let document = try XCTUnwrap(window.open(try file("a.txt", "שלום")))
        window.convertActive(to: .ansi)
        XCTAssertEqual(questions, ["Cannot convert to ANSI."])
        XCTAssertEqual(document.format.encoding, .utf8)
        XCTAssertFalse(document.isModified)
    }

    func testConvertingLineEndingsRewritesThemAsOneUndo() throws {
        let document = try XCTUnwrap(window.open(try file("a.txt", "a\r\nb\r\n")))
        XCTAssertEqual(window.statusText(.lineEnding), "Windows (CR LF)")
        window.convertActive(to: LineEnding.lf)
        XCTAssertEqual(document.text, "a\nb\n")
        XCTAssertEqual(window.statusText(.lineEnding), "Unix (LF)")
        XCTAssertEqual(window.lineEndingMenuItems().filter(\.isCurrent).map(\.value), [.lf])
        document.view.send(SCI_UNDO)
        XCTAssertEqual(document.text, "a\r\nb\r\n")
    }

    // MARK: File Status Auto-Detection

    func testAFileChangedOnDiskIsReloadedWhenTheUserSaysSo() throws {
        let url = try file("a.txt", "one\n")
        let document = try XCTUnwrap(window.open(url))
        window.checkActiveDocumentOnDisk()
        XCTAssertTrue(questions.isEmpty)  // nothing changed yet

        try Data("one\ntwo\n".utf8).write(to: url)
        answer = { _ in 1 }  // Reload
        window.checkActiveDocumentOnDisk()
        XCTAssertEqual(questions, ["\"a.txt\" was modified by another program"])
        XCTAssertEqual(document.text, "one\ntwo\n")
        XCTAssertFalse(document.isModified)

        window.checkActiveDocumentOnDisk()
        XCTAssertEqual(questions.count, 1)  // one change, one question
    }

    func testDontReloadKeepsTheEditorText() throws {
        let url = try file("a.txt", "one\n")
        let document = try XCTUnwrap(window.open(url))
        try Data("changed elsewhere\n".utf8).write(to: url)
        answer = { _ in 0 }
        window.checkActiveDocumentOnDisk()
        XCTAssertEqual(document.text, "one\n")
    }

    func testUpdateSilentlyReloadsWithoutAsking() throws {
        AppEnvironment.defaults.set(true, forKey: FileStatusPreferences.updateSilentlyKey)
        defer { AppEnvironment.defaults.removeObject(forKey: FileStatusPreferences.updateSilentlyKey) }
        let url = try file("a.txt", "one\n")
        let document = try XCTUnwrap(window.open(url))
        try Data("one\nmore\n".utf8).write(to: url)
        window.checkActiveDocumentOnDisk()
        XCTAssertTrue(questions.isEmpty)
        XCTAssertEqual(document.text, "one\nmore\n")
    }

    func testADeletedFileCanBeKeptAsUnsavedOrClosed() throws {
        let kept = try file("kept.txt", "k"), closed = try file("closed.txt", "c")
        let keptDocument = try XCTUnwrap(window.open(kept))
        try FileManager.default.removeItem(at: kept)
        answer = { _ in 1 }  // Keep
        window.checkActiveDocumentOnDisk()
        XCTAssertEqual(questions, ["\"kept.txt\" doesn't exist anymore"])
        XCTAssertTrue(keptDocument.isModified)
        window.checkActiveDocumentOnDisk()
        XCTAssertEqual(questions.count, 1)  // asked once
        XCTAssertTrue(window.save(keptDocument))
        XCTAssertTrue(FileManager.default.fileExists(atPath: kept.path))

        let closedDocument = try XCTUnwrap(window.open(closed))
        try FileManager.default.removeItem(at: closed)
        answer = { _ in 0 }  // Close
        window.checkActiveDocumentOnDisk()
        XCTAssertFalse(window.documents.items.contains { $0 === closedDocument })
    }

    func testReloadKeepsTheCaret() throws {
        let url = try file("a.txt", "0123456789\n")
        let document = try XCTUnwrap(window.open(url))
        document.view.send(SCI_GOTOPOS, 4)
        try document.reload()
        XCTAssertEqual(document.caretPosition, 4)
    }
}
