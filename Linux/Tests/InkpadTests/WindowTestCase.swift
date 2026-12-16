@testable import Inkpad
import XCTest

/// A Linux window with real GTK widgets for the milestone tests (MAC-93…97): a temporary folder,
/// questions answered by the test, and helpers to type and read text.
class WindowTestCase: XCTestCase {
    static let gtkReady: Bool = gtk_init_check(nil, nil) != 0

    var dir: URL!
    var window: MainWindow!
    var questions: [String] = []
    var answer: (String) -> Int32 = { _ in 0 }
    var chosenFile: URL?

    override func setUpWithError() throws {
        try XCTSkipUnless(Self.gtkReady, "GTK has no display")
        dir = FileManager.default.temporaryDirectory.appendingPathComponent("inkpad-window-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        for key in ["FindOptions", "FindHistory", "ReplaceHistory", "FindInFilesFilterHistory", "FindInFilesDirectoryHistory",
                    "SearchResultsWordWrap", "SearchResultsPurge"] {
            AppEnvironment.defaults.removeObject(forKey: key)
        }
        window = MainWindow()
        window.sessionURL = dir.appendingPathComponent("session.json")
        window.asker = { [unowned self] text, _, _, _ in
            self.questions.append(text)
            return self.answer(text)
        }
        window.fileChooser = { [unowned self] _, _ in self.chosenFile }
    }

    override func tearDownWithError() throws {
        if let window {
            gtk_widget_destroy(window.findDialog.window)
            gtk_widget_destroy(window.window)
        }
        window = nil
        drainMainLoop()
        if let dir { try? FileManager.default.removeItem(at: dir) }
    }

    @discardableResult
    func file(_ name: String, _ text: String) throws -> URL {
        let url = dir.appendingPathComponent(name)
        try FileManager.default.createDirectory(at: url.deletingLastPathComponent(), withIntermediateDirectories: true)
        try Data(text.utf8).write(to: url)
        return url
    }

    /// A new active document holding `text`, caret at the start.
    @discardableResult
    func document(_ text: String) -> Document {
        let document = window.activeDocument?.isPristineUntitled == true ? window.activeDocument! : window.newDocument()
        document.view.setUTF8Bytes(Data(text.utf8))
        document.view.send(SCI_GOTOPOS, 0)
        return document
    }

    func text(_ document: Document? = nil) -> String {
        String(decoding: (document ?? window.activeDocument!).view.utf8Bytes(), as: UTF8.self)
    }

    func selection(_ document: Document? = nil) -> Range<Int> {
        let view = (document ?? window.activeDocument!).view
        return view.send(SCI_GETSELECTIONSTART)..<view.send(SCI_GETSELECTIONEND)
    }

    func selectedText(_ document: Document? = nil) -> String {
        let range = selection(document)
        return String(decoding: (document ?? window.activeDocument!).view.utf8Bytes()[range], as: UTF8.self)
    }
}
