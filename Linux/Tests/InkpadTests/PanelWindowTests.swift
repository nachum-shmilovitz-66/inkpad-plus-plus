@testable import Inkpad
import XCTest

/// Linux L6 (MAC-96): the docked panels on real GTK widgets.
class PanelWindowTestCase: WindowTestCase {
    override func setUpWithError() throws {
        for key in [WorkspaceView.rootsKey, MainWindow.workspaceVisibleKey] { AppEnvironment.defaults.removeObject(forKey: key) }
        try super.setUpWithError()
    }

    override func tearDownWithError() throws {
        for key in [WorkspaceView.rootsKey, MainWindow.workspaceVisibleKey] { AppEnvironment.defaults.removeObject(forKey: key) }
        try super.tearDownWithError()
    }
}

final class FunctionListWindowTests: PanelWindowTestCase {
    let python = "def alpha():\n    pass\n\ndef beta():\n    return 1\n\ndef gamma():\n    pass\n"

    func testTheMenuShowsThePanelWithTheFunctions() throws {
        let document = try XCTUnwrap(window.open(try file("code.py", python)))
        XCTAssertFalse(window.isFunctionListVisible)
        XCTAssertTrue(window.perform("toggleFunctionList:"))
        XCTAssertTrue(window.isFunctionListVisible)
        XCTAssertTrue(isVisible(window.panels.rightDock))
        let outline = window.panels.functionList.tree.outline
        XCTAssertEqual(outline.first, "code.py")
        XCTAssertEqual(outline.dropFirst().map { $0.trimmingCharacters(in: .whitespaces) }, ["alpha()", "beta()", "gamma()"])
        XCTAssertTrue(window.panels.functionList.parsedEditor === document.view)
        window.perform("toggleFunctionList:")
        XCTAssertFalse(window.isFunctionListVisible)
        XCTAssertFalse(isVisible(window.panels.rightDock))
    }

    func testTheCaretsFunctionIsSelectedAndAJumpCentresIt() throws {
        let document = try XCTUnwrap(window.open(try file("code.py", python)))
        window.setFunctionListVisible(true)
        document.view.send(SCI_GOTOLINE, 4)  // inside beta
        window.refreshPanels()
        XCTAssertEqual(window.panels.functionList.selectedTitle, "beta()")
        document.view.send(SCI_GOTOLINE, 0)
        window.refreshPanels()
        XCTAssertEqual(window.panels.functionList.selectedTitle, "alpha()")

        let gamma = (python as NSString).range(of: "gamma()").location
        window.jumpToFunction(gamma)
        XCTAssertEqual(document.view.send(SCI_GETCURRENTPOS), gamma)
    }

    func testFilteringAndSorting() throws {
        try XCTUnwrap(window.open(try file("code.py", "def zeta():\n    pass\n\ndef alpha():\n    pass\n\ndef beta():\n    pass\n")))
        window.setFunctionListVisible(true)
        let list = window.panels.functionList
        XCTAssertEqual(list.tree.outline.dropFirst().map { $0.trimmingCharacters(in: .whitespaces) }, ["zeta()", "alpha()", "beta()"])
        list.sortAlphabetically = true
        XCTAssertEqual(list.tree.outline.dropFirst().map { $0.trimmingCharacters(in: .whitespaces) }, ["alpha()", "beta()", "zeta()"])
        list.sortAlphabetically = false
        setEntryText(list.searchField, "et")
        drainMainLoop()
        XCTAssertEqual(list.tree.outline.dropFirst().map { $0.trimmingCharacters(in: .whitespaces) }, ["zeta()", "beta()"])
        setEntryText(list.searchField, "nothing")
        drainMainLoop()
        XCTAssertEqual(list.tree.outline, ["code.py"])
        XCTAssertNotEqual(gtk_style_context_has_class(gtk_widget_get_style_context(list.searchField), "error"), 0)
    }

    func testSwitchingTabsAndSavingReparse() throws {
        let first = try XCTUnwrap(window.open(try file("one.py", "def one():\n    pass\n")))
        let second = try XCTUnwrap(window.open(try file("two.py", "def two():\n    pass\n")))
        window.setFunctionListVisible(true)
        XCTAssertTrue(window.panels.functionList.tree.outline.contains { $0.contains("two") })
        window.select(window.documents.firstIndex(where: { $0 === first })!)
        XCTAssertTrue(window.panels.functionList.tree.outline.contains { $0.contains("one") })
        window.select(window.documents.firstIndex(where: { $0 === second })!)
        second.view.setUTF8Bytes(Data("def two():\n    pass\n\ndef three():\n    pass\n".utf8))
        XCTAssertTrue(window.save(second))
        XCTAssertTrue(window.panels.functionList.tree.outline.contains { $0.contains("three") })
    }

    func testALanguageWithoutAParserShowsNothing() throws {
        try XCTUnwrap(window.open(try file("notes.txt", "plain text\n")))
        window.setFunctionListVisible(true)
        XCTAssertEqual(window.panels.functionList.tree.outline, [])
    }
}

final class DocumentMapWindowTests: PanelWindowTestCase {
    func testTheMapSharesTheDocumentZoomedOutAndFollows() throws {
        let text = (1...400).map { "line \($0)" }.joined(separator: "\n")
        let document = try XCTUnwrap(window.open(try file("long.txt", text)))
        XCTAssertTrue(window.perform("toggleDocumentMap:"))
        XCTAssertTrue(window.isDocumentMapVisible)
        let map = window.panels.documentMap
        XCTAssertEqual(map.map.send(SCI_GETDOCPOINTER), document.view.send(SCI_GETDOCPOINTER))
        XCTAssertEqual(map.map.send(SCI_GETZOOM), -10)
        XCTAssertTrue(map.editor === document.view)

        let other = window.newDocument()
        window.refreshPanels()
        XCTAssertEqual(map.map.send(SCI_GETDOCPOINTER), other.view.send(SCI_GETDOCPOINTER))
        window.select(window.documents.firstIndex(where: { $0 === document })!)
        XCTAssertEqual(map.map.send(SCI_GETDOCPOINTER), document.view.send(SCI_GETDOCPOINTER))

        window.perform("toggleDocumentMap:")
        XCTAssertFalse(window.isDocumentMapVisible)
        XCTAssertNil(map.editor)
    }

    func testClickingAndScrollingTheMapMoveTheEditor() throws {
        let text = (1...2000).map { "line \($0)" }.joined(separator: "\n")
        let document = try XCTUnwrap(window.open(try file("long.txt", text)))
        gtk_widget_show_all(window.window)
        window.setDocumentMapVisible(true)
        drainMainLoop()
        let map = window.panels.documentMap
        let lineHeight = Double(map.map.send(SCI_TEXTHEIGHT, 0))
        map.moveEditor(toMapY: lineHeight * 1000)
        XCTAssertGreaterThan(document.view.send(SCI_GETFIRSTVISIBLELINE), 100)
        let before = document.view.send(SCI_GETFIRSTVISIBLELINE)
        map.scrollEditor(by: -1)
        XCTAssertEqual(document.view.send(SCI_GETFIRSTVISIBLELINE), before + 3)
        map.scrollEditor(by: 1)
        XCTAssertEqual(document.view.send(SCI_GETFIRSTVISIBLELINE), before)
        XCTAssertGreaterThan(map.band.height, 0)
    }
}

final class WorkspaceWindowTests: PanelWindowTestCase {
    func makeTree() throws -> URL {
        let root = dir.appendingPathComponent("project")
        try file("project/src/main.swift", "print(1)\n")
        try file("project/src/util.swift", "\n")
        try file("project/README.md", "# x\n")
        try file("project/.hidden", "x\n")
        return root
    }

    func testFoldersAreAddedOnceListedLazilyAndRemembered() throws {
        let root = try makeTree()
        XCTAssertFalse(window.isWorkspaceVisible)
        window.addWorkspaceFolders([root])
        window.addWorkspaceFolders([root])
        XCTAssertTrue(window.isWorkspaceVisible)
        XCTAssertTrue(isVisible(window.panels.leftDock))
        let workspace = window.panels.workspace
        XCTAssertEqual(workspace.roots.count, 1)
        XCTAssertEqual(workspace.tree.outline, ["project", "  src", "    …", "  README.md"])
        XCTAssertEqual(AppEnvironment.defaults.stringArray(forKey: WorkspaceView.rootsKey), [root.standardizedFileURL.path])
        XCTAssertTrue(AppEnvironment.defaults.bool(forKey: MainWindow.workspaceVisibleKey))

        // A new window reads the roots back and shows the panel again.
        let again = WorkspaceView()
        XCTAssertEqual(again.roots.map(\.url.path), [root.standardizedFileURL.path])

        workspace.expandAll()
        XCTAssertEqual(workspace.tree.outline, ["project", "  src", "    main.swift", "    util.swift", "  README.md"])

        workspace.remove(try XCTUnwrap(workspace.roots.first))
        XCTAssertEqual(workspace.tree.outline, [])
        XCTAssertEqual(AppEnvironment.defaults.stringArray(forKey: WorkspaceView.rootsKey), [])
    }

    func testLocateOpenAndTheContextMenus() throws {
        let root = try makeTree()
        window.addWorkspaceFolders([root])
        let workspace = window.panels.workspace
        let main = root.appendingPathComponent("src/main.swift")
        try XCTUnwrap(window.open(main))
        XCTAssertTrue(workspace.locateCurrentFile())
        XCTAssertEqual(workspace.selectedNode?.url.standardizedFileURL, main.standardizedFileURL)

        let rootNode = try XCTUnwrap(workspace.roots.first)
        let src = try XCTUnwrap(rootNode.children.first { $0.name == "src" })
        let readme = try XCTUnwrap(rootNode.children.first { $0.name == "README.md" })
        XCTAssertEqual(workspace.menuTitles(for: rootNode).first, "Remove")
        XCTAssertTrue(workspace.menuTitles(for: src).contains("Find in Files…"))
        XCTAssertEqual(workspace.menuTitles(for: readme).prefix(2), ["Open", "Open with Default App"])

        var launched: [(String, [String])] = []
        workspace.launch = { program, arguments, _ in
            launched.append((program, arguments))
            return true
        }
        workspace.perform("Open with Default App", on: readme)
        XCTAssertEqual(launched.first?.0, "xdg-open")
        XCTAssertEqual(launched.first?.1, [readme.url.path])

        let count = window.documents.count
        workspace.perform("Open", on: readme)
        XCTAssertEqual(window.documents.count, count + 1)
        XCTAssertEqual(window.activeDocument?.fileURL?.standardizedFileURL, readme.url.standardizedFileURL)

        workspace.perform("Find in Files…", on: src)
        XCTAssertEqual(window.findDialog.directory, src.url.path)
        gtk_widget_hide(window.findDialog.window)

        workspace.perform("Remove All", on: rootNode)
        XCTAssertTrue(workspace.roots.isEmpty)
    }

    func testTheViewMenuTicksThePanels() throws {
        window.perform("toggleWorkspace:")
        XCTAssertTrue(window.isWorkspaceVisible)
        var checks: [String: Bool] = [:]
        window.syncPanelChecks { checks[$0] = $1 }
        XCTAssertEqual(checks["toggleWorkspace:#0"], true)
        XCTAssertEqual(checks["toggleFunctionList:#0"], false)
        window.panels.workspaceDock.onClose?()
        XCTAssertFalse(window.isWorkspaceVisible)
        XCTAssertFalse(AppEnvironment.defaults.bool(forKey: MainWindow.workspaceVisibleKey))
    }
}
