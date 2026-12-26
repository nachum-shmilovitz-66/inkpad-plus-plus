import XCTest
@testable import Inkpad

/// Unsaved text across launches, and saving to the right file (#17).
@MainActor
final class UnsavedTests: XCTestCase {
    private var folder: URL!
    private var sessionURL: URL!
    private var asked: [String] = []
    private var errors: [String] = []
    private var answer = 0
    private var picker = UIDocumentPickerViewController(forOpeningContentTypes: [.item])

    override func setUpWithError() throws {
        folder = FileManager.default.temporaryDirectory.appendingPathComponent("Unsaved-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: folder.appendingPathComponent("state"), withIntermediateDirectories: true)
        sessionURL = folder.appendingPathComponent("state/session.json")
    }

    override func tearDownWithError() throws {
        try? FileManager.default.removeItem(at: folder)
    }

    private var unsavedFolder: URL { folder.appendingPathComponent("state/Unsaved") }

    private func file(_ name: String, _ text: String) throws -> URL {
        let url = folder.appendingPathComponent(name)
        try Data(text.utf8).write(to: url)
        return url
    }

    /// An app start: `finished` as when its files have been on screen for a moment.
    private func start(finished: Bool = true) -> EditorViewController {
        let editor = EditorViewController(sessionURL: sessionURL)
        editor.asker = { [unowned self] title, _, _, handler in asked.append(title); handler(answer) }
        editor.errorPresenter = { [unowned self] title, _ in errors.append(title) }
        editor.pickerPresenter = { [unowned self] in picker = $0 }
        editor.loadViewIfNeeded()
        if finished { editor.finishRestoring() }
        return editor
    }

    private func type(_ text: String, into document: Document) {
        document.view.send(SCI_APPENDTEXT, text.utf8.count, string: text)
    }

    private func names(_ editor: EditorViewController, _ view: Int = 0) -> [String] { editor.panes[view].tabs.items.map(\.displayName) }

    // MARK: - Coming back

    func testUnsavedTextComesBackInItsTabs() throws {
        let a = try file("a.txt", "on disk"), b = try file("b.txt", "b")
        let first = start()
        first.open(a)
        type(" and more", into: first.document)
        first.newDocument()
        type("שלום, unsaved", into: first.document)
        first.setLanguage(named: "cpp")
        first.document.restoreViewport(caretPosition: 4, firstVisibleLine: 0)
        first.open(b)
        first.select(1)
        first.saveSession()

        let second = start()
        XCTAssertEqual(names(second), ["a.txt", "new 2", "b.txt"], "in their places")
        XCTAssertEqual(second.tabs[0].text, "on disk and more")
        XCTAssertTrue(second.tabs[0].isModified)
        XCTAssertEqual(second.title, "*new 2", "the active tab")
        XCTAssertEqual(second.document.text, "שלום, unsaved")
        XCTAssertEqual(second.document.language.name, "cpp")
        XCTAssertEqual(second.document.caretPosition, 4)
        XCTAssertFalse(second.tabs[2].isModified)
        XCTAssertEqual(try String(contentsOf: a, encoding: .utf8), "on disk", "nothing was written to the file")
        second.newDocument()
        XCTAssertEqual(second.title, "new 3", "numbers go on after the ones that came back")

        second.select(0)
        second.document.view.send(SCI_UNDO)
        XCTAssertEqual(second.document.text, "on disk", "one Undo goes back to the file's text")
        XCTAssertFalse(second.document.isModified)
    }

    func testUnsavedTextSurvivesASecondRestart() throws {
        let first = start()
        type("keep", into: first.document)
        first.keepUnsaved()
        let second = start()
        second.saveSession()
        let third = start()
        XCTAssertEqual(names(third), ["new 1"])
        XCTAssertEqual(third.document.text, "keep")
    }

    func testSavedAndDiscardedTextDoesNotComeBack() throws {
        let a = try file("a.txt", "one")
        let first = start()
        first.open(a)
        type(" two", into: first.document)
        first.newDocument()
        type("discard me", into: first.document)
        first.saveSession()
        first.close(first.document, force: true)
        first.save()
        first.saveSession()
        XCTAssertEqual(try FileManager.default.contentsOfDirectory(atPath: unsavedFolder.path), ["index.json"], "no text stays behind")
        let second = start()
        XCTAssertEqual(names(second), ["a.txt"])
        XCTAssertFalse(second.document.isModified)
        XCTAssertEqual(second.document.text, "one two")
    }

    /// The file got the same text meanwhile, so nothing is unsaved: the kept text must not come back
    /// later over newer text.
    func testKeptTextEqualToTheFileIsForgotten() throws {
        let a = try file("a.txt", "one")
        let first = start()
        first.open(a)
        first.document.view.send(SCI_SETTEXT, 0, string: "one")
        type("!", into: first.document)
        first.saveSession()
        first.save()
        try Data("one!".utf8).write(to: a)
        let second = start()
        second.select(0)
        second.save()
        second.keepUnsaved()
        try Data("newer".utf8).write(to: a)
        XCTAssertEqual(start().document.text, "newer")
    }

    func testTextOfADeletedFileComesBack() throws {
        let a = try file("a.txt", "one")
        let first = start()
        first.open(a)
        type(" two", into: first.document)
        first.saveSession()
        try FileManager.default.removeItem(at: a)
        let second = start()
        XCTAssertEqual(names(second), ["a.txt"])
        XCTAssertTrue(second.document.isModified)
        XCTAssertTrue(second.save())
        XCTAssertEqual(try String(contentsOf: a, encoding: .utf8), "one two")
    }

    func testAFileChangedMeanwhileIsAskedAbout() throws {
        let a = try file("a.txt", "one")
        let first = start()
        first.open(a)
        type(" mine", into: first.document)
        first.saveSession()
        try Data("changed elsewhere".utf8).write(to: a)
        let second = start()
        XCTAssertEqual(second.document.text, "one mine")
        answer = 1  // keep mine
        second.checkActiveDocumentOnDisk()
        XCTAssertEqual(asked, ["\"a.txt\" was modified by another program"])
        XCTAssertEqual(second.document.text, "one mine")
    }

    func testAnUnchangedFileIsNotAskedAbout() throws {
        let a = try file("a.txt", "one")
        let first = start()
        first.open(a)
        type(" mine", into: first.document)
        first.saveSession()
        let second = start()
        second.checkActiveDocumentOnDisk()
        XCTAssertEqual(asked, [])
    }

    func testEncodingAndLineEndingComeBack() throws {
        let a = try file("a.txt", "one")
        let first = start()
        first.open(a)
        first.convert(to: .utf16LE)
        first.newDocument()
        type("x", into: first.document)
        first.convert(to: .utf8BOM)
        first.document.convertLineEndings(to: .crlf)
        first.saveSession()
        let second = start()
        XCTAssertEqual(second.tabs[0].format.encoding, .utf16LE)
        XCTAssertTrue(second.tabs[0].isModified, "a conversion is unsaved too")
        XCTAssertEqual(second.tabs[1].format.encoding, .utf8BOM)
        XCTAssertEqual(second.tabs[1].lineEnding, .crlf)
        for encoding in TextEncoding.menuOrder + [.codePage(1255)] { XCTAssertEqual(TextEncoding.named(encoding.statusName), encoding) }
    }

    func testTheOtherViewsUnsavedTabsComeBackThere() throws {
        let a = try file("a.txt", "a")
        let first = start()
        first.open(a)
        type("!", into: first.document)
        first.cloneToOtherView()
        first.newDocument()
        type("in the other view", into: first.document)
        first.saveSession()
        let second = start()
        XCTAssertEqual(names(second, 0), ["a.txt"])
        XCTAssertEqual(names(second, 1), ["a.txt", "new 2"])
        XCTAssertEqual(second.panes[1].tabs[0].text, "a!", "the clone shows the same text")
        XCTAssertTrue(second.panes[1].tabs[0].isClone)
        XCTAssertEqual(second.activeView, 1)
        XCTAssertEqual(second.title, "*new 2")
    }

    // MARK: - The store

    func testATextIsWrittenOnlyWhenItChanged() throws {
        let editor = start()
        type("one", into: editor.document)
        editor.keepUnsaved()
        let text = unsavedFolder.appendingPathComponent(editor.document.unsavedID + ".txt")
        XCTAssertEqual(try String(contentsOf: text, encoding: .utf8), "one")
        try Data("marker".utf8).write(to: text)
        editor.document.restoreViewport(caretPosition: 1, firstVisibleLine: 0)
        editor.keepUnsaved()
        XCTAssertEqual(try String(contentsOf: text, encoding: .utf8), "marker", "only the caret moved")
        type("!", into: editor.document)
        editor.keepUnsaved()
        XCTAssertEqual(try String(contentsOf: text, encoding: .utf8), "one!")
    }

    func testTheTimerLeavesTimeBetweenWrites() throws {
        let editor = start()
        type("one", into: editor.document)
        editor.nextKeep = Date().addingTimeInterval(60)
        editor.keepUnsaved(ifDue: true)
        XCTAssertFalse(FileManager.default.fileExists(atPath: unsavedFolder.path))
        editor.keepUnsaved()
        XCTAssertTrue(FileManager.default.fileExists(atPath: unsavedFolder.path), "leaving the screen does not wait")
    }

    func testAFailedWriteKeepsWhatWasThere() throws {
        let store = UnsavedStore(folder: folder.appendingPathComponent("store"))
        func document(_ id: String) -> UnsavedDocument {
            UnsavedDocument(id: id, path: nil, untitledNumber: 1, encoding: "UTF-8", lineEnding: 2, language: "normal", caretPosition: 0,
                            firstVisibleLine: 0, view: 0, position: 0, isActive: true, hasFocus: true, disk: nil)
        }
        let one = UUID().uuidString
        XCTAssertTrue(store.save([document(one)]) { _ in Data("one".utf8) })
        // Its text's place is taken by a folder, so it can't be written.
        let two = UUID().uuidString
        try FileManager.default.createDirectory(at: store.folder.appendingPathComponent(two + ".txt/x"), withIntermediateDirectories: true)
        XCTAssertFalse(store.save([document(two)]) { _ in Data("two".utf8) })
        XCTAssertEqual(store.load().map(\.text), [Data("one".utf8)])
        XCTAssertTrue(UnsavedStore(folder: folder.appendingPathComponent("none")).load().isEmpty)
    }

    func testAnIndexCannotNameFilesOutsideTheFolder() throws {
        let store = UnsavedStore(folder: folder.appendingPathComponent("store"))
        _ = try file("secret.txt", "secret")
        var document = UnsavedDocument(id: UUID().uuidString, path: nil, untitledNumber: 1, encoding: "UTF-8", lineEnding: 2, language: "normal",
                                       caretPosition: 0, firstVisibleLine: 0, view: 0, position: 0, isActive: true, hasFocus: true, disk: nil)
        XCTAssertTrue(store.save([document]) { _ in Data("x".utf8) })
        document.id = "../secret"
        try JSONEncoder().encode([document]).write(to: store.folder.appendingPathComponent("index.json"))
        XCTAssertTrue(store.load().isEmpty)
    }

    // MARK: - A start that ended while reopening files

    func testAnInterruptedStartAsksAndCanOpenAgain() throws {
        let first = start()
        first.open(try file("a.txt", "a"))
        type("!", into: first.document)
        first.saveSession()
        _ = start(finished: false)  // closed before its files were on screen

        let third = start()
        XCTAssertEqual(names(third), ["new 1"], "nothing is opened before the answer")
        third.saveSession()  // must not overwrite what is still to be opened
        third.keepUnsaved()
        third.askAboutRestoring()
        XCTAssertEqual(asked, ["Open your last files again?"])
        XCTAssertEqual(names(third), ["a.txt"])
        XCTAssertEqual(third.document.text, "a!")
        third.finishRestoring()
        XCTAssertEqual(names(start()), ["a.txt"], "a good start is not asked about")
        XCTAssertEqual(asked.count, 1)
    }

    func testNotOpeningAgainPutsUnsavedTextInFiles() throws {
        let recovered = AppEnvironment.documentsDirectory.appendingPathComponent(EditorViewController.recoveredFolderName)
        try? FileManager.default.removeItem(at: recovered)
        defer { try? FileManager.default.removeItem(at: recovered) }
        let first = start()
        type("precious", into: first.document)
        first.saveSession()
        _ = start(finished: false)
        let third = start()
        answer = 1
        third.askAboutRestoring()
        XCTAssertEqual(names(third), ["new 1"])
        XCTAssertEqual(third.document.text, "")
        XCTAssertEqual(try String(contentsOf: recovered.appendingPathComponent("new 1.txt"), encoding: .utf8), "precious")
        XCTAssertEqual(start().document.text, "", "and it does not come back as well")
        XCTAssertEqual(asked.count, 1)
    }

    // MARK: - Save As

    func testSaveAsKeepsToTheDocumentItWasChosenFor() throws {
        let a = try file("a.txt", "text of a"), b = try file("b.txt", "text of b")
        let editor = start()
        editor.open(a)
        editor.showSaveAsPicker()
        editor.open(b)  // "Open in Inkpad++" from another app while the picker is up
        let target = folder.appendingPathComponent("copy.txt")
        editor.documentPicker(picker, didPickDocumentsAt: [target])
        XCTAssertEqual(try String(contentsOf: target, encoding: .utf8), "text of a")
        XCTAssertEqual(names(editor), ["copy.txt", "b.txt"])
        XCTAssertEqual(errors, [])
    }

    func testSaveAsOfACloneMovesBothViewsToTheNewFile() throws {
        let a = try file("a.txt", "one")
        let editor = start()
        editor.open(a)
        editor.cloneToOtherView()
        type(" two", into: editor.document)
        editor.showSaveAsPicker()
        let target = folder.appendingPathComponent("copy.txt")
        editor.documentPicker(picker, didPickDocumentsAt: [target])
        XCTAssertEqual(names(editor, 0) + names(editor, 1), ["copy.txt", "copy.txt"])
        type(" three", into: editor.document)
        XCTAssertTrue(editor.save())
        XCTAssertEqual(try String(contentsOf: target, encoding: .utf8), "one two three")
        XCTAssertEqual(try String(contentsOf: a, encoding: .utf8), "one", "the old file is left alone")
    }

    func testConvertingInACloneIsSaved() throws {
        let a = try file("a.txt", "one")
        let editor = start()
        editor.open(a)
        editor.cloneToOtherView()
        editor.convert(to: .utf8BOM)
        XCTAssertTrue(editor.save())
        XCTAssertEqual(try Data(contentsOf: a).prefix(3), Data([0xEF, 0xBB, 0xBF]))
    }

    func testSaveAsLeavesNoCopyBehind() throws {
        func exports() throws -> Set<String> {
            Set(try FileManager.default.contentsOfDirectory(atPath: FileManager.default.temporaryDirectory.path).filter { $0.hasPrefix("export-") })
        }
        let before = try exports()
        let editor = start()
        editor.showSaveAsPicker()
        XCTAssertEqual(try exports().subtracting(before).count, 1)
        editor.documentPickerWasCancelled(picker)
        XCTAssertEqual(try exports(), before)

        let old = folder.appendingPathComponent("export-1")
        try FileManager.default.createDirectory(at: old, withIntermediateDirectories: true)
        Document.removeOldExports(in: folder)
        XCTAssertFalse(FileManager.default.fileExists(atPath: old.path))
        XCTAssertTrue(FileManager.default.fileExists(atPath: folder.appendingPathComponent("state").path))
        let mine = try file("mine.txt", "x")
        Document.removeExport(mine)
        XCTAssertTrue(FileManager.default.fileExists(atPath: mine.path), "only its own folders")
    }

    // MARK: - Files received as a copy

    func testACopyFromTheInboxMovesIntoTheAppFolder() throws {
        let inbox = folder.appendingPathComponent("Inbox")
        try FileManager.default.createDirectory(at: inbox, withIntermediateDirectories: true)
        _ = try file("mail.txt", "already here")
        let received = try file("Inbox/mail.txt", "from Mail")
        let editor = start()
        editor.openReceived(received, documents: folder)
        XCTAssertEqual(names(editor), ["mail (2).txt"])
        XCTAssertEqual(editor.document.text, "from Mail")
        XCTAssertFalse(FileManager.default.fileExists(atPath: received.path))
        editor.openReceived(folder.appendingPathComponent("mail.txt"), documents: folder)
        XCTAssertEqual(names(editor), ["mail (2).txt", "mail.txt"], "any other file opens where it is")
    }
}
