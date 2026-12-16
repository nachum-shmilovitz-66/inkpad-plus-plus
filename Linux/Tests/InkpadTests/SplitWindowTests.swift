@testable import Inkpad
import XCTest

/// Linux L6 (MAC-96): upstream's two views on real GTK widgets, the Mac's MAC-47 cases.
final class SplitWindowTests: WindowTestCase {
    private func cloned(_ name: String, _ text: String = "hello") throws -> (Document, Document) {
        let original = try XCTUnwrap(window.open(try file(name, text)))
        window.cloneToOtherView()
        let clone = try XCTUnwrap(window.activeDocument)
        return (original, clone)
    }

    func testACloneIsASecondViewOfTheSameDocument() throws {
        let (original, clone) = try cloned("a.txt")
        XCTAssertFalse(original === clone)
        XCTAssertTrue(clone.isClone)
        XCTAssertTrue(original.twin === clone && clone.twin === original)
        XCTAssertEqual(window.activeView, 1)
        XCTAssertTrue(window.isOtherViewVisible)
        XCTAssertTrue(isVisible(window.panes[1].notebook))
        XCTAssertEqual(clone.view.send(SCI_GETDOCPOINTER), original.view.send(SCI_GETDOCPOINTER))
        XCTAssertEqual(clone.fileURL, original.fileURL)
        clone.view.send(SCI_DOCUMENTEND)
        clone.view.send(SCI_ADDTEXT, 1, pointer: "!")
        XCTAssertEqual(original.text, "hello!")
        XCTAssertTrue(original.isModified)
        XCTAssertEqual(window.tabLabelText(original), original.tabLabel)
        XCTAssertEqual(window.tabLabelText(clone), original.tabLabel)
        XCTAssertEqual(window.openDocuments.count, 1, "a clone counts as one document")
        XCTAssertEqual(window.allDocuments.count, 2)
    }

    func testCloningAgainFocusesTheExistingClone() throws {
        let (original, clone) = try cloned("a.txt")
        window.focus(original)
        window.cloneToOtherView()
        XCTAssertTrue(window.activeDocument === clone)
        XCTAssertEqual(window.allDocuments.count, 2)
    }

    func testSavingFromTheCloneWritesTheDocument() throws {
        let (original, clone) = try cloned("a.txt")
        clone.view.send(SCI_SETTEXT, 0, pointer: "changed")
        XCTAssertTrue(window.save(clone))
        XCTAssertEqual(try String(contentsOf: try XCTUnwrap(original.fileURL), encoding: .utf8), "changed")
        XCTAssertFalse(original.isModified)
        XCTAssertFalse(clone.isModified)
        XCTAssertEqual(window.tabLabelText(clone), clone.tabLabel)
        XCTAssertFalse(window.tabLabelText(clone).hasPrefix("•"))

        // Save As from the clone: both views follow the new path.
        let moved = dir.appendingPathComponent("b.txt")
        chosenFile = moved
        XCTAssertTrue(window.saveAs(clone))
        XCTAssertEqual(original.fileURL?.lastPathComponent, "b.txt")
        XCTAssertEqual(clone.fileURL?.lastPathComponent, "b.txt")
    }

    func testClosingTheCloneAsksNothingAndHidesTheEmptyView() throws {
        let (original, clone) = try cloned("a.txt")
        clone.view.send(SCI_SETTEXT, 0, pointer: "edited")
        XCTAssertTrue(window.close(clone))
        XCTAssertEqual(questions, [])
        XCTAssertFalse(window.isOtherViewVisible)
        XCTAssertFalse(isVisible(window.panes[1].notebook))
        XCTAssertEqual(window.activeView, 0)
        XCTAssertNil(original.twin)
        XCTAssertEqual(original.text, "edited")
    }

    func testClosingTheOriginalHandsTheDocumentToTheClone() throws {
        let (original, clone) = try cloned("a.txt")
        clone.view.send(SCI_SETTEXT, 0, pointer: "edited")
        XCTAssertTrue(window.close(original))
        XCTAssertEqual(questions, [])
        XCTAssertFalse(clone.isClone)
        XCTAssertNil(clone.twin)
        XCTAssertEqual(clone.text, "edited")
        XCTAssertEqual(window.activeView, 0, "the main view takes the other view's documents")
        XCTAssertTrue(window.panes[0].documents.items.contains { $0 === clone })
        XCTAssertTrue(window.save(clone))
        XCTAssertEqual(try String(contentsOf: try XCTUnwrap(clone.fileURL), encoding: .utf8), "edited")
    }

    func testMoveToOtherViewAndBack() throws {
        let a = try XCTUnwrap(window.open(try file("a.txt", "hello")))
        let b = try XCTUnwrap(window.open(try file("b.txt", "hello")))
        window.focus(b)
        XCTAssertTrue(window.perform("moveToOtherView:"))
        XCTAssertEqual(window.activeView, 1)
        XCTAssertTrue(window.activeDocument === b)
        XCTAssertEqual(window.panes[0].documents.items.map(\.displayName), ["a.txt"])
        XCTAssertEqual(window.panes[1].documents.items.map(\.displayName), ["b.txt"])
        XCTAssertEqual(gtk_notebook_get_n_pages(gcast(raw(window.panes[1].notebook))), 1)

        window.perform("switchToOtherView:")
        XCTAssertTrue(window.activeDocument === a)
        window.perform("switchToOtherView:")
        XCTAssertTrue(window.activeDocument === b)

        window.perform("moveToOtherView:")
        XCTAssertFalse(window.isOtherViewVisible)
        XCTAssertEqual(window.panes[0].documents.items.map(\.displayName), ["a.txt", "b.txt"])
        XCTAssertEqual(gtk_notebook_get_n_pages(gcast(raw(window.panes[0].notebook))), 2)
    }

    func testMovingTheMainViewsLastDocumentLeavesOneView() throws {
        try XCTUnwrap(window.open(try file("a.txt", "hello")))
        window.moveToOtherView()
        XCTAssertFalse(window.isOtherViewVisible)
        XCTAssertEqual(window.activeView, 0)
        XCTAssertEqual(window.panes[0].documents.items.map(\.displayName), ["a.txt"])
    }

    func testMovingACloneToItsOriginalsViewMergesThem() throws {
        let (original, clone) = try cloned("a.txt")
        window.focus(clone)
        window.moveToOtherView()
        XCTAssertEqual(window.allDocuments.count, 1)
        XCTAssertTrue(window.activeDocument === original)
        XCTAssertNil(original.twin)
        XCTAssertFalse(window.isOtherViewVisible)
    }

    func testSwitchToOtherViewNeedsTwoViews() throws {
        let a = try XCTUnwrap(window.open(try file("a.txt", "hello")))
        window.switchToOtherView()
        XCTAssertEqual(window.activeView, 0)
        XCTAssertTrue(window.activeDocument === a)
    }

    func testTheFocusFollowsTheEditor() throws {
        let (original, clone) = try cloned("a.txt")
        XCTAssertEqual(window.activeView, 1)
        window.editorDidGainFocus(original)
        XCTAssertEqual(window.activeView, 0)
        XCTAssertTrue(window.activeDocument === original)
        window.editorDidGainFocus(clone)
        XCTAssertEqual(window.activeView, 1)
    }

    func testOpeningAFileFocusesTheViewThatHasIt() throws {
        let a = try file("a.txt", "hello")
        try XCTUnwrap(window.open(a))
        try XCTUnwrap(window.open(try file("b.txt", "hello")))
        window.moveToOtherView()
        window.switchToOtherView()
        XCTAssertEqual(window.activeView, 0)
        let b = dir.appendingPathComponent("b.txt")
        let found = window.open(b)
        XCTAssertEqual(window.activeView, 1)
        XCTAssertTrue(window.activeDocument === found)
        XCTAssertEqual(window.allDocuments.count, 2)
    }

    func testTheTabMenuOffersMoveAndClone() throws {
        let document = try XCTUnwrap(window.open(try file("a.txt", "hello")))
        XCTAssertEqual(window.tabMenuTitles(for: document),
                       ["Close", "-", "Move to Other View", "Clone to Other View", "-", "Copy Full File Path", "Copy File Name"])
        XCTAssertEqual(window.tabMenuTitles(for: window.newDocument()), ["Close", "-", "Move to Other View", "Clone to Other View"])
        window.performTabMenu("Clone to Other View", on: document)
        XCTAssertTrue(window.isOtherViewVisible)
        XCTAssertTrue(document.twin != nil)
    }

    func testAMonitoredDocumentIsNotClonedNorAClonedOneMonitored() throws {
        let (original, _) = try cloned("a.txt")
        window.focus(original)
        window.perform("toggleMonitoring:")
        XCTAssertFalse(original.isMonitoring, "a cloned document is not monitored")

        let b = try XCTUnwrap(window.open(try file("b.txt", "hello")))
        try b.startMonitoring()
        window.cloneToOtherView()
        XCTAssertNil(b.twin, "a monitored document is not cloned")
        b.stopMonitoring()
    }

    func testSynchronizeVerticalScrolling() throws {
        let long = (1...500).map { "line \($0)" }.joined(separator: "\n")
        let (original, clone) = try cloned("long.txt", long)
        clone.view.send(SCI_SETFIRSTVISIBLELINE, 10)
        window.perform("toggleSyncVerticalScrolling:")
        XCTAssertTrue(window.scrollSync.vertical)
        XCTAssertEqual(window.scrollSync.lineOffset, 10 - original.view.send(SCI_GETFIRSTVISIBLELINE))
        window.focus(original)
        original.view.send(SCI_SETFIRSTVISIBLELINE, 100)
        window.syncScroll()
        XCTAssertEqual(clone.view.send(SCI_GETFIRSTVISIBLELINE), 100 + window.scrollSync.lineOffset)
        var checks: [String: Bool] = [:]
        window.syncPanelChecks { checks[$0] = $1 }
        XCTAssertEqual(checks["toggleSyncVerticalScrolling:#0"], true)
        window.perform("toggleSyncVerticalScrolling:")
        XCTAssertFalse(window.scrollSync.isOn)
    }

    func testSynchronizeHorizontalScrolling() throws {
        let wide = String(repeating: "x", count: 3000)
        let (original, clone) = try cloned("wide.txt", wide)
        gtk_widget_show_all(window.window)
        drainMainLoop()
        window.perform("toggleSyncHorizontalScrolling:")
        window.focus(original)
        original.view.send(SCI_SETXOFFSET, 200)
        window.syncScroll()
        XCTAssertEqual(clone.view.send(SCI_GETXOFFSET), 200 + window.scrollSync.xOffset)
    }

    func testTheSessionKeepsBothViews() throws {
        let a = try XCTUnwrap(window.open(try file("a.txt", "hello")))
        try XCTUnwrap(window.open(try file("b.txt", "hello")))
        window.moveToOtherView()
        window.focus(a)
        window.cloneToOtherView()
        window.saveSession()
        let state = try XCTUnwrap(SessionStore.load(from: window.sessionURL))
        XCTAssertEqual(state.documents.map { URL(fileURLWithPath: $0.path).lastPathComponent }, ["a.txt"])
        XCTAssertEqual(state.subDocuments.map { URL(fileURLWithPath: $0.path).lastPathComponent }, ["b.txt", "a.txt"])
        XCTAssertEqual(state.activeView, 1)

        let restored = MainWindow()
        restored.sessionURL = dir.appendingPathComponent("restored.json")
        defer { gtk_widget_destroy(restored.findDialog.window); gtk_widget_destroy(restored.window) }
        XCTAssertTrue(restored.restore(state))
        XCTAssertEqual(restored.panes[0].documents.items.map(\.displayName), ["a.txt"])
        XCTAssertEqual(restored.panes[1].documents.items.map(\.displayName), ["b.txt", "a.txt"])
        XCTAssertTrue(restored.panes[1].documents.items[1].isClone)
        XCTAssertEqual(restored.activeView, 1)
        XCTAssertEqual(restored.activeDocument?.displayName, "a.txt")
    }

    func testOnlyTheOtherViewSurvivingStillRestores() throws {
        let gone = dir.appendingPathComponent("gone.txt").path
        let kept = try file("kept.txt", "hello")
        let state = SessionState(documents: [.init(path: gone, caretPosition: 0, firstVisibleLine: 0)], activeIndex: 0,
                                 subDocuments: [.init(path: kept.path, caretPosition: 0, firstVisibleLine: 0)], subActiveIndex: 0,
                                 activeView: 1)
        XCTAssertTrue(window.restore(state))
        XCTAssertEqual(window.panes[0].documents.items.map(\.displayName), ["kept.txt"])
        XCTAssertFalse(window.isOtherViewVisible)
        XCTAssertEqual(window.activeView, 0)
    }
}
