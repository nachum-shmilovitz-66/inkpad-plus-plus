import XCTest
@testable import Inkpad

/// Split view on iOS (MAC-105): two views, clones, Move / Clone / Switch, synchronized scrolling.
@MainActor
final class IOSSplitViewTests: XCTestCase {
    private var folder: URL!
    private var editor: EditorViewController!
    private var asked: [String] = []

    override func setUpWithError() throws {
        folder = FileManager.default.temporaryDirectory.appendingPathComponent("Split-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        editor = EditorViewController()
        editor.asker = { [unowned self] title, _, _, handler in asked.append(title); handler(1) }
        editor.errorPresenter = { _, _ in }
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

    private func names(_ view: Int) -> [String] { editor.panes[view].tabs.items.map(\.displayName) }

    func testOneViewUntilADocumentGoesToTheOther() {
        XCTAssertFalse(editor.isOtherViewVisible)
        XCTAssertTrue(editor.panes[1].container.isHidden)
        XCTAssertEqual(editor.panesStack.axis, .vertical, "a narrow window stacks the views")
    }

    func testCloneSharesTheTextAndClosingItAsksNothing() throws {
        editor.open(try file("a.txt", "one"))
        let original = editor.document
        editor.cloneToOtherView()
        XCTAssertEqual(names(0), ["a.txt"])
        XCTAssertEqual(names(1), ["a.txt"])
        XCTAssertEqual(editor.activeView, 1)
        XCTAssertFalse(editor.panes[1].container.isHidden)
        let clone = editor.document
        XCTAssertTrue(clone.isClone)
        XCTAssertTrue(clone.twin === original)
        XCTAssertEqual(editor.openDocuments.count, 1, "a clone is not a document of its own")
        clone.view.send(SCI_APPENDTEXT, 4, string: " two")
        XCTAssertEqual(original.text, "one two")
        XCTAssertTrue(original.isModified)
        editor.cloneToOtherView()
        XCTAssertEqual(editor.activeView, 0, "cloning a cloned document focuses its twin")

        editor.close(clone)
        XCTAssertTrue(asked.isEmpty, "the twin keeps the document: nothing to ask")
        XCTAssertNil(original.twin)
        XCTAssertFalse(editor.isOtherViewVisible)
        XCTAssertTrue(editor.panes[1].container.isHidden)
        XCTAssertEqual(original.text, "one two")
    }

    func testClosingTheOriginalLeavesTheCloneInTheMainView() throws {
        editor.open(try file("a.txt", "one"))
        let original = editor.document
        editor.cloneToOtherView()
        let clone = editor.document
        editor.close(original)
        XCTAssertTrue(asked.isEmpty)
        XCTAssertFalse(clone.isClone, "the one left owns the document")
        XCTAssertEqual(names(0), ["a.txt"])
        XCTAssertTrue(editor.panes[1].tabs.isEmpty)
        XCTAssertEqual(editor.activeView, 0)
        XCTAssertTrue(editor.document === clone)
        clone.view.send(SCI_APPENDTEXT, 1, string: "!")
        XCTAssertTrue(editor.save())
        XCTAssertEqual(try String(contentsOf: folder.appendingPathComponent("a.txt"), encoding: .utf8), "one!")
    }

    func testSavingAClonesSavesTheOriginal() throws {
        let url = try file("a.txt", "one")
        editor.open(url)
        let original = editor.document
        editor.cloneToOtherView()
        editor.document.view.send(SCI_APPENDTEXT, 2, string: "!!")
        XCTAssertTrue(editor.save())
        XCTAssertEqual(try String(contentsOf: url, encoding: .utf8), "one!!")
        XCTAssertFalse(original.isModified)
        XCTAssertFalse(editor.document.isModified)
    }

    func testMoveToOtherViewAndBack() throws {
        editor.open(try file("a.txt", "a"))
        editor.open(try file("b.txt", "b"))
        editor.moveToOtherView()
        XCTAssertEqual(names(0), ["a.txt"])
        XCTAssertEqual(names(1), ["b.txt"])
        XCTAssertEqual(editor.activeView, 1)
        XCTAssertTrue(editor.document.view.isDescendant(of: editor.panes[1].editorHost))
        editor.moveToOtherView()
        XCTAssertEqual(names(0), ["a.txt", "b.txt"])
        XCTAssertFalse(editor.isOtherViewVisible)
        XCTAssertEqual(editor.activeView, 0)
        XCTAssertEqual(editor.title, "b.txt")
        editor.select(0)
        editor.moveToOtherView()
        editor.moveToOtherView()
        XCTAssertEqual(names(0), ["b.txt", "a.txt"])
    }

    func testTheOnlyTabStaysWhereItIs() {
        editor.moveToOtherView()
        XCTAssertEqual(editor.panes[0].tabs.count, 1)
        XCTAssertFalse(editor.isOtherViewVisible)
    }

    func testMovingACloneClosesItAndFocusesItsTwin() throws {
        editor.open(try file("a.txt", "a"))
        let original = editor.document
        editor.cloneToOtherView()
        editor.moveToOtherView()
        XCTAssertTrue(editor.document === original)
        XCTAssertFalse(editor.isOtherViewVisible)
        XCTAssertNil(original.twin)
    }

    func testSwitchOpenAndFocusFollowTheTappedEditor() throws {
        let a = try file("a.txt", "a")
        editor.open(a)
        editor.open(try file("b.txt", "b"))
        editor.moveToOtherView()
        editor.switchToOtherView()
        XCTAssertEqual(editor.activeView, 0)
        XCTAssertEqual(editor.title, "a.txt")
        editor.switchToOtherView()
        XCTAssertEqual(editor.title, "b.txt")
        editor.open(a)
        XCTAssertEqual(editor.activeView, 0, "a file the other view has is focused there")

        var note = SCNotification()
        note.nmhdr.code = UInt32(SCN_FOCUSIN)
        let other = editor.panes[1].tabs.active!
        withUnsafeMutablePointer(to: &note) { editor.notification($0, from: other) }
        XCTAssertEqual(editor.activeView, 1, "tapping the other view's editor gives it the focus")
        XCTAssertEqual(editor.panes[0].tabStrip.alpha, 0.55, accuracy: 0.01)
        XCTAssertEqual(editor.panes[1].tabStrip.alpha, 1)
    }

    func testSwitchWithOneViewBeeps() {
        var beeps = 0
        editor.findPanel.onBeep = { beeps += 1 }
        editor.switchToOtherView()
        XCTAssertEqual(beeps, 1)
    }

    func testTheTabMenuMovesAndClones() throws {
        editor.open(try file("a.txt", "a"))
        let menu = try XCTUnwrap(editor.makeTabMenu(0))
        let titles = menu.children.flatMap { ($0 as? UIMenu)?.children.map(\.title) ?? [$0.title] }
        XCTAssertTrue(titles.contains("Move to Other View"))
        XCTAssertTrue(titles.contains("Clone to Other View"))
    }

    func testSynchronizedScrolling() throws {
        let text = (1...300).map { "line \($0)" }.joined(separator: "\n")
        editor.open(try file("a.txt", text))
        editor.cloneToOtherView()
        let main = editor.panes[0].tabs.active!.view, other = editor.panes[1].tabs.active!.view
        main.send(SCI_SETFIRSTVISIBLELINE, 10)
        other.send(SCI_SETFIRSTVISIBLELINE, 15)
        editor.toggleSyncVerticalScrolling()
        XCTAssertTrue(editor.scrollSync.vertical)
        editor.activate(view: 0)
        main.send(SCI_SETFIRSTVISIBLELINE, 40)
        editor.syncScroll()
        XCTAssertEqual(other.send(SCI_GETFIRSTVISIBLELINE), 45, "the other view keeps its offset")
        editor.toggleSyncVerticalScrolling()
        main.send(SCI_SETFIRSTVISIBLELINE, 0)
        editor.syncScroll()
        XCTAssertEqual(other.send(SCI_GETFIRSTVISIBLELINE), 45)
    }

    func testViewMenuCommandsRunThroughTheRegistry() throws {
        editor.open(try file("a.txt", "a"))
        editor.run("cloneToOtherView:#0")
        XCTAssertTrue(editor.isOtherViewVisible)
        editor.run("switchToOtherView:#0")
        XCTAssertEqual(editor.activeView, 0)
        editor.run("toggleSyncHorizontalScrolling:#0")
        XCTAssertTrue(editor.scrollSync.horizontal)
    }
}

/// The panels on iOS (MAC-105): Function List, Document Map, Folder as Workspace.
@MainActor
final class IOSPanelsTests: XCTestCase {
    private var folder: URL!
    private var editor: EditorViewController!

    override func setUpWithError() throws {
        folder = FileManager.default.temporaryDirectory.appendingPathComponent("Panels-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        editor = EditorViewController()
        editor.errorPresenter = { _, _ in }
        editor.loadViewIfNeeded()
        editor.view.frame = CGRect(x: 0, y: 0, width: 390, height: 844)
        editor.view.layoutIfNeeded()
    }

    override func tearDownWithError() throws {
        for kind in Panels.Kind.allCases { editor.panels.setVisible(kind, false) }
        editor.panels.workspace.model.removeAll()
        try? FileManager.default.removeItem(at: folder)
    }

    private static let source = """
    int alpha(void) {
        return 1;
    }

    static void beta(int x) {
        x++;
    }

    int gamma(int y) { return y; }
    """

    private func openSource() throws {
        let url = folder.appendingPathComponent("code.c")
        try Data(Self.source.utf8).write(to: url)
        editor.open(url)
    }

    func testFunctionListShowsTheFunctionsAndJumps() throws {
        try openSource()
        editor.run("toggleFunctionList:#0")
        XCTAssertTrue(editor.panels.isVisible(.functionList))
        XCTAssertTrue(editor.panels.functionList.dock.isDescendant(of: editor.bottomDock), "under the editor in a narrow window")
        let model = editor.panels.functionList.model
        XCTAssertEqual(model.rows.map(\.title), ["code.c", "alpha(void)", "beta(int x)", "gamma(int y)"])
        XCTAssertEqual(model.rows.map(\.level), [0, 1, 1, 1])
        XCTAssertEqual(editor.panels.functionList.table.numberOfRows(inSection: 0), 4)

        editor.panels.functionList.activate(model.rows[2])
        let view = editor.document.view
        XCTAssertEqual(view.send(SCI_GETCURRENTPOS), (Self.source as NSString).range(of: "beta").location)
        editor.panels.refresh()
        XCTAssertEqual(editor.panels.functionList.table.indexPathForSelectedRow?.row, 2, "the caret's function is marked")
        XCTAssertEqual(model.markedRow(caretLine: 0), 1)
        XCTAssertEqual(model.markedRow(caretLine: 8), 3)

        editor.run("toggleFunctionList:#0")
        XCTAssertFalse(editor.panels.functionList.dock.isDescendant(of: editor.view))
    }

    func testFunctionListFilterSortAndFold() throws {
        try openSource()
        editor.panels.setVisible(.functionList, true)
        let model = editor.panels.functionList.model
        model.filter = "MM"
        XCTAssertEqual(model.rows.map(\.title), ["code.c", "gamma(int y)"], "the filter ignores case")
        model.filter = "zzz"
        XCTAssertTrue(model.hasNoMatch)
        model.filter = ""
        XCTAssertFalse(model.hasNoMatch)
        model.sortAlphabetically = true
        XCTAssertEqual(model.rows.map(\.title), ["code.c", "alpha(void)", "beta(int x)", "gamma(int y)"])
        model.toggleFold(model.rows[0])
        XCTAssertEqual(model.rows.map(\.title), ["code.c"])
        XCTAssertTrue(model.isFolded(model.rows[0]))
        model.toggleFold(model.rows[0])
        XCTAssertEqual(model.rows.count, 4)
    }

    func testFunctionListFollowsTheActiveDocumentAndLanguage() throws {
        try openSource()
        editor.panels.setVisible(.functionList, true)
        editor.newDocument()
        XCTAssertEqual(editor.panels.functionList.model.rows, [], "plain text has no parser")
        editor.select(0)
        XCTAssertEqual(editor.panels.functionList.model.rows.count, 4)
        editor.setLanguage(named: "normal")
        XCTAssertEqual(editor.panels.functionList.model.rows, [])
    }

    func testDocumentMapSharesTheTextAndScrollsTheEditor() throws {
        let text = (1...500).map { "line \($0)" }.joined(separator: "\n")
        let url = folder.appendingPathComponent("long.txt")
        try Data(text.utf8).write(to: url)
        editor.open(url)
        editor.run("toggleDocumentMap:#0")
        let map = editor.panels.documentMap
        XCTAssertTrue(map.dock.isDescendant(of: editor.rightDock))
        XCTAssertFalse(editor.rightDock.isHidden)
        XCTAssertEqual(map.dock.placement, .slim)
        XCTAssertEqual(map.map.send(SCI_GETDOCPOINTER), editor.document.view.send(SCI_GETDOCPOINTER))
        XCTAssertEqual(map.map.send(SCI_GETZOOM), -10)
        XCTAssertTrue(map.editor === editor.document.view)

        map.moveEditor(toMapY: 2000)
        XCTAssertGreaterThan(editor.document.view.send(SCI_GETFIRSTVISIBLELINE), 0)
        XCTAssertGreaterThan(map.bandFrame.height, 0)

        editor.newDocument()
        XCTAssertTrue(map.editor === editor.document.view, "the map follows the active tab")
        editor.panels.setVisible(.documentMap, false)
        XCTAssertNil(map.editor)
        XCTAssertTrue(editor.rightDock.isHidden)
    }

    func testTheViewMenuShowsWhichPanelsAreOpen() throws {
        editor.panels.setVisible(.documentMap, true)
        let menu = editor.makeViewMenu()
        let actions = menu.children.compactMap { $0 as? UIMenu }.flatMap(\.children).compactMap { $0 as? UIAction }
        XCTAssertEqual(actions.first { $0.title == "Document Map" }?.state, .on)
        XCTAssertEqual(actions.first { $0.title == "Function List" }?.state, .off)
    }
}

/// Folder as Workspace's model (MAC-105).
final class IOSWorkspaceModelTests: XCTestCase {
    private var folder: URL!
    private var defaults: UserDefaults!
    private var bookmarks: FileBookmarks!

    override func setUpWithError() throws {
        folder = FileManager.default.temporaryDirectory.appendingPathComponent("Workspace-\(UUID().uuidString)").standardizedFileURL
        let fm = FileManager.default
        try fm.createDirectory(at: folder.appendingPathComponent("src/deep"), withIntermediateDirectories: true)
        try Data("a".utf8).write(to: folder.appendingPathComponent("readme.txt"))
        try Data("b".utf8).write(to: folder.appendingPathComponent("src/main.c"))
        try Data("c".utf8).write(to: folder.appendingPathComponent("src/deep/x.h"))
        try Data("h".utf8).write(to: folder.appendingPathComponent(".hidden"))
        defaults = UserDefaults(suiteName: "app.inkpad.Inkpad.tests.workspace.\(UUID().uuidString)")
        bookmarks = FileBookmarks(store: FileManager.default.temporaryDirectory.appendingPathComponent("bookmarks-\(UUID().uuidString).plist"))
    }

    override func tearDownWithError() throws {
        try? FileManager.default.removeItem(at: folder)
    }

    private func names(_ model: WorkspaceModel) -> [String] { model.rows.map { String(repeating: " ", count: $0.level) + $0.node.name } }

    func testRootsOpenFoldersFirstAndPersist() {
        let model = WorkspaceModel(defaults: defaults, bookmarks: bookmarks)
        model.add([folder])
        model.add([folder])  // once only
        XCTAssertEqual(names(model), [folder.lastPathComponent, " src", " readme.txt"], "folders first; hidden files left out")
        let src = model.rows[1].node
        model.toggle(src)
        XCTAssertTrue(names(model).contains("  main.c"))
        XCTAssertTrue(names(model).contains("  deep"))
        model.toggle(src)
        XCTAssertFalse(names(model).contains("  main.c"))

        let again = WorkspaceModel(defaults: defaults, bookmarks: bookmarks)
        XCTAssertEqual(again.roots.map(\.url.path), [folder.path], "the roots come back after a relaunch")
        again.removeAll()
        XCTAssertTrue(WorkspaceModel(defaults: defaults, bookmarks: bookmarks).roots.isEmpty)
    }

    func testLocateOpensTheFoldersDownToTheFile() throws {
        let model = WorkspaceModel(defaults: defaults, bookmarks: bookmarks)
        model.add([folder])
        let row = try XCTUnwrap(model.locate(folder.appendingPathComponent("src/deep/x.h")))
        XCTAssertEqual(model.rows[row].node.name, "x.h")
        XCTAssertEqual(model.rows[row].level, 3)
        XCTAssertNil(model.locate(URL(fileURLWithPath: "/elsewhere/file.txt")))
        model.collapseAll()
        XCTAssertEqual(model.rows.count, 1)
    }

    func testContextMenus() throws {
        let model = WorkspaceModel(defaults: defaults, bookmarks: bookmarks)
        model.add([folder])
        var copied: [String] = []
        model.copy = { copied.append($0) }
        let root = model.roots[0]
        XCTAssertEqual(model.menuTitles(for: root), ["Remove", "Remove All", "-", "Copy Path", "Copy File Name", "Find in Files…"])
        let file = try XCTUnwrap(model.rows.first { $0.node.name == "readme.txt" }?.node)
        XCTAssertEqual(model.menuTitles(for: file), ["Open", "-", "Copy Path", "Copy File Name"])
        let src = try XCTUnwrap(model.rows.first { $0.node.name == "src" }?.node)
        XCTAssertEqual(model.menuTitles(for: src), ["Copy Path", "Copy File Name", "Find in Files…"])

        let panel = WorkspacePanel(model: model)
        var opened: [URL] = [], searched: [URL] = []
        panel.onOpenFile = { opened.append($0) }
        panel.onFindInFiles = { searched.append($0) }
        panel.perform("Open", on: file)
        panel.perform("Copy File Name", on: file)
        panel.perform("Copy Path", on: src)
        panel.perform("Find in Files…", on: src)
        panel.activate(WorkspaceModel.Row(node: file, level: 1))
        XCTAssertEqual(opened.map(\.lastPathComponent), ["readme.txt", "readme.txt"])
        XCTAssertEqual(copied, ["readme.txt", src.url.path])
        XCTAssertEqual(searched, [src.url])
        panel.perform("Remove", on: root)
        XCTAssertTrue(model.roots.isEmpty)
    }

    func testCurrentFileIsLocatedInThePanel() throws {
        let model = WorkspaceModel(defaults: defaults, bookmarks: bookmarks)
        model.add([folder])
        let panel = WorkspacePanel(model: model)
        panel.currentFile = { [folder] in folder!.appendingPathComponent("src/main.c") }
        XCTAssertTrue(panel.locateCurrentFile())
        XCTAssertEqual(panel.table.numberOfRows(inSection: 0), model.rows.count)
        panel.currentFile = { nil }
        XCTAssertFalse(panel.locateCurrentFile())
    }
}
