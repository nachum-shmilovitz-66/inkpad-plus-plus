import UIKit
import UniformTypeIdentifiers

/// The iOS editor window: the tabs (MAC-101), the active document's editor, the status bar under
/// it, and the File / Language / Encoding commands in the navigation bar and as key commands for
/// a hardware keyboard. The session (the open files, where they were left) is saved as it
/// changes and restored at launch, as upstream does.
final class EditorViewController: UIViewController, ScintillaNotificationProtocol, UIDocumentPickerDelegate {
    /// The two views (MAC-105): the main one, and the other one while it has documents. Each has
    /// its own tabs; the active document is the active tab of the view with the focus.
    let panes = [DocumentPane(), DocumentPane()]
    var activeView = 0
    var tabs: TabList<Document> {
        get { panes[activeView].tabs }
        set { panes[activeView].tabs = newValue }
    }
    var tabStrip: TabStripView { panes[activeView].tabStrip }
    /// The active document; there is always one (closing the last tab opens a new one, as upstream).
    var document: Document { tabs.active! }
    /// Left dock (Folder as Workspace) | the views | right dock (Function List, Document Map).
    let editorArea = UIStackView()
    let panesStack = UIStackView()
    let leftDock = UIStackView()
    let rightDock = UIStackView()
    private(set) lazy var panels = Panels(controller: self)
    /// Synchronize Vertical / Horizontal Scrolling (the shared ScrollSync).
    var scrollSync = ScrollSync()
    var isSyncingScroll = false
    let statusBar = StatusBarView()
    /// Search (MAC-102): the Find / Replace sheet, the Search results panel and the incremental
    /// search bar, the last two docked under the editor.
    private(set) lazy var findPanel = makeFindPanel()
    let searchResults = SearchResultsPanel()
    let incrementalBar = IncrementalSearchBar()
    let bottomDock = UIStackView()
    /// Settings and the Style Configurator (MAC-103).
    private(set) lazy var styleConfigurator = makeStyleConfigurator()
    let preferencesModel = PreferencesModel()
    var observers: [NSObjectProtocol] = []
    private var nextUntitledNumber = 1
    /// Text not saved yet, kept between launches (EditorViewController+Unsaved).
    let unsavedStore: UnsavedStore?
    /// What the store holds; nil until the first look, which clears what an earlier run left.
    var keptUnsaved: [UnsavedDocument]?
    var nextKeep = Date.distantPast
    /// The last run's documents, while the user is asked whether to open them again.
    var pendingRestore: (state: SessionState?, kept: [(document: UnsavedDocument, text: Data)])?
    var isAskingAboutRestoring = false

    /// Where the session is kept; nil keeps none (tests).
    let sessionURL: URL?
    var isRestoring = false
    private var isAskingAboutDisk = false
    private var diskTimer: Timer?

    /// Asks the user a question with buttons; tests replace it. The handler gets the chosen index.
    var asker: (_ title: String, _ message: String, _ buttons: [String], _ handler: @escaping (Int) -> Void) -> Void = { _, _, _, _ in }
    /// Shows an error; tests replace it.
    var errorPresenter: (_ title: String, _ detail: String) -> Void = { _, _ in }
    /// Asks for a name (Save Current Recorded Macro); tests replace it. nil: cancelled.
    var namer: (_ title: String, _ label: String, _ done: @escaping (String?) -> Void) -> Void = { _, _, done in done(nil) }
    /// Every command, its shortcut and its macro name (MAC-104).
    let commands = CommandRegistry()
    /// Begin/End Select's start, and whether it selects a column.
    var beginSelectPosition: Int?
    var beginSelectColumnMode = false
    /// What the document picker would do: tests replace it to pick a URL without UI.
    var pickerPresenter: ((UIDocumentPickerViewController) -> Void)?

    private enum PickerPurpose { case open, saveAs, searchFolder, workspaceFolder }
    private var pickerPurpose: PickerPurpose = .open
    /// The document Save As was chosen for, and the copy the picker moves: another document may be the
    /// active one when the picker returns.
    private var savingAs: (document: Document, copy: URL)?

    init(sessionURL: URL? = nil) {
        self.sessionURL = sessionURL
        unsavedStore = sessionURL.map { UnsavedStore(folder: $0.deletingLastPathComponent().appendingPathComponent("Unsaved")) }
        super.init(nibName: nil, bundle: nil)
        asker = { [weak self] title, message, buttons, handler in self?.presentAlert(title, message, buttons, handler) }
        errorPresenter = { [weak self] title, detail in self?.presentAlert(title, detail, ["OK"]) { _ in } }
        namer = { [weak self] title, label, done in self?.presentNamePrompt(title, label, done) }
        registerCommands()
        add(makeDocument())
    }

    required init?(coder: NSCoder) { fatalError("not used") }

    deinit {
        diskTimer?.invalidate()
        observers.forEach(NotificationCenter.default.removeObserver)
    }

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = .systemBackground
        setUpSearch()
        observeThemeAndPreferences()
        for bar in [editorArea, statusBar, bottomDock] as [UIView] {
            bar.translatesAutoresizingMaskIntoConstraints = false
            view.addSubview(bar)
        }
        setUpViews()
        NSLayoutConstraint.activate([
            editorArea.topAnchor.constraint(equalTo: view.safeAreaLayoutGuide.topAnchor),
            editorArea.leadingAnchor.constraint(equalTo: view.leadingAnchor),
            editorArea.trailingAnchor.constraint(equalTo: view.trailingAnchor),
            editorArea.bottomAnchor.constraint(equalTo: bottomDock.topAnchor),
            statusBar.leadingAnchor.constraint(equalTo: view.leadingAnchor),
            statusBar.trailingAnchor.constraint(equalTo: view.trailingAnchor),
            // The keyboard pushes the status bar (and so the editor's bottom) up.
            statusBar.bottomAnchor.constraint(equalTo: view.keyboardLayoutGuide.topAnchor),
            bottomDock.leadingAnchor.constraint(equalTo: view.leadingAnchor),
            bottomDock.trailingAnchor.constraint(equalTo: view.trailingAnchor),
            bottomDock.bottomAnchor.constraint(equalTo: statusBar.topAnchor),
        ])
        navigationItem.leftBarButtonItems = [
            UIBarButtonItem(image: UIImage(systemName: "doc.badge.plus"), primaryAction: UIAction(title: "New") { [weak self] _ in self?.newDocument() }),
            UIBarButtonItem(image: UIImage(systemName: "folder"), primaryAction: UIAction(title: "Open…") { [weak self] _ in self?.showOpenPicker() },
                            menu: UIMenu(children: [UIDeferredMenuElement.uncached { [weak self] completion in
                                completion(self.map { [$0.makeRecentFilesMenu()] } ?? [])
                            }])),
        ]
        navigationItem.rightBarButtonItems = [
            UIBarButtonItem(image: UIImage(systemName: "ellipsis.circle"), menu: makeMoreMenu()),
            UIBarButtonItem(image: UIImage(systemName: "square.and.arrow.down"), primaryAction: UIAction(title: "Save") { [weak self] _ in self?.save() }),
            UIBarButtonItem(image: UIImage(systemName: "magnifyingglass"), menu: UIMenu(children: [UIDeferredMenuElement.uncached { [weak self] completion in
                completion(self?.makeSearchMenu().children ?? [])
            }])),
        ]
        showActiveDocument()
        restoreLastRun()
        panels.restoreVisibility()
        diskTimer = Timer.scheduledTimer(withTimeInterval: 2, repeats: true) { [weak self] _ in
            self?.finishRestoring()
            self?.keepUnsaved(ifDue: true)
            self?.checkActiveDocumentOnDisk()
        }
    }

    override func viewDidAppear(_ animated: Bool) {
        super.viewDidAppear(animated)
        askAboutRestoring()
    }

    // MARK: - Tabs

    private func makeDocument() -> Document {
        Document(untitledNumber: takeUntitledNumber())
    }

    func takeUntitledNumber() -> Int {
        defer { nextUntitledNumber += 1 }
        return nextUntitledNumber
    }

    /// A kept "new N" is back: later new documents are numbered after it.
    func reserveUntitledNumber(_ number: Int) { nextUntitledNumber = max(nextUntitledNumber, number + 1) }

    /// Adds `document` as a tab of `view` (the focused view by default) and makes it active there.
    func add(_ document: Document, toView view: Int? = nil) {
        document.onChange = { [weak self, weak document] in
            guard let self, let document else { return }
            if document === self.tabs.active { self.refresh() } else { self.refreshTabs() }
        }
        document.relay.handler = { [weak self, weak document] note in
            guard let self, let document else { return }
            self.notification(note, from: document)
        }
        document.view.delegate = document.relay
        if let view { activeView = view }
        tabs.append(document)
        commands.recorder.attach(document.view)  // a tab opened while recording records too
    }

    /// Puts each view's active editor on screen in place of the one shown.
    func showActiveDocument() {
        guard isViewLoaded else { return }
        for pane in panes { pane.showActive() }
        updateViewsLayout()
        incrementalBar.resetCount()
        refresh()
    }

    func select(_ index: Int) {
        guard tabs.items.indices.contains(index) else { return }
        let wasEditing = document.view.isFirstResponder
        tabs.select(index)
        showActiveDocument()
        if wasEditing { document.view.focus() }
        checkActiveDocumentOnDisk()
        saveSession()
    }

    func selectNextTab() { tabs.selectNext(); showActiveDocument(); saveSession() }
    func selectPreviousTab() { tabs.selectPrevious(); showActiveDocument(); saveSession() }

    func moveTab(from source: Int, to destination: Int) {
        tabs.move(from: source, to: destination)
        refreshTabs()
        saveSession()
    }

    @discardableResult
    func newDocument() -> Document {
        let document = makeDocument()
        add(document)
        showActiveDocument()
        return document
    }

    /// Opens `url` in a tab of its own (the active one when it is an untouched "new N", as
    /// upstream), or shows the tab that already has it.
    @discardableResult
    func open(_ url: URL) -> Document? {
        let target = url.standardizedFileURL
        if let index = tabs.firstIndex(where: { $0.fileURL?.standardizedFileURL == target }) {
            select(index)
            return tabs[index]
        }
        if let shown = allDocuments.first(where: { $0.fileURL?.standardizedFileURL == target }) {
            focus(shown)  // the other view has it
            return shown
        }
        let reused = tabs.active?.isPristineUntitled == true ? tabs.active : nil
        let opened = reused ?? makeDocument()
        do {
            try opened.load(url)
        } catch {
            if reused == nil { opened.close() }
            errorPresenter("Cannot open \(url.lastPathComponent).", error.localizedDescription)
            return nil
        }
        if reused == nil { add(opened) }
        showActiveDocument()
        saveSession()
        return opened
    }

    /// Closes `document`'s tab once its unsaved changes are saved or discarded; `then` learns
    /// whether it closed.
    func close(_ document: Document, force: Bool = false, then: @escaping (Bool) -> Void = { _ in }) {
        guard locate(document) != nil else { then(true); return }
        let finish = { [weak self] in
            guard let self, let (view, index) = self.locate(document) else { then(true); return }
            self.panes[view].tabs.remove(at: index)
            document.view.removeFromSuperview()
            document.close()  // a twin in the other view keeps the document
            if self.panes[view].tabs.isEmpty { self.activeView = 1 - view }
            self.normalizeViews()
            if self.allDocuments.isEmpty { self.add(self.makeDocument()) }
            self.showActiveDocument()
            self.saveSession()
            then(true)
        }
        // The other view's twin keeps the document: closing one of the two asks nothing.
        if force || document.twin != nil { finish(); return }
        if document !== tabs.active { focus(document) }
        confirmDiscard(document) { proceed in proceed ? finish() : then(false) }
    }

    /// Closes each of `documents` in turn, stopping at the first the user keeps (Cancel).
    func close(_ documents: [Document], then: @escaping () -> Void = {}) {
        guard let first = documents.first else { then(); return }
        close(first) { [weak self] closed in
            guard closed else { then(); return }
            self?.close(Array(documents.dropFirst()), then: then)
        }
    }

    func closeAll() { close(allDocuments) }
    func closeOthers(than keep: Document) { close(tabs.items.filter { $0 !== keep }) }

    // MARK: - Saving

    /// Saves `target` (the active document by default) to its file; a new document goes into the
    /// app's own folder in Files. False when it could not be saved.
    @discardableResult
    func save(_ target: Document? = nil) -> Bool {
        let shown = target ?? self.document
        let document = shown.isClone ? (shown.twin ?? shown) : shown  // the original owns saving
        if document.isTable {  // never into the Parquet file itself (#23)
            showSaveAsPicker(document)
            return false
        }
        defer { document.twin?.adoptDocumentState(from: document) }
        do {
            if document.fileURL == nil {
                try FileManager.default.createDirectory(at: AppEnvironment.documentsDirectory, withIntermediateDirectories: true)
                try document.write(to: document.suggestedNewFileURL())
                saveSession()
            } else {
                try document.save()
            }
            return true
        } catch {
            errorPresenter("Cannot save \(document.displayName).", error.localizedDescription)
            return false
        }
    }

    func saveAll() {
        for document in openDocuments where document.isModified { save(document) }
    }

    /// Calls `decide` with true once `document`'s unsaved changes are saved or discarded, false
    /// when the user cancels.
    func confirmDiscard(_ document: Document, decide: @escaping (Bool) -> Void) {
        guard document.isModified else { decide(true); return }
        asker("Save changes to \"\(document.displayName)\"?", "Your changes will be lost if you don't save them.",
              ["Save", "Don't Save", "Cancel"]) { [weak self] choice in
            switch choice {
            case 0: decide(self?.save(document) == true)
            case 1: decide(true)
            default: decide(false)
            }
        }
    }

    // MARK: - Session

    func saveSession() {
        guard let sessionURL, !isRestoring, pendingRestore == nil else { return }
        func entries(_ pane: DocumentPane) -> ([SessionState.Document], Int) {
            var entries: [SessionState.Document] = []
            var active = 0
            for (index, document) in pane.tabs.items.enumerated() {
                guard let entry = document.sessionEntry else { continue }
                if index == pane.tabs.activeIndex { active = entries.count }
                entries.append(entry)
            }
            return (entries, active)
        }
        let (main, mainActive) = entries(panes[0]), (other, otherActive) = entries(panes[1])
        let state = SessionState(documents: main, activeIndex: mainActive, subDocuments: other, subActiveIndex: otherActive,
                                 activeView: other.isEmpty ? 0 : activeView)
        SessionStore.save(state, to: sessionURL)
        FileBookmarks.shared.prune(keeping: Set((main + other).map(\.path) + RecentFilesStore.shared.files.paths
                                                + FileBookmarks.chosenFolders()))
        keepUnsaved()
    }

    /// Reopens a stored session's tabs where they were left, in both views: a document both
    /// views had comes back as a clone in the other view, as upstream's session.
    func restore(_ state: SessionState) {
        isRestoring = true
        defer { isRestoring = false }
        let errorPresenter = self.errorPresenter
        self.errorPresenter = { _, _ in }  // a file gone since last time is skipped, as on the desktop
        defer { self.errorPresenter = errorPresenter }
        var actives: [Document?] = [nil, nil]
        for (view, list, activeIndex) in [(0, state.documents, state.activeIndex), (1, state.subDocuments, state.subActiveIndex)] {
            for (index, entry) in list.enumerated() {
                let url = FileBookmarks.shared.url(forPath: entry.path)
                var opened: Document?
                if view == 1, let original = panes[0].tabs.items.first(where: { $0.fileURL?.standardizedFileURL.path == url.standardizedFileURL.path }) {
                    opened = clone(original, toView: 1)
                } else {
                    activeView = view
                    opened = open(url)
                }
                guard let opened else { continue }
                if let name = entry.language, let info = LanguageCatalog.shared.language(named: name) { opened.setLanguage(info) }
                opened.restoreViewport(caretPosition: entry.caretPosition, firstVisibleLine: entry.firstVisibleLine)
                if index == activeIndex { actives[view] = opened }
            }
        }
        normalizeViews()
        for document in actives.compactMap({ $0 }) {
            guard let (view, index) = locate(document) else { continue }
            panes[view].tabs.select(index)
        }
        activeView = state.activeView == 1 && !panes[1].tabs.isEmpty ? 1 : 0
        showActiveDocument()
    }

    // MARK: - File Status Auto-Detection (MAC-20's shared policy)

    func checkActiveDocumentOnDisk() {
        guard !isAskingAboutDisk, FileStatusPreferences.isEnabled, let shown = tabs.active,
              case let document = shown.isClone ? (shown.twin ?? shown) : shown,  // the original watches the file
              let url = document.fileURL else { return }
        // Where Files shows the file, rather than its sandbox path.
        let path = Self.folderName(of: url) + "/" + url.lastPathComponent
        switch document.checkDisk(updateSilently: FileStatusPreferences.updateSilently) {
        case .none:
            break
        case .reloadSilently:
            reload(document)
        case .ask(let prompt):
            isAskingAboutDisk = true
            let texts = prompt.texts(path: path)
            asker(texts.title, texts.message, [texts.yes, texts.no]) { [weak self] choice in
                guard let self else { return }
                self.isAskingAboutDisk = false
                switch (prompt, choice == 0) {
                case (.reload, true): self.reload(document)
                case (.reload, false): break
                case (.keepDeleted, true): document.keepDeleted()
                case (.keepDeleted, false): self.close(document, force: true)
                }
            }
        }
    }

    private func reload(_ document: Document) {
        do { try document.reload() } catch {
            errorPresenter("Cannot reload \(document.displayName).", error.localizedDescription)
        }
        document.twin?.adoptDocumentState(from: document)
    }

    // MARK: - Pickers

    func showOpenPicker() {
        pickerPurpose = .open
        let picker = UIDocumentPickerViewController(forOpeningContentTypes: [.item], asCopy: false)
        picker.allowsMultipleSelection = true
        presentPicker(picker)
    }

    func showSaveAsPicker(_ target: Document? = nil) {
        let document = target ?? self.document
        do {
            let copy = try document.exportCopy()
            pickerPurpose = .saveAs
            savingAs = (document, copy)
            let picker = UIDocumentPickerViewController(forExporting: [copy], asCopy: false)
            presentPicker(picker)
        } catch {
            errorPresenter("Cannot save \(document.displayName).", error.localizedDescription)
        }
    }

    /// File › Open Folder as Workspace…: a folder chosen in Files joins the workspace.
    func showWorkspaceFolderPicker() {
        pickerPurpose = .workspaceFolder
        let picker = UIDocumentPickerViewController(forOpeningContentTypes: [.folder])
        picker.allowsMultipleSelection = true
        presentPicker(picker)
    }

    /// Find in Files' folder, chosen in Files.
    func showFolderPicker() {
        pickerPurpose = .searchFolder
        presentPicker(UIDocumentPickerViewController(forOpeningContentTypes: [.folder]))
    }

    private func presentPicker(_ picker: UIDocumentPickerViewController) {
        picker.delegate = self
        if let pickerPresenter { pickerPresenter(picker); return }
        (presentedViewController ?? self).present(picker, animated: true)
    }

    func documentPicker(_ controller: UIDocumentPickerViewController, didPickDocumentsAt urls: [URL]) {
        switch pickerPurpose {
        case .open:
            for url in urls { open(url) }
        case .searchFolder:
            if let url = urls.first { findPanel.useDirectory(url) }
        case .workspaceFolder:
            panels.workspace.model.add(urls)
            panels.setVisible(.workspace, true)
        case .saveAs:
            // The exported copy is now at `url`: the document follows it there.
            guard let url = urls.first, let (shown, copy) = savingAs else { return }
            savingAs = nil
            Document.removeExport(copy)
            let document = shown.isClone ? (shown.twin ?? shown) : shown  // the original owns saving
            defer { document.twin?.adoptDocumentState(from: document) }
            do {
                try document.write(to: url)
                saveSession()
            } catch {
                errorPresenter("Cannot save \(url.lastPathComponent).", error.localizedDescription)
            }
        }
    }

    func documentPickerWasCancelled(_ controller: UIDocumentPickerViewController) {
        if let copy = savingAs?.copy { Document.removeExport(copy) }
        savingAs = nil
    }

    // MARK: - Menus

    private func makeMoreMenu() -> UIMenu {
        UIMenu(children: [
            UIMenu(options: .displayInline, children: [
                UIAction(title: "Save As…", image: UIImage(systemName: "square.and.arrow.down.on.square")) { [weak self] _ in self?.showSaveAsPicker() },
                UIAction(title: "Save All", image: UIImage(systemName: "square.and.arrow.down.on.square.fill")) { [weak self] _ in self?.saveAll() },
                UIAction(title: "Share…", image: UIImage(systemName: "square.and.arrow.up")) { [weak self] _ in self?.share() },
                UIAction(title: "Open Folder as Workspace…", image: UIImage(systemName: "folder.badge.plus")) { [weak self] _ in
                    self?.showWorkspaceFolderPicker()
                },
            ]),
            UIDeferredMenuElement.uncached { [weak self] completion in
                completion(self.map { [$0.makeRecentFilesMenu(), $0.makeLanguageMenu(), $0.makeEncodingMenu(),
                                       $0.makeLineEndingMenu(), $0.makeReadOnlyAction()] } ?? [])
            },
            UIDeferredMenuElement.uncached { [weak self] completion in
                completion(self.map { [$0.makeEditMenu(), $0.makeViewMenu(), $0.makeMacroMenu(), $0.makeSettingsMenu(),
                                       $0.makeHelpMenu()] } ?? [])
            },
            UIMenu(options: .displayInline, children: [
                UIAction(title: "Close", image: UIImage(systemName: "xmark")) { [weak self] _ in
                    guard let self else { return }
                    self.close(self.document)
                },
                UIAction(title: "Close All", image: UIImage(systemName: "xmark.square")) { [weak self] _ in self?.closeAll() },
            ]),
        ])
    }

    func makeRecentFilesMenu() -> UIMenu {
        let urls = RecentFilesStore.shared.files.urls
        var children: [UIMenuElement] = urls.map { url in
            UIAction(title: url.lastPathComponent,
                     subtitle: Self.folderName(of: URL(fileURLWithPath: FileBookmarks.rebased(url.path)))) { [weak self] _ in
                let path = url.standardizedFileURL.path
                let target = FileBookmarks.shared.url(forPath: path)
                if self?.open(target) != nil, target.standardizedFileURL.path != path {
                    RecentFilesStore.shared.remove(url)  // the entry for the app's old container
                }
            }
        }
        if !urls.isEmpty {
            children.append(UIMenu(options: .displayInline, children: [
                UIAction(title: "Empty Recent Files List", attributes: .destructive) { _ in RecentFilesStore.shared.clear() },
            ]))
        }
        return UIMenu(title: "Recent Files", image: UIImage(systemName: "clock"), children: children.isEmpty
                      ? [UIAction(title: "No Recent Files", attributes: .disabled) { _ in }] : children)
    }

    /// Where a file is, as Files names it: the folder's name, or the app's own folder by the
    /// app's name (On My iPhone › Inkpad++), rather than a sandbox path.
    static func folderName(of url: URL, documents: URL = AppEnvironment.documentsDirectory) -> String {
        let folder = url.deletingLastPathComponent().standardizedFileURL
        let home = documents.standardizedFileURL
        if folder.path == home.path { return AppName.display }
        if folder.path.hasPrefix(home.path + "/") { return AppName.display + "/" + folder.path.dropFirst(home.path.count + 1) }
        if folder.path.hasSuffix("/Mobile Documents/com~apple~CloudDocs") { return "iCloud Drive" }
        return folder.lastPathComponent
    }

    func makeTabMenu(_ index: Int, in pane: DocumentPane? = nil) -> UIMenu? {
        let pane = pane ?? panes[activeView]
        guard pane.tabs.items.indices.contains(index) else { return nil }
        let target = pane.tabs[index]
        var items: [UIMenuElement] = [
            UIAction(title: "Close", image: UIImage(systemName: "xmark")) { [weak self] _ in self?.close(target) },
            UIAction(title: "Close All but This") { [weak self] _ in self?.closeOthers(than: target) },
            UIAction(title: "Close All to the Left") { [weak self] _ in
                guard let self, let i = self.tabs.firstIndex(where: { $0 === target }) else { return }
                self.close(Array(self.tabs.items[..<i]))
            },
            UIAction(title: "Close All to the Right") { [weak self] _ in
                guard let self, let i = self.tabs.firstIndex(where: { $0 === target }) else { return }
                self.close(Array(self.tabs.items[(i + 1)...]))
            },
            UIAction(title: "Save", image: UIImage(systemName: "square.and.arrow.down")) { [weak self] _ in self?.save(target) },
            UIMenu(options: .displayInline, children: [
                UIAction(title: "Move to Other View", image: UIImage(systemName: "rectangle.righthalf.inset.filled.arrow.right")) { [weak self] _ in
                    self?.focus(target)
                    self?.moveToOtherView()
                },
                UIAction(title: "Clone to Other View", image: UIImage(systemName: "rectangle.split.2x1")) { [weak self] _ in
                    self?.focus(target)
                    self?.cloneToOtherView()
                },
            ]),
        ]
        if let url = target.fileURL {
            items.append(UIMenu(options: .displayInline, children: [
                UIAction(title: "Copy Full File Path") { _ in AppEnvironment.pasteboard.string = url.path },
                UIAction(title: "Copy File Name") { _ in AppEnvironment.pasteboard.string = url.lastPathComponent },
            ]))
        }
        return UIMenu(children: items)
    }

    func makeLanguageMenu() -> UIMenu {
        let current = document.language.name
        func action(_ title: String, _ language: String) -> UIAction {
            UIAction(title: title, state: language == current ? .on : .off) { [weak self] _ in self?.setLanguage(named: language) }
        }
        var children: [UIMenuElement] = []
        var group: [UIMenuElement] = []
        for entry in languageMenuEntries {
            switch entry {
            case .item(let title, let language): group.append(action(title, language))
            case .submenu(let title, let items): group.append(UIMenu(title: title, children: items.map { action($0.title, $0.language) }))
            case .separator:
                children.append(UIMenu(options: .displayInline, children: group))
                group = []
            }
        }
        children.append(UIMenu(options: .displayInline, children: group))
        return UIMenu(title: "Language", image: UIImage(systemName: "chevron.left.forwardslash.chevron.right"), children: children)
    }

    func setLanguage(named name: String) {
        guard let info = LanguageCatalog.shared.language(named: name) else { return }
        document.setLanguage(info)
        saveSession()
    }

    func makeEncodingMenu() -> UIMenu {
        let current = document.format.encoding
        let conversions = TextEncoding.menuOrder.map { encoding in
            UIAction(title: "Convert to \(encoding.statusName)", state: encoding == current ? .on : .off) { [weak self] _ in
                self?.convert(to: encoding)
            }
        }
        return UIMenu(title: "Encoding", image: UIImage(systemName: "textformat"), children: conversions)
    }

    func convert(to encoding: TextEncoding) {
        do { try document.convertEncoding(to: encoding) } catch {
            errorPresenter("Cannot convert to \(encoding.statusName).",
                           "The document has characters that \(encoding.statusName) cannot represent.")
        }
        document.twin?.adoptDocumentState(from: document)  // whichever view saves uses it
    }

    func makeLineEndingMenu() -> UIMenu {
        let current = document.lineEnding
        return UIMenu(title: "EOL Conversion", image: UIImage(systemName: "return"), children: LineEnding.menuOrder.map { eol in
            UIAction(title: eol.statusName, state: eol == current ? .on : .off) { [weak self] _ in self?.document.convertLineEndings(to: eol) }
        })
    }

    func makeReadOnlyAction() -> UIAction {
        UIAction(title: "Read-Only", image: UIImage(systemName: "lock"), state: document.isReadOnlyByUser ? .on : .off) { [weak self] _ in
            guard let self else { return }
            self.document.isReadOnlyByUser.toggle()
            self.refresh()
        }
    }

    func share() {
        do {
            let url = try document.exportCopy()
            let sheet = UIActivityViewController(activityItems: [url], applicationActivities: nil)
            sheet.completionWithItemsHandler = { _, _, _, _ in Document.removeExport(url) }
            sheet.popoverPresentationController?.barButtonItem = navigationItem.rightBarButtonItems?.first
            present(sheet, animated: true)
        } catch {
            errorPresenter("Cannot share \(document.displayName).", error.localizedDescription)
        }
    }

    // MARK: - Hardware keyboard (upstream's keys, with ⌘ for Ctrl as on the Mac)

    override var keyCommands: [UIKeyCommand]? { registeredKeyCommands }

    @objc func newDocumentCommand() { newDocument().view.focus() }
    @objc func nextTabCommand() { selectNextTab() }
    @objc func previousTabCommand() { selectPreviousTab() }

    // MARK: - Refresh

    func refresh() {
        // "*" while modified, as upstream's title.
        title = (document.isModified ? "*" : "") + document.displayName
        guard isViewLoaded else { return }
        statusBar.show(document)
        statusBar.lineEndingButton.menu = makeLineEndingMenu()
        statusBar.encodingButton.menu = makeEncodingMenu()
        refreshTabs()
        panels.refresh()
    }

    func refreshTabs() {
        guard isViewLoaded else { return }
        let split = !panes[1].tabs.isEmpty
        for (index, pane) in panes.enumerated() {
            pane.tabStrip.show(pane.tabs.items.map { TabStripView.Tab(label: $0.tabLabel, path: $0.fileURL?.path) }, active: pane.tabs.activeIndex)
            pane.tabStrip.alpha = split && index != activeView ? 0.55 : 1  // the view with the focus stands out
        }
    }

    /// The active document's editor (the protocol's sender when there is one view).
    func notification(_ notification: UnsafeMutablePointer<SCNotification>) {
        self.notification(notification, from: document)
    }

    /// A notification from `source`'s editor, in either view.
    func notification(_ notification: UnsafeMutablePointer<SCNotification>, from source: Document) {
        switch Int32(notification.pointee.nmhdr.code) {
        case SCN_FOCUSIN:
            editorDidGainFocus(source)
        case SCN_MODIFIED:
            if Int(notification.pointee.modificationType) & Int(SC_MOD_INSERTTEXT | SC_MOD_DELETETEXT) != 0 { source.isUnsavedTextStale = true }
            if source === document { incrementalBar.resetCount() }
            refresh()
        case SCN_UPDATEUI:
            refresh()
            if source === document { syncScroll() }
        case SCN_SAVEPOINTREACHED, SCN_SAVEPOINTLEFT:
            refresh()
        case SCN_MACRORECORD:
            commands.recorder.scintillaMessage(Int(notification.pointee.message), wParam: Int(notification.pointee.wParam),
                                               lParam: Int(notification.pointee.lParam), eolMode: source.view.send(SCI_GETEOLMODE))
        case SCN_MARGINCLICK where Int(notification.pointee.margin) == Margin.symbol && notification.pointee.modifiers == 0:
            // A tap in the bookmark margin toggles the line's bookmark, as a click does upstream.
            let editor = source.view
            Marker(editor: editor).toggleBookmark(editor.send(SCI_LINEFROMPOSITION, Int(notification.pointee.position)))
        default:
            break
        }
    }

    // MARK: - Alerts

    private func presentAlert(_ title: String, _ message: String, _ buttons: [String], _ handler: @escaping (Int) -> Void) {
        let alert = UIAlertController(title: title, message: message, preferredStyle: .alert)
        for (index, button) in buttons.enumerated() {
            let style: UIAlertAction.Style = button == "Cancel" ? .cancel : button == "Don't Save" ? .destructive : .default
            alert.addAction(UIAlertAction(title: button, style: style) { _ in handler(index) })
        }
        (presentedViewController ?? self).present(alert, animated: true)
    }
}
