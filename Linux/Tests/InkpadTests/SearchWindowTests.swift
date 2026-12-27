@testable import Inkpad
import XCTest

/// Linux L3 (MAC-93): the Find / Replace dialog, the Search results panel, incremental search,
/// Go To and the Search menu, with real GTK widgets.
final class FindDialogTests: WindowTestCase {
    private var dialog: FindReplaceDialog { window.findDialog }

    func testFindNextWrapsAndReportsAsUpstream() {
        document("one two one")
        dialog.findText = "one"
        dialog.findNext()
        XCTAssertEqual(selection(), 0..<3)
        dialog.findNext()
        XCTAssertEqual(selection(), 8..<11)
        dialog.findNext()
        XCTAssertEqual(selection(), 0..<3, "wrapped")
        XCTAssertEqual(dialog.status, SearchMessages.endReached)
        XCTAssertEqual(dialog.statusText, SearchMessages.endReached.text)
        dialog.findNext(reversed: true)
        XCTAssertEqual(selection(), 8..<11, "Shift+F3 goes back, wrapping")
        dialog.findText = "zzz"
        dialog.findNext()
        XCTAssertEqual(dialog.status?.kind, .notFound)
        XCTAssertEqual(dialog.findHistory.items.first, "zzz")
    }

    func testOptionsFollowTheCheckBoxesAndPersist() {
        document("Abc abc")
        setOn(dialog.matchCaseBox, true)
        XCTAssertTrue(dialog.options.matchCase)
        dialog.findText = "abc"
        dialog.findNext()
        XCTAssertEqual(selection(), 4..<7, "Match case skips Abc")
        setOn(dialog.regexRadio, true)
        XCTAssertEqual(dialog.options.mode, .regex)
        XCTAssertFalse(isEnabled(dialog.wholeWordBox), "whole word does not apply to a regex")
        XCTAssertTrue(isEnabled(dialog.dotNewlineBox))
        let again = FindReplaceDialog(parent: nil) { nil }
        XCTAssertEqual(again.options.mode, .regex)
        XCTAssertTrue(again.options.matchCase)
        gtk_widget_destroy(again.window)
    }

    func testReplaceReplaceAllAndCount() {
        document("cat cat cat")
        dialog.findText = "cat"
        dialog.replaceText = "dog"
        dialog.count()
        XCTAssertEqual(dialog.status, SearchMessages.count(3, scope: .entireFile))
        dialog.replace()
        XCTAssertNil(dialog.status, "the first Replace only finds")
        XCTAssertEqual(selection(), 0..<3)
        dialog.replace()
        XCTAssertEqual(text(), "dog cat cat")
        dialog.replaceAll()
        XCTAssertEqual(text(), "dog dog dog")
        XCTAssertEqual(dialog.status, SearchMessages.replacedAll(2, scope: .entireFile))
    }

    func testExtendedAndRegexModes() {
        document("a\tb\nab")
        setOn(dialog.extendedRadio, true)
        dialog.findText = "a\\tb"
        dialog.findNext()
        XCTAssertEqual(selection(), 0..<3)
        setOn(dialog.regexRadio, true)
        dialog.findText = "a(b"
        dialog.findNext()
        XCTAssertEqual(dialog.status, SearchMessages.invalidRegex)
        dialog.findText = "^ab$"
        dialog.findNext()
        XCTAssertEqual(selectedText(), "ab")
    }

    func testMarkAllBookmarksAndClears() {
        let doc = document("x\ny\nx")
        dialog.setTab(.mark)
        setOn(dialog.bookmarkLineBox, true)
        dialog.findText = "x"
        dialog.markAll()
        XCTAssertEqual(Marker(editor: doc.view).ranges(of: MarkIndicator.findMark).count, 2)
        XCTAssertEqual(doc.bookmarks, [0, 2])
        XCTAssertEqual(dialog.status, SearchMessages.marked(2, scope: .entireFile))
        dialog.clearMarks()
        XCTAssertTrue(Marker(editor: doc.view).ranges(of: MarkIndicator.findMark).isEmpty)
        XCTAssertEqual(doc.bookmarks, [], "Bookmark line clears the bookmarks too")
    }

    func testTabsShowTheirOwnControls() {
        dialog.setTab(.find)
        XCTAssertTrue(isVisible(dialog.button("Count")!))
        XCTAssertFalse(isVisible(dialog.button("Replace")!))
        XCTAssertFalse(isVisible(dialog.replaceField))
        dialog.setTab(.replace)
        XCTAssertTrue(isVisible(dialog.button("Replace All")!))
        XCTAssertTrue(isVisible(dialog.replaceField))
        dialog.setTab(.findInFiles)
        XCTAssertTrue(isVisible(dialog.directoryField))
        XCTAssertTrue(isVisible(dialog.subfoldersBox))
        XCTAssertFalse(isVisible(dialog.wrapBox))
        dialog.setTab(.mark)
        XCTAssertTrue(isVisible(dialog.bookmarkLineBox))
        XCTAssertTrue(isVisible(dialog.button("Mark All")!))
    }

    func testShowSeedsFromTheWordAtTheCaret() {
        let doc = document("hello world")
        doc.view.send(SCI_GOTOPOS, 8)
        dialog.show(.find)
        XCTAssertTrue(dialog.isShown)
        XCTAssertEqual(dialog.findText, "world")
        dialog.close()
        XCTAssertFalse(dialog.isShown)
    }

    func testFindAllGoesToTheResultsPanelAndOpensAHit() throws {
        let url = try file("a.txt", "red green red")
        window.open(url)
        document("blue red")
        dialog.findText = "red"
        dialog.findAll(inOpenedDocuments: true)
        XCTAssertTrue(window.isSearchResultsVisible)
        XCTAssertEqual(window.searchResults.model.blocks.first?.hitCount, 3)
        XCTAssertTrue(window.searchResults.text.hasPrefix("Search \"red\" (3 hits in 2 files of 2 searched)"))
        XCTAssertTrue(window.searchResults.title.contains("3 hits"))
        // Opening the first hit of a.txt selects it in a.txt's tab.
        let line = window.searchResults.lines.firstIndex { if case .hit = $0 { return true } else { return false } }!
        window.searchResults.activate(line: line)
        XCTAssertEqual(window.activeDocument?.fileURL?.lastPathComponent, "a.txt")
        XCTAssertEqual(selection(), 0..<3)
        window.searchResults.step(forward: true)
        XCTAssertEqual(selection(), 10..<13, "F4: the next hit")
        window.setSearchResultsVisible(false)
        XCTAssertFalse(window.isSearchResultsVisible)
    }

    func testReplaceAllInOpenedDocumentsAsksFirst() {
        let a = document("x x")
        let b = window.newDocument()
        b.view.setUTF8Bytes(Data("x".utf8))
        dialog.findText = "x"
        dialog.replaceText = "y"
        var asked = 0
        dialog.confirm = { _, _, _ in asked += 1; return asked > 1 }
        dialog.replaceAllInOpenedDocuments()
        XCTAssertEqual(text(a), "x x", "declined")
        dialog.replaceAllInOpenedDocuments()
        XCTAssertEqual(text(a), "y y")
        XCTAssertEqual(text(b), "y")
        XCTAssertEqual(dialog.status, SearchMessages.replacedInOpenedFiles(3))
    }

    func testFindAndReplaceInFiles() throws {
        try file("one.txt", "alpha beta")
        try file("sub/two.md", "beta beta")
        try file("skip.log", "beta")
        dialog.runsFindInFilesSynchronously = true
        dialog.findText = "beta"
        dialog.directory = dir.path
        dialog.filters = "*.txt *.md"
        dialog.findInFiles(replacing: false)
        let block = try XCTUnwrap(window.searchResults.model.blocks.first)
        XCTAssertEqual(block.hitCount, 3)
        XCTAssertEqual(block.files.count, 2)
        dialog.replaceText = "gamma"
        dialog.confirm = { _, _, _ in true }
        dialog.findInFiles(replacing: true)
        XCTAssertEqual(try String(contentsOf: dir.appendingPathComponent("sub/two.md"), encoding: .utf8), "gamma gamma")
        XCTAssertEqual(try String(contentsOf: dir.appendingPathComponent("skip.log"), encoding: .utf8), "beta", "filtered out")
        XCTAssertEqual(dialog.status, SearchMessages.replacedInFiles(3))
        XCTAssertEqual(dialog.directoryHistory.items.first, dir.path)
    }

    func testFindInFilesWithAMissingFolderDoesNothing() {
        dialog.runsFindInFilesSynchronously = true
        dialog.findText = "x"
        dialog.directory = dir.appendingPathComponent("nope").path
        dialog.findInFiles(replacing: false)
        XCTAssertTrue(window.searchResults.model.blocks.isEmpty)
    }

    func testFindInFilesRunsInTheBackgroundWithProgress() throws {
        for i in 0..<30 { try file("f\(i).txt", "needle \(i)") }
        dialog.findText = "needle"
        dialog.directory = dir.path
        dialog.filters = "*.*"
        dialog.findInFiles(replacing: false)
        let deadline = Date().addingTimeInterval(10)
        while window.searchResults.model.blocks.isEmpty && Date() < deadline { gtk_main_iteration_do(0) }
        XCTAssertEqual(window.searchResults.model.blocks.first?.hitCount, 30)
        XCTAssertNil(dialog.runningJob)
    }

    func testSelectAndFindNextUsesTheWordAtTheCaret() {
        document("foo bar foo")
        dialog.selectAndFindNext(reversed: false)
        XCTAssertEqual(selection(), 8..<11)
        XCTAssertEqual(dialog.findText, "foo")
    }

    /// #21: a search that is given up says so, and nothing is replaced.
    func testASearchThatIsGivenUpSaysSo() {
        let hard = "x x " + String(repeating: "a", count: 60)
        document(hard)
        dialog.setOptions { $0.mode = .regex }
        dialog.findText = "x|(a+)+b"
        dialog.replaceText = "y"
        for operation in [SearchMacroStep.Operation.count, .markAll, .findAllInCurrent, .findAllInOpened] {
            dialog.run(operation)
            XCTAssertEqual(dialog.statusText, SearchMessages.tooComplex.text, "\(operation)")
        }
        dialog.run(.replaceAll)
        XCTAssertEqual(dialog.statusText, SearchMessages.replaceAllTooComplex.text)
        XCTAssertEqual(text(), hard)
    }

    func testCopyMarkedText() {
        document("a1 b a2")
        dialog.setOptions { $0.mode = .regex }
        dialog.findText = "a\\d"
        dialog.markAll()
        dialog.copyMarkedText()
        XCTAssertEqual(Clipboard.text, "a1\na2\n")
    }
}

final class SearchPanelTests: WindowTestCase {
    func testPurgeAndWrapPersistAndTheContextMenu() {
        let defaults = UserDefaults(suiteName: "app.inkpad.Inkpad.tests.linuxresults")!
        defaults.removePersistentDomain(forName: "app.inkpad.Inkpad.tests.linuxresults")
        let panel = SearchResultsPanel(defaults: defaults)
        panel.purgeForEverySearch = true
        panel.wrapLongLines = true
        XCTAssertEqual(panel.pane.send(SCI_GETWRAPMODE), Int(SC_WRAP_WORD))
        let again = SearchResultsPanel(defaults: defaults)
        XCTAssertTrue(again.purgeForEverySearch)
        let block = SearchResultsBlock(header: "Search \"a\" (0 hits in 0 files of 1 searched) [Normal]", files: [], hitCount: 0)
        again.show(block)
        again.show(block)
        XCTAssertEqual(again.model.blocks.count, 1, "purged")
        XCTAssertEqual(again.contextMenuItems().map(\.0).filter { $0 != "-" },
                       ["Fold all", "Unfold all", "Copy Selected Line(s)", "Copy Selected Pathname(s)", "Select all", "Clear all",
                        "Open Selected Pathname(s)", "✓ Word wrap long lines", "✓ Purge for every search"])
        again.clearAll()
        XCTAssertTrue(again.model.blocks.isEmpty)
        defaults.removePersistentDomain(forName: "app.inkpad.Inkpad.tests.linuxresults")
    }

    func testRemoveCurrentLine() {
        document("q q")
        window.findDialog.findText = "q"
        window.findDialog.findAll(inOpenedDocuments: false)
        let panel = window.searchResults
        let line = panel.lines.firstIndex { if case .hit = $0 { return true } else { return false } }!
        let before = panel.lines.count
        XCTAssertTrue(panel.text.contains("Line 1:"))
        panel.pane.send(SCI_GOTOLINE, line)
        panel.removeCurrent()
        XCTAssertLessThan(panel.lines.count, before)
        XCTAssertFalse(panel.text.contains("Line 1:"))
    }
}

final class IncrementalAndGoToTests: WindowTestCase {
    func testIncrementalSearchFindsAsYouTypeAndCounts() {
        document("abc ABC abc")
        let bar = window.incrementalBar
        bar.open()
        XCTAssertTrue(bar.isOpen)
        setOn(bar.countBox, true)
        bar.text = "abc"
        bar.textChanged()
        XCTAssertEqual(selection(), 0..<3)
        XCTAssertEqual(bar.statusText, "1/3")
        setOn(bar.matchCaseBox, true)
        bar.next()
        XCTAssertEqual(selection(), 8..<11, "Match case skips ABC")
        bar.text = "zzz"
        bar.textChanged()
        XCTAssertEqual(bar.statusText, "Phrase not found")
        bar.close()
        XCTAssertFalse(bar.isOpen)
    }

    func testIncrementalSearchStartsWithTheSelection() {
        let doc = document("find me here me")
        doc.view.send(SCI_SETSEL, 5, 7)
        window.incrementalBar.open()
        XCTAssertEqual(window.incrementalBar.text, "me")
        setOn(window.incrementalBar.highlightAllBox, true)
        XCTAssertEqual(Marker(editor: doc.view).ranges(of: MarkIndicator.incremental).count, 2)
        window.incrementalBar.close()
        XCTAssertTrue(Marker(editor: doc.view).ranges(of: MarkIndicator.incremental).isEmpty, "closing clears the highlights")
    }

    func testGoToLineAndOffset() {
        let doc = document("one\ntwo\nthree")
        let goTo = window.goToDialog
        goTo.show()
        XCTAssertEqual(labelText(goTo.currentLabel), "1")
        XCTAssertEqual(labelText(goTo.maximumLabel), "3")
        setEntryText(goTo.targetField, "3")
        goTo.go()
        XCTAssertEqual(doc.view.send(SCI_LINEFROMPOSITION, doc.view.send(SCI_GETCURRENTPOS)), 2)
        XCTAssertFalse(goTo.isShown)
        goTo.show()
        setOn(goTo.offsetRadio, true)
        XCTAssertEqual(goTo.mode, .offset)
        XCTAssertEqual(labelText(goTo.maximumLabel), "12")
        setEntryText(goTo.targetField, "5")
        goTo.go()
        XCTAssertEqual(doc.view.send(SCI_GETCURRENTPOS), 5)
        goTo.show()
        goTo.go()
        XCTAssertTrue(goTo.isShown, "an empty field goes nowhere")
        goTo.dismiss()
    }
}

final class SearchMenuTests: WindowTestCase {
    func testSearchMenuCommandsAndUpstreamKeys() {
        let expected: [(String, Int32, Bool, Bool)] = [  // action, key, control, shift
            ("showFindPanel:", GDK_KEY_f, true, false), ("showReplacePanel:", GDK_KEY_h, true, false),
            ("showFindInFilesPanel:", GDK_KEY_f, true, true), ("findNextMatch:", GDK_KEY_F3, false, false),
            ("findPreviousMatch:", GDK_KEY_F3, false, true), ("showGoTo:", GDK_KEY_g, true, false),
            ("showMarkPanel:", GDK_KEY_m, true, false), ("toggleBookmark:", GDK_KEY_F2, true, false),
            ("nextBookmark:", GDK_KEY_F2, false, false), ("toggleSearchResultsWindow:", GDK_KEY_F7, false, false),
        ]
        for (action, key, control, shift) in expected {
            let command = window.commands[MenuCommand.id(action, 0)]
            XCTAssertEqual(command?.installed?.key, key, action)
            XCTAssertEqual(command?.installed?.control, control, action)
            XCTAssertEqual(command?.installed?.shift, shift, action)
        }
        XCTAssertEqual((0...4).compactMap { window.commands[MenuCommand.id("styleAllOccurrences:", $0)] }.count, 5)
    }

    func testFindNextFromTheMenuUsesTheDialogText() {
        document("ab ab")
        window.findDialog.findText = "ab"
        XCTAssertTrue(window.perform("findNextMatch:"))
        XCTAssertEqual(selection(), 0..<2)
        window.perform("findNextMatch:")
        XCTAssertEqual(selection(), 3..<5)
        window.perform("findPreviousMatch:")
        XCTAssertEqual(selection(), 0..<2)
    }

    func testTokenStylesAndBookmarksFromTheMenu() {
        let doc = document("tok x tok\nline2\nline3")
        window.perform("styleAllOccurrences:", tag: 2)
        XCTAssertEqual(Marker(editor: doc.view).ranges(of: MarkIndicator.styles[2]).count, 2)
        window.perform("copyStyledText:", tag: 2)
        XCTAssertEqual(Clipboard.text, "tok\ntok\n")
        window.perform("clearStyle:", tag: 5)
        XCTAssertTrue(Marker(editor: doc.view).ranges(of: MarkIndicator.styles[2]).isEmpty)
        window.perform("toggleBookmark:")
        doc.view.send(SCI_GOTOLINE, 2)
        window.perform("toggleBookmark:")
        XCTAssertEqual(doc.bookmarks, [0, 2])
        window.perform("previousBookmark:")
        XCTAssertEqual(doc.view.send(SCI_LINEFROMPOSITION, doc.view.send(SCI_GETCURRENTPOS)), 0)
        window.perform("inverseBookmarks:")
        XCTAssertEqual(doc.bookmarks, [1])
        window.perform("removeBookmarkedLines:")
        XCTAssertEqual(text(doc), "tok x tok\nline3")
    }

    func testFindDialogShowsFromTheMenu() {
        document("word")
        window.perform("showReplacePanel:")
        XCTAssertTrue(window.findDialog.isShown)
        XCTAssertEqual(window.findDialog.tab, .replace)
        window.perform("showMarkPanel:")
        XCTAssertEqual(window.findDialog.tab, .mark)
        window.findDialog.close()
    }
}
