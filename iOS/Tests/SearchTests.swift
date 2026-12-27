import XCTest
@testable import Inkpad

/// Search on iOS (MAC-102): the Find / Replace sheet over the shared FindReplaceCore, Find All and
/// the Search results panel, Find in Files with a chosen folder, Mark, incremental search, the
/// bookmark margin and the Search menu and keys.
@MainActor
final class SearchTests: XCTestCase {
    private var folder: URL!
    private var editor: EditorViewController!
    private var asked: [String] = []
    private var answer = 1
    private var beeps = 0

    override func setUpWithError() throws {
        folder = FileManager.default.temporaryDirectory.appendingPathComponent("SearchTests-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        editor = EditorViewController()
        editor.asker = { [unowned self] title, message, _, handler in asked.append(message); handler(answer) }
        editor.loadViewIfNeeded()
        editor.view.frame = CGRect(x: 0, y: 0, width: 390, height: 844)
        editor.view.layoutIfNeeded()
        editor.findPanel.onBeep = { [unowned self] in beeps += 1 }
        editor.findPanel.setOptions { $0 = SearchOptions() }
        editor.findPanel.runsFindInFilesSynchronously = true
    }

    override func tearDownWithError() throws {
        try? FileManager.default.removeItem(at: folder)
    }

    private var panel: FindReplacePanel { editor.findPanel }

    private func type(_ text: String) {
        editor.document.view.send(SCI_ADDTEXT, text.utf8.count, string: text)
        editor.document.view.send(SCI_GOTOPOS, 0)
    }

    private func selection(_ view: ScintillaView? = nil) -> String {
        let v = view ?? editor.document.view
        let start = v.send(SCI_GETSELECTIONSTART), end = v.send(SCI_GETSELECTIONEND)
        return String(decoding: v.utf8Bytes()[start..<end], as: UTF8.self)
    }

    private func file(_ name: String, _ text: String) throws -> URL {
        let url = folder.appendingPathComponent(name)
        try FileManager.default.createDirectory(at: url.deletingLastPathComponent(), withIntermediateDirectories: true)
        try Data(text.utf8).write(to: url)
        return url
    }

    // MARK: - Find / Replace

    func testFindNextSelectsTheMatchAndWraps() {
        type("alpha beta alpha")
        panel.findText = "alpha"
        panel.findNext()
        XCTAssertEqual(editor.document.view.send(SCI_GETSELECTIONSTART), 0)
        XCTAssertNil(panel.status)
        panel.findNext()
        XCTAssertEqual(editor.document.view.send(SCI_GETSELECTIONSTART), 11)
        panel.findNext()
        XCTAssertEqual(editor.document.view.send(SCI_GETSELECTIONSTART), 0)
        XCTAssertEqual(panel.status, SearchMessages.endReached)
        XCTAssertEqual(panel.statusText, SearchMessages.endReached.text)
        XCTAssertEqual(panel.statusLabel.textColor, .systemGreen)
    }

    func testNotFoundIsRedAndVibrates() {
        type("alpha")
        panel.findText = "gamma"
        panel.findNext()
        XCTAssertTrue(panel.hintLabel.isHidden, "no option limited the search")
        panel.setOptions { $0.matchCase = true }
        panel.findNext()
        XCTAssertEqual(panel.status?.kind, .notFound)
        XCTAssertEqual(panel.statusLabel.textColor, .systemRed)
        XCTAssertEqual(beeps, 2)
        XCTAssertFalse(panel.hintLabel.isHidden, "the hint says which options limited the search")
    }

    func testRegexBackwardIsRefused() {
        type("a1 a2")
        panel.setOptions { $0.mode = .regex }
        panel.findText = "a\\d"
        panel.findNext(reversed: true)
        XCTAssertEqual(panel.status, SearchMessages.regexBackward)
        XCTAssertEqual(panel.modeControl.selectedSegmentIndex, 2)
        XCTAssertFalse(panel.optionButton(\.backward)!.isEnabled)
    }

    func testReplaceAllAndCount() {
        type("one two one two one")
        panel.findText = "one"
        panel.count()
        XCTAssertEqual(panel.statusText, "Count: 3 matches in entire file")
        panel.replaceText = "1"
        panel.replaceAll()
        XCTAssertEqual(editor.document.text, "1 two 1 two 1")
        XCTAssertTrue(panel.statusText.hasPrefix("Replace All: 3 occurrences were replaced"))
        XCTAssertEqual(panel.findHistory.items.first, "one")
        XCTAssertEqual(panel.replaceHistory.items.first, "1")
    }

    func testOptionButtonsChangeTheOptions() {
        let button = panel.optionButton(\.matchCase)!
        button.isSelected = true
        button.sendActions(for: .primaryActionTriggered)
        XCTAssertTrue(panel.options.matchCase)
        panel.setOptions { $0.matchCase = false }
        XCTAssertFalse(button.isSelected, "the button follows the options")
        panel.modeControl.selectedSegmentIndex = 1
        panel.modeControl.sendActions(for: .valueChanged)
        XCTAssertEqual(panel.options.mode, .extended)
    }

    func testTabsShowTheirFieldsOptionsAndCommands() {
        panel.setTab(.find)
        XCTAssertTrue(panel.field(.replace).superview!.isHidden || panel.field(.replace).isHidden)
        XCTAssertNil(panel.commandButtons["Replace All"]!.superview)
        XCTAssertNotNil(panel.commandButtons["Count"]!.superview)
        panel.setTab(.replace)
        XCTAssertFalse(panel.field(.replace).isHidden)
        XCTAssertNotNil(panel.commandButtons["Replace All"]!.superview)
        panel.setTab(.mark)
        XCTAssertFalse(panel.optionButton(\.bookmarkLine)!.isHidden)
        XCTAssertTrue(panel.optionButton(\.backward)!.isHidden)
        XCTAssertNotNil(panel.commandButtons["Mark All"]!.superview)
        panel.setTab(.findInFiles)
        XCTAssertFalse(panel.optionButton(\.inAllSubfolders)!.isHidden)
        XCTAssertTrue(panel.optionButton(\.wrapAround)!.isHidden)
        XCTAssertEqual(panel.tabControl.selectedSegmentIndex, 2)
        XCTAssertFalse(panel.directory.isEmpty, "Find in Files starts in the app's folder")
    }

    func testShowSeedsFromTheWordAtTheCaretAndPresents() {
        var presented: [UIViewController] = []
        panel.presenter = { presented.append($0) }
        type("hello world")
        editor.document.view.send(SCI_GOTOPOS, 8)
        editor.findCommand()
        XCTAssertEqual(panel.findText, "world")
        XCTAssertEqual(presented.count, 1)
        XCTAssertTrue(presented.first === panel.controller)
    }

    func testCommandButtonsRunTheirCommand() {
        type("x x x")
        panel.findText = "x"
        panel.setTab(.find)
        panel.commandButtons["Count"]!.sendActions(for: .primaryActionTriggered)
        XCTAssertEqual(panel.statusText, "Count: 3 matches in entire file")
    }

    func testReturnInFindWhatFindsNext() {
        type("abc abc")
        panel.findText = "abc"
        panel.field(.find).sendActions(for: .editingDidEndOnExit)
        XCTAssertEqual(selection(), "abc")
    }

    // MARK: - Find All and the results panel

    func testFindAllInOpenedDocumentsFillsTheResultsPanelAndOpensAHit() throws {
        editor.open(try file("a.txt", "red\ngreen\nred\n"))
        editor.newDocument()
        type("no match here\nred again")
        panel.findText = "red"
        panel.findAll(inOpenedDocuments: true)
        XCTAssertTrue(editor.isSearchResultsVisible)
        XCTAssertEqual(editor.searchResults.title, "Search results - (3 hits)")
        XCTAssertTrue(editor.searchResults.text.contains("a.txt (2 hits)"))
        XCTAssertTrue(editor.searchResults.text.contains("new 2 (1 hit)"))
        // The first hit of a.txt: its line in the pane is the third (header, file header, hit).
        editor.searchResults.activate(line: 2)
        XCTAssertEqual(editor.document.displayName, "a.txt")
        XCTAssertEqual(selection(), "red")
        XCTAssertEqual(editor.document.view.send(SCI_GETSELECTIONSTART), 0)
    }

    func testResultsPanelKeysAndClose() {
        type("dog\ndog")
        panel.findText = "dog"
        panel.findAll(inOpenedDocuments: false)
        XCTAssertTrue(editor.searchResults.handle(.keyboardDeleteOrBackspace), "Delete removes the line at the caret")
        XCTAssertTrue(editor.searchResults.handle(.keyboardEscape))
        XCTAssertFalse(editor.isSearchResultsVisible)
        XCTAssertFalse(editor.searchResults.handle(.keyboardA))
    }

    func testResultsMenuIsUpstreamsContextMenu() {
        var copied: [String] = []
        editor.searchResults.copy = { copied.append($0) }
        let titles = editor.searchResults.makeMenu().children.flatMap { ($0 as? UIMenu)?.children ?? [] }.compactMap { ($0 as? UIAction)?.title }
        XCTAssertEqual(titles, ["Fold all", "Unfold all", "Copy Selected Line(s)", "Copy Selected Pathname(s)", "Select all",
                                "Clear all", "Open Selected Pathname(s)", "Word wrap long lines", "Purge for every search"])
    }

    func testF4StepsThroughTheResults() {
        type("cat cat")
        panel.findText = "cat"
        panel.findAll(inOpenedDocuments: false)
        editor.nextResultCommand()
        XCTAssertEqual(editor.document.view.send(SCI_GETSELECTIONSTART), 0)
        editor.nextResultCommand()
        XCTAssertEqual(editor.document.view.send(SCI_GETSELECTIONSTART), 4)
        editor.previousResultCommand()
        XCTAssertEqual(editor.document.view.send(SCI_GETSELECTIONSTART), 0)
    }

    func testReplaceAllInOpenedDocumentsAsksFirst() throws {
        editor.open(try file("b.txt", "sun sun"))
        panel.findText = "sun"
        panel.replaceText = "moon"
        answer = 0
        panel.replaceAllInOpenedDocuments()
        XCTAssertEqual(asked.count, 1)
        XCTAssertEqual(editor.document.text, "sun sun", "Cancel changes nothing")
        answer = 1
        panel.replaceAllInOpenedDocuments()
        XCTAssertEqual(editor.document.text, "moon moon")
        XCTAssertEqual(panel.statusText, "Replace in Opened Files: 2 occurrences were replaced.")
    }

    // MARK: - Find in Files

    func testFindInFilesSearchesTheChosenFolder() throws {
        _ = try file("src/one.c", "int main;\nmain();\n")
        _ = try file("src/two.h", "void main(void);\n")
        _ = try file("notes.txt", "nothing")
        panel.useDirectory(folder)
        XCTAssertEqual(panel.directory, folder.standardizedFileURL.path)
        panel.filters = "*.c *.h"
        panel.findText = "main"
        panel.findInFiles(replacing: false)
        XCTAssertTrue(editor.isSearchResultsVisible)
        XCTAssertEqual(editor.searchResults.title, "Search results - (3 hits)")
        XCTAssertEqual(panel.filterHistory.items.first, "*.c *.h")
    }

    func testReplaceInFilesAsksAndWrites() throws {
        let url = try file("r.txt", "old old")
        panel.directory = folder.path
        panel.filters = "*.txt"
        panel.findText = "old"
        panel.replaceText = "new"
        answer = 0
        panel.findInFiles(replacing: true)
        XCTAssertEqual(try String(contentsOf: url, encoding: .utf8), "old old")
        XCTAssertTrue(asked.last?.contains("*.txt") == true)
        answer = 1
        panel.findInFiles(replacing: true)
        XCTAssertEqual(try String(contentsOf: url, encoding: .utf8), "new new")
        XCTAssertEqual(panel.statusText, "Replace in Files: 2 occurrences were replaced.")
    }

    func testFindInFilesWithoutAFolderWarns() {
        panel.directory = folder.appendingPathComponent("missing").path
        panel.findText = "x"
        panel.findInFiles(replacing: false)
        XCTAssertEqual(panel.status?.kind, .warning)
        XCTAssertEqual(beeps, 1)
    }

    func testFindInFilesRunsInTheBackground() throws {
        _ = try file("bg.txt", "needle")
        panel.runsFindInFilesSynchronously = false
        panel.directory = folder.path
        panel.filters = "*.*"
        panel.findText = "needle"
        panel.findInFiles(replacing: false)
        let done = expectation(description: "results")
        func check() {
            if editor.isSearchResultsVisible { done.fulfill() } else { DispatchQueue.main.asyncAfter(deadline: .now() + 0.05, execute: check) }
        }
        check()
        wait(for: [done], timeout: 5)
        XCTAssertEqual(editor.searchResults.title, "Search results - (1 hit)")
        XCTAssertNil(panel.runningJob)
    }

    // MARK: - Mark, styles and bookmarks

    func testMarkAllCountsAndBookmarks() {
        type("a\nb a\nc")
        panel.setOptions { $0.bookmarkLine = true }
        panel.findText = "a"
        panel.markAll()
        XCTAssertEqual(panel.statusText, "Mark: 2 matches in entire file")
        XCTAssertEqual(Marker(editor: editor.document.view).bookmarkedLinesText(), "a\nb a\n")
        var copied: String?
        panel.copyToClipboard = { copied = $0 }
        panel.copyMarkedText()
        XCTAssertNotNil(copied)
    }

    /// #21: a search that is given up says so, and nothing is replaced.
    func testASearchThatIsGivenUpSaysSo() {
        let hard = "x x " + String(repeating: "a", count: 60)
        type(hard)
        panel.setOptions { $0.mode = .regex }
        panel.findText = "x|(a+)+b"
        panel.replaceText = "y"
        for operation in [SearchMacroStep.Operation.count, .markAll, .findAllInCurrent, .findAllInOpened] {
            panel.run(operation)
            XCTAssertEqual(panel.statusText, SearchMessages.tooComplex.text, "\(operation)")
        }
        panel.run(.replaceAll)
        XCTAssertEqual(panel.statusText, SearchMessages.replaceAllTooComplex.text)
        XCTAssertEqual(String(decoding: editor.document.view.utf8Bytes(), as: UTF8.self), hard)
    }

    func testTappingTheBookmarkMarginTogglesTheLine() {
        type("one\ntwo\n")
        var note = SCNotification()
        note.nmhdr.code = UInt32(SCN_MARGINCLICK)
        note.margin = Int32(Margin.symbol)
        note.position = editor.document.view.send(SCI_POSITIONFROMLINE, 1)
        withUnsafeMutablePointer(to: &note) { editor.notification($0) }
        XCTAssertTrue(Marker(editor: editor.document.view).hasBookmark(1))
        withUnsafeMutablePointer(to: &note) { editor.notification($0) }
        XCTAssertFalse(Marker(editor: editor.document.view).hasBookmark(1))
    }

    func testBookmarkKeys() {
        type("one\ntwo\nthree\n")
        editor.document.view.send(SCI_GOTOLINE, 2)
        editor.toggleBookmarkCommand()
        editor.document.view.send(SCI_GOTOLINE, 0)
        editor.nextBookmarkCommand()
        XCTAssertEqual(editor.document.view.send(SCI_LINEFROMPOSITION, editor.document.view.send(SCI_GETCURRENTPOS)), 2)
    }

    func testSearchMenuHasUpstreamsCommands() {
        func titles(_ menu: UIMenu) -> [String] {
            menu.children.flatMap { element -> [String] in
                if let sub = element as? UIMenu { return (sub.title.isEmpty ? [] : [sub.title]) + titles(sub) }
                return [(element as? UIAction)?.title].compactMap { $0 }
            }
        }
        let all = titles(editor.makeSearchMenu())
        for title in ["Find…", "Find in Files…", "Find Next", "Find Previous", "Select and Find Next", "Replace…",
                      "Incremental Search", "Search Results Window", "Go To…", "Mark…", "Style All Occurrences of Token",
                      "Jump Down", "Copy Styled Text", "Bookmark", "Toggle Bookmark", "Inverse Bookmark"] {
            XCTAssertTrue(all.contains(title), title)
        }
    }

    func testSearchKeyCommands() {
        let keys = Set((editor.keyCommands ?? []).map { "\($0.modifierFlags.rawValue)-\($0.input ?? "")" })
        let expected: [(String, UIKeyModifierFlags)] = [
            ("f", .command), ("f", [.command, .alternate]), ("f", [.command, .shift]), ("g", .command), ("g", [.command, .shift]),
            ("l", .command), ("i", [.command, .alternate]), (UIKeyCommand.f2, []), (UIKeyCommand.f4, []), (UIKeyCommand.f7, []),
        ]
        for (input, flags) in expected {
            XCTAssertTrue(keys.contains("\(flags.rawValue)-\(input)"), input)
        }
    }

    // MARK: - Incremental search

    func testIncrementalSearchFindsAsYouTypeAndCounts() {
        type("ab ab ab")
        let bar = editor.incrementalBar
        bar.open()
        XCTAssertFalse(bar.isHidden)
        bar.countButton.isSelected = true
        bar.field.text = "ab"
        bar.textChanged()
        XCTAssertEqual(selection(), "ab")
        XCTAssertEqual(bar.statusLabel.text, "1/3")
        bar.next()
        XCTAssertEqual(bar.statusLabel.text, "2/3")
        bar.previous()
        XCTAssertEqual(bar.statusLabel.text, "1/3")
        bar.field.text = "zz"
        bar.textChanged()
        XCTAssertEqual(bar.lastStatus, .notFound)
        XCTAssertEqual(bar.statusLabel.text, "Phrase not found")
        bar.close()
        XCTAssertTrue(bar.isHidden)
    }

    func testIncrementalSearchStartsFromTheSelection() {
        type("find me")
        editor.document.view.send(SCI_SETSEL, 5, 7)
        editor.incrementalBar.open()
        XCTAssertEqual(editor.incrementalBar.field.text, "me")
    }
}
