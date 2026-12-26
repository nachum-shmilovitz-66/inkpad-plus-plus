import XCTest
@testable import Inkpad

/// Session restore, File Status Auto-Detection and bookmarks on iOS (MAC-101).
@MainActor
final class EditorSessionTests: XCTestCase {
    private var folder: URL!
    private var sessionURL: URL!
    private var asked: [String] = []
    private var answer = 0

    override func setUpWithError() throws {
        folder = FileManager.default.temporaryDirectory.appendingPathComponent("SessionTests-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        sessionURL = folder.appendingPathComponent("session.json")
    }

    override func tearDownWithError() throws {
        try? FileManager.default.removeItem(at: folder)
    }

    private func file(_ name: String, _ text: String) throws -> URL {
        let url = folder.appendingPathComponent(name)
        try Data(text.utf8).write(to: url)
        return url
    }

    private func makeEditor() -> EditorViewController {
        let editor = EditorViewController(sessionURL: sessionURL)
        editor.asker = { [unowned self] title, _, _, handler in asked.append(title); handler(answer) }
        editor.errorPresenter = { _, _ in }
        return editor
    }

    func testSessionReopensTabsLanguageCaretAndActiveTab() throws {
        let a = try file("a.txt", String(repeating: "line\n", count: 200))
        let b = try file("b.c", "int x;\n")
        let first = makeEditor()
        first.loadViewIfNeeded()
        first.open(a)?.restoreViewport(caretPosition: 52, firstVisibleLine: 40)
        first.open(b)
        first.setLanguage(named: "cpp")
        first.select(0)
        first.saveSession()

        let second = makeEditor()
        second.loadViewIfNeeded()
        XCTAssertEqual(second.tabs.items.map(\.displayName), ["a.txt", "b.c"])
        XCTAssertEqual(second.title, "a.txt")
        XCTAssertEqual(second.document.caretPosition, 52)
        XCTAssertEqual(second.tabs[1].language.name, "cpp")
    }

    func testSessionSkipsFilesThatAreGoneAndUntitledTabs() throws {
        let a = try file("a.txt", "a")
        let gone = try file("gone.txt", "g")
        let first = makeEditor()
        first.loadViewIfNeeded()
        first.open(a)
        first.open(gone)
        first.newDocument().view.send(SCI_ADDTEXT, 1, string: "x")
        first.saveSession()
        try FileManager.default.removeItem(at: gone)

        let state = try XCTUnwrap(SessionStore.load(from: sessionURL))
        XCTAssertEqual(state.documents.map { URL(fileURLWithPath: $0.path).lastPathComponent }, ["a.txt", "gone.txt"])
        let second = makeEditor()
        second.loadViewIfNeeded()
        XCTAssertEqual(second.tabs.items.map(\.displayName), ["a.txt", "new 3"], "the unsaved text comes back (UnsavedTests)")
    }

    func testTheOtherViewComesBackFromTheSession() throws {
        let a = try file("a.txt", "a"), b = try file("b.txt", "b")
        let state = SessionState(documents: [.init(path: a.path)], activeIndex: 0,
                                 subDocuments: [.init(path: b.path), .init(path: a.path)], subActiveIndex: 0, activeView: 1)
        SessionStore.save(state, to: sessionURL)
        let editor = makeEditor()
        editor.loadViewIfNeeded()
        XCTAssertEqual(editor.panes[0].tabs.items.map(\.displayName), ["a.txt"])
        XCTAssertEqual(editor.panes[1].tabs.items.map(\.displayName), ["b.txt", "a.txt"])
        XCTAssertTrue(editor.panes[1].tabs[1].isClone, "a document in both views is a clone in the other view")
        XCTAssertEqual(editor.activeView, 1)
        XCTAssertEqual(editor.title, "b.txt", "the view that had the focus")
        XCTAssertFalse(editor.panes[1].container.isHidden)

        editor.saveSession()
        let saved = try XCTUnwrap(SessionStore.load(from: sessionURL))
        XCTAssertEqual(saved.subDocuments.map { URL(fileURLWithPath: $0.path).lastPathComponent }, ["b.txt", "a.txt"])
        XCTAssertEqual(saved.activeView, 1)
    }

    func testChangedFileReloadsAfterAsking() throws {
        let url = try file("a.txt", "old")
        let editor = makeEditor()
        editor.loadViewIfNeeded()
        editor.open(url)
        try Data("new text".utf8).write(to: url)
        answer = 0  // Reload
        editor.checkActiveDocumentOnDisk()
        XCTAssertEqual(asked, ["\"a.txt\" was modified by another program"])
        XCTAssertEqual(editor.document.text, "new text")
        editor.checkActiveDocumentOnDisk()
        XCTAssertEqual(asked.count, 1, "one change is reported once")
    }

    func testDeletedFileCanBeKeptAsUnsaved() throws {
        let url = try file("a.txt", "keep me")
        let editor = makeEditor()
        editor.loadViewIfNeeded()
        editor.open(url)
        try FileManager.default.removeItem(at: url)
        answer = 0  // Keep
        editor.checkActiveDocumentOnDisk()
        XCTAssertTrue(editor.document.isModified)
        XCTAssertEqual(editor.title, "*a.txt")
        XCTAssertTrue(editor.save())
        XCTAssertEqual(try String(contentsOf: url, encoding: .utf8), "keep me")
        XCTAssertFalse(editor.document.isModified)
    }

    func testDeletedFileCanBeClosed() throws {
        let url = try file("a.txt", "x")
        let editor = makeEditor()
        editor.loadViewIfNeeded()
        editor.open(url)
        try FileManager.default.removeItem(at: url)
        answer = 1  // Close
        editor.checkActiveDocumentOnDisk()
        XCTAssertNil(editor.document.fileURL)
    }

    func testOwnSaveIsNotAnExternalChange() throws {
        let url = try file("a.txt", "x")
        let editor = makeEditor()
        editor.loadViewIfNeeded()
        editor.open(url)
        editor.document.view.send(SCI_ADDTEXT, 1, string: "y")
        editor.save()
        editor.checkActiveDocumentOnDisk()
        XCTAssertTrue(asked.isEmpty)
    }
}

@MainActor
final class RecentFilesMenuTests: XCTestCase {
    func testFolderNamesReadAsFilesShowsThem() {
        let docs = URL(fileURLWithPath: "/c/Documents")
        XCTAssertEqual(EditorViewController.folderName(of: URL(fileURLWithPath: "/c/Documents/a.txt"), documents: docs), AppName.display)
        XCTAssertEqual(EditorViewController.folderName(of: URL(fileURLWithPath: "/c/Documents/src/a.txt"), documents: docs), AppName.display + "/src")
        XCTAssertEqual(EditorViewController.folderName(of: URL(fileURLWithPath: "/m/Mobile Documents/com~apple~CloudDocs/a.txt"), documents: docs), "iCloud Drive")
        XCTAssertEqual(EditorViewController.folderName(of: URL(fileURLWithPath: "/p/Notes/a.txt"), documents: docs), "Notes")
    }
}

/// Security-scoped bookmarks keyed by path (MAC-101).
final class FileBookmarksTests: XCTestCase {
    private var store: URL!

    override func setUp() {
        store = FileManager.default.temporaryDirectory.appendingPathComponent("bookmarks-\(UUID().uuidString).plist")
    }

    override func tearDown() {
        try? FileManager.default.removeItem(at: store)
    }

    private func make() -> FileBookmarks {
        let bookmarks = FileBookmarks(store: store)
        bookmarks.makeBookmark = { Data($0.path.utf8) }
        bookmarks.resolveBookmark = { (URL(fileURLWithPath: "/resolved" + String(decoding: $0, as: UTF8.self)), false) }
        return bookmarks
    }

    func testRememberedPathResolvesThroughItsBookmarkAndPersists() {
        make().remember(URL(fileURLWithPath: "/files/a.txt"))
        let again = make()
        XCTAssertEqual(again.url(forPath: "/files/a.txt").path, "/resolved/files/a.txt")
        XCTAssertEqual(again.url(forPath: "/files/other.txt").path, "/files/other.txt", "no bookmark: the plain path")
    }

    func testStaleBookmarkIsRefreshed() {
        let bookmarks = make()
        bookmarks.remember(URL(fileURLWithPath: "/a"))
        bookmarks.resolveBookmark = { _ in (URL(fileURLWithPath: "/moved/a"), true) }
        _ = bookmarks.url(forPath: "/a")
        XCTAssertEqual(bookmarks.entries.first?.bookmark, Data("/moved/a".utf8))
    }

    func testCapacityAndPrune() {
        let bookmarks = make()
        for i in 0..<(FileBookmarks.capacity + 5) { bookmarks.remember(URL(fileURLWithPath: "/f\(i)")) }
        XCTAssertEqual(bookmarks.entries.count, FileBookmarks.capacity)
        XCTAssertEqual(bookmarks.entries.first?.path, "/f5", "the oldest go first")
        bookmarks.prune(keeping: ["/f7", "/f9"])
        XCTAssertEqual(bookmarks.entries.map(\.path), ["/f7", "/f9"])
        bookmarks.forget("/f7")
        XCTAssertEqual(make().entries.map(\.path), ["/f9"])
    }

    func testPathsIntoAnOldContainerMoveToTheCurrentOne() {
        let home = "/var/mobile/Containers/Data/Application/B6C9C21E-4F20-4177-85B8-F4DB378A5155"
        let old = "/private/var/mobile/Containers/Data/Application/1307C0F2-47D6-432F-940D-9E7D6429C826/Documents/a b.c"
        let own: Set = ["1307C0F2-47D6-432F-940D-9E7D6429C826", "B6C9C21E-4F20-4177-85B8-F4DB378A5155"]
        XCTAssertEqual(FileBookmarks.rebased(old, home: home, own: own), home + "/Documents/a b.c")
        XCTAssertEqual(FileBookmarks.rebased(old, home: home, own: ["B6C9C21E-4F20-4177-85B8-F4DB378A5155"]), old,
                       "another app's container is not the app's own (#17)")
        XCTAssertEqual(FileBookmarks.rebased("/Users/x/Documents/a.c", home: home, own: own), "/Users/x/Documents/a.c", "not a container path")
        XCTAssertEqual(FileBookmarks.rebased("/x/Data/Application/not-a-uuid/a", home: home, own: own), "/x/Data/Application/not-a-uuid/a")
    }

    func testTheAppRemembersItsContainers() throws {
        let defaults = try XCTUnwrap(UserDefaults(suiteName: "app.inkpad.Inkpad.tests.containers.\(UUID().uuidString)"))
        let a = "1307C0F2-47D6-432F-940D-9E7D6429C826", b = "B6C9C21E-4F20-4177-85B8-F4DB378A5155"
        XCTAssertEqual(FileBookmarks.recordContainer(home: "/var/mobile/Containers/Data/Application/\(a)", in: defaults), [a])
        XCTAssertEqual(FileBookmarks.recordContainer(home: "/var/mobile/Containers/Data/Application/\(b)", in: defaults), [a, b])
        XCTAssertEqual(FileBookmarks.recordContainer(home: "/Users/x", in: defaults), [a, b])
    }

    func testPruneKeepsTheFoldersTheUserChose() throws {
        let bookmarks = make()
        bookmarks.remember(URL(fileURLWithPath: "/f1"))
        bookmarks.remember(URL(fileURLWithPath: "/chosen", isDirectory: true))
        bookmarks.prune(keeping: [])
        XCTAssertEqual(bookmarks.entries.map(\.path), ["/chosen"], "a folder chosen in this run stays")
        let later = make()
        later.prune(keeping: [])
        XCTAssertTrue(later.entries.isEmpty, "and goes later when nothing names it")

        let defaults = try XCTUnwrap(UserDefaults(suiteName: "app.inkpad.Inkpad.tests.folders.\(UUID().uuidString)"))
        defaults.set(["/work"], forKey: WorkspaceModel.rootsKey)
        defaults.set(["/search"], forKey: FindReplaceCore.directoryHistoryKey)
        XCTAssertEqual(FileBookmarks.chosenFolders(in: defaults), ["/work", "/search"])
    }

    func testRealBookmarkRoundTripsInTheSandbox() throws {
        let file = FileManager.default.temporaryDirectory.appendingPathComponent("real-\(UUID().uuidString).txt")
        try Data("x".utf8).write(to: file)
        defer { try? FileManager.default.removeItem(at: file) }
        let bookmarks = FileBookmarks(store: store)
        bookmarks.remember(file)
        XCTAssertEqual(bookmarks.url(forPath: file.standardizedFileURL.path).standardizedFileURL.resolvingSymlinksInPath(),
                       file.standardizedFileURL.resolvingSymlinksInPath())
    }
}
