import UIKit
import UniformTypeIdentifiers

/// The iOS editor window: the tabs (MAC-101), the active document's editor, the status bar under
/// it, and the File / Language / Encoding commands in the navigation bar and as key commands for
/// a hardware keyboard. The session (the open files, where they were left) is saved as it
/// changes and restored at launch, as upstream does.
final class EditorViewController: UIViewController, ScintillaNotificationProtocol, UIDocumentPickerDelegate {
    private(set) var tabs = TabList<Document>()
    /// The active document; there is always one (closing the last tab opens a new one, as upstream).
    var document: Document { tabs.active! }
    let tabStrip = TabStripView()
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

    /// Where the session is kept; nil keeps none (tests).
    let sessionURL: URL?
    private var isRestoring = false
    private var isAskingAboutDisk = false
    private var diskTimer: Timer?

    /// Asks the user a question with buttons; tests replace it. The handler gets the chosen index.
    var asker: (_ title: String, _ message: String, _ buttons: [String], _ handler: @escaping (Int) -> Void) -> Void = { _, _, _, _ in }
    /// Shows an error; tests replace it.
    var errorPresenter: (_ title: String, _ detail: String) -> Void = { _, _ in }
    /// What the document picker would do: tests replace it to pick a URL without UI.
    var pickerPresenter: ((UIDocumentPickerViewController) -> Void)?

    private enum PickerPurpose { case open, saveAs, searchFolder }
    private var pickerPurpose: PickerPurpose = .open

    init(sessionURL: URL? = nil) {
        self.sessionURL = sessionURL
        super.init(nibName: nil, bundle: nil)
        asker = { [weak self] title, message, buttons, handler in self?.presentAlert(title, message, buttons, handler) }
        errorPresenter = { [weak self] title, detail in self?.presentAlert(title, detail, ["OK"]) { _ in } }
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
        for bar in [tabStrip, statusBar, bottomDock] as [UIView] {
            bar.translatesAutoresizingMaskIntoConstraints = false
            view.addSubview(bar)
        }
        NSLayoutConstraint.activate([
            tabStrip.topAnchor.constraint(equalTo: view.safeAreaLayoutGuide.topAnchor),
            tabStrip.leadingAnchor.constraint(equalTo: view.leadingAnchor),
            tabStrip.trailingAnchor.constraint(equalTo: view.trailingAnchor),
            statusBar.leadingAnchor.constraint(equalTo: view.leadingAnchor),
            statusBar.trailingAnchor.constraint(equalTo: view.trailingAnchor),
            // The keyboard pushes the status bar (and so the editor's bottom) up.
            statusBar.bottomAnchor.constraint(equalTo: view.keyboardLayoutGuide.topAnchor),
            bottomDock.leadingAnchor.constraint(equalTo: view.leadingAnchor),
            bottomDock.trailingAnchor.constraint(equalTo: view.trailingAnchor),
            bottomDock.bottomAnchor.constraint(equalTo: statusBar.topAnchor),
        ])
        tabStrip.onSelect = { [weak self] in self?.select($0) }
        tabStrip.onClose = { [weak self] index in
            guard let self else { return }
            self.close(self.tabs[index])
        }
        tabStrip.onMove = { [weak self] in self?.moveTab(from: $0, to: $1) }
        tabStrip.menuForTab = { [weak self] in self?.makeTabMenu($0) }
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
        if let sessionURL, let state = SessionStore.load(from: sessionURL) { restore(state) }
        diskTimer = Timer.scheduledTimer(withTimeInterval: 2, repeats: true) { [weak self] _ in self?.checkActiveDocumentOnDisk() }
    }

    // MARK: - Tabs

    private func makeDocument() -> Document {
        let document = Document(untitledNumber: nextUntitledNumber)
        nextUntitledNumber += 1
        return document
    }

    private func add(_ document: Document) {
        document.onChange = { [weak self, weak document] in
            guard let self, let document else { return }
            if document === self.tabs.active { self.refresh() } else { self.refreshTabs() }
        }
        tabs.append(document)
    }

    /// Puts the active document's editor on screen in place of the one shown.
    private func showActiveDocument() {
        guard isViewLoaded else { return }
        for case let editor as ScintillaView in view.subviews where editor !== document.view { editor.removeFromSuperview() }
        let editor = document.view
        if editor.superview !== view {
            editor.delegate = self
            editor.translatesAutoresizingMaskIntoConstraints = false
            view.insertSubview(editor, belowSubview: bottomDock)
            NSLayoutConstraint.activate([
                editor.topAnchor.constraint(equalTo: tabStrip.bottomAnchor),
                editor.leadingAnchor.constraint(equalTo: view.leadingAnchor),
                editor.trailingAnchor.constraint(equalTo: view.trailingAnchor),
                editor.bottomAnchor.constraint(equalTo: bottomDock.topAnchor),
            ])
        }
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
        let reused = document.isPristineUntitled ? document : nil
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
        guard let index = tabs.firstIndex(where: { $0 === document }) else { then(true); return }
        let finish = { [weak self] in
            guard let self, let index = self.tabs.firstIndex(where: { $0 === document }) else { then(true); return }
            self.tabs.remove(at: index)
            document.view.removeFromSuperview()
            document.close()
            if self.tabs.isEmpty { self.add(self.makeDocument()) }
            self.showActiveDocument()
            self.saveSession()
            then(true)
        }
        if force { finish(); return }
        if index != tabs.activeIndex { select(index) }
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

    func closeAll() { close(tabs.items) }
    func closeOthers(than keep: Document) { close(tabs.items.filter { $0 !== keep }) }

    // MARK: - Saving

    /// Saves `target` (the active document by default) to its file; a new document goes into the
    /// app's own folder in Files. False when it could not be saved.
    @discardableResult
    func save(_ target: Document? = nil) -> Bool {
        let document = target ?? self.document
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
        for document in tabs.items where document.isModified { save(document) }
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
        guard let sessionURL, !isRestoring else { return }
        var entries: [SessionState.Document] = []
        var active = 0
        for (index, document) in tabs.items.enumerated() {
            guard let entry = document.sessionEntry else { continue }
            if index == tabs.activeIndex { active = entries.count }
            entries.append(entry)
        }
        SessionStore.save(SessionState(documents: entries, activeIndex: active), to: sessionURL)
        FileBookmarks.shared.prune(keeping: Set(entries.map(\.path) + RecentFilesStore.shared.files.paths))
    }

    /// Reopens a stored session's tabs where they were left. A Mac session's other view joins
    /// the tabs, as iOS shows one view.
    func restore(_ state: SessionState) {
        isRestoring = true
        defer { isRestoring = false }
        let errorPresenter = self.errorPresenter
        self.errorPresenter = { _, _ in }  // a file gone since last time is skipped, as on the desktop
        defer { self.errorPresenter = errorPresenter }
        var activeDocument: Document?
        let lists = [(state.documents, state.activeIndex, state.activeView == 0), (state.subDocuments, state.subActiveIndex, state.activeView == 1)]
        for (list, activeIndex, isActiveView) in lists {
            for (index, entry) in list.enumerated() {
                guard let opened = open(FileBookmarks.shared.url(forPath: entry.path)) else { continue }
                if let name = entry.language, let info = LanguageCatalog.shared.language(named: name) { opened.setLanguage(info) }
                opened.restoreViewport(caretPosition: entry.caretPosition, firstVisibleLine: entry.firstVisibleLine)
                if index == activeIndex && (activeDocument == nil || isActiveView) { activeDocument = opened }
            }
        }
        if let activeDocument, let index = tabs.firstIndex(where: { $0 === activeDocument }) {
            tabs.select(index)
            showActiveDocument()
        }
    }

    // MARK: - File Status Auto-Detection (MAC-20's shared policy)

    func checkActiveDocumentOnDisk() {
        guard !isAskingAboutDisk, FileStatusPreferences.isEnabled, let document = tabs.active,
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
    }

    // MARK: - Pickers

    func showOpenPicker() {
        pickerPurpose = .open
        let picker = UIDocumentPickerViewController(forOpeningContentTypes: [.item], asCopy: false)
        picker.allowsMultipleSelection = true
        presentPicker(picker)
    }

    func showSaveAsPicker() {
        do {
            pickerPurpose = .saveAs
            let picker = UIDocumentPickerViewController(forExporting: [try document.exportCopy()], asCopy: false)
            presentPicker(picker)
        } catch {
            errorPresenter("Cannot save \(document.displayName).", error.localizedDescription)
        }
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
        case .saveAs:
            // The exported copy is now at `url`: the document follows it there.
            guard let url = urls.first else { return }
            do {
                try document.write(to: url)
                saveSession()
            } catch {
                errorPresenter("Cannot save \(url.lastPathComponent).", error.localizedDescription)
            }
        }
    }

    // MARK: - Menus

    private func makeMoreMenu() -> UIMenu {
        UIMenu(children: [
            UIMenu(options: .displayInline, children: [
                UIAction(title: "Save As…", image: UIImage(systemName: "square.and.arrow.down.on.square")) { [weak self] _ in self?.showSaveAsPicker() },
                UIAction(title: "Save All", image: UIImage(systemName: "square.and.arrow.down.on.square.fill")) { [weak self] _ in self?.saveAll() },
                UIAction(title: "Share…", image: UIImage(systemName: "square.and.arrow.up")) { [weak self] _ in self?.share() },
            ]),
            UIDeferredMenuElement.uncached { [weak self] completion in
                completion(self.map { [$0.makeRecentFilesMenu(), $0.makeLanguageMenu(), $0.makeEncodingMenu(),
                                       $0.makeLineEndingMenu(), $0.makeReadOnlyAction()] } ?? [])
            },
            UIDeferredMenuElement.uncached { [weak self] completion in
                completion(self.map { [$0.makeViewMenu(), $0.makeSettingsMenu()] } ?? [])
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

    func makeTabMenu(_ index: Int) -> UIMenu? {
        guard tabs.items.indices.contains(index) else { return nil }
        let target = tabs[index]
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
    }

    func makeLineEndingMenu() -> UIMenu {
        let current = document.lineEnding
        return UIMenu(title: "EOL Conversion", image: UIImage(systemName: "return"), children: LineEnding.menuOrder.map { eol in
            UIAction(title: eol.statusName, state: eol == current ? .on : .off) { [weak self] _ in self?.document.convertLineEndings(to: eol) }
        })
    }

    private func makeReadOnlyAction() -> UIAction {
        UIAction(title: "Read-Only", image: UIImage(systemName: "lock"), state: document.isReadOnlyByUser ? .on : .off) { [weak self] _ in
            guard let self else { return }
            self.document.isReadOnlyByUser.toggle()
            self.refresh()
        }
    }

    private func share() {
        do {
            let url = try document.exportCopy()
            let sheet = UIActivityViewController(activityItems: [url], applicationActivities: nil)
            sheet.popoverPresentationController?.barButtonItem = navigationItem.rightBarButtonItems?.first
            present(sheet, animated: true)
        } catch {
            errorPresenter("Cannot share \(document.displayName).", error.localizedDescription)
        }
    }

    // MARK: - Hardware keyboard (upstream's keys, with ⌘ for Ctrl as on the Mac)

    override var keyCommands: [UIKeyCommand]? {
        func command(_ title: String, _ input: String, _ modifiers: UIKeyModifierFlags, _ action: Selector) -> UIKeyCommand {
            let command = UIKeyCommand(title: title, action: action, input: input, modifierFlags: modifiers)
            command.wantsPriorityOverSystemBehavior = true
            return command
        }
        return [
            command("New", "n", .command, #selector(newDocumentCommand)),
            command("Open…", "o", .command, #selector(openCommand)),
            command("Save", "s", .command, #selector(saveCommand)),
            command("Save As…", "s", [.command, .shift], #selector(saveAsCommand)),
            command("Save All", "s", [.command, .alternate], #selector(saveAllCommand)),
            command("Close", "w", .command, #selector(closeCommand)),
            command("Close All", "w", [.command, .shift], #selector(closeAllCommand)),
            command("Next Tab", "\t", .control, #selector(nextTabCommand)),
            command("Previous Tab", "\t", [.control, .shift], #selector(previousTabCommand)),
        ] + (searchKeyCommands + viewKeyCommands).map { command($0.title, $0.input, $0.modifiers, $0.action) }
    }

    @objc private func newDocumentCommand() { newDocument().view.focus() }
    @objc private func openCommand() { showOpenPicker() }
    @objc private func saveCommand() { save() }
    @objc private func saveAsCommand() { showSaveAsPicker() }
    @objc private func saveAllCommand() { saveAll() }
    @objc private func closeCommand() { close(document) }
    @objc private func closeAllCommand() { closeAll() }
    @objc private func nextTabCommand() { selectNextTab() }
    @objc private func previousTabCommand() { selectPreviousTab() }

    // MARK: - Refresh

    func refresh() {
        // "*" while modified, as upstream's title.
        title = (document.isModified ? "*" : "") + document.displayName
        guard isViewLoaded else { return }
        statusBar.show(document)
        statusBar.lineEndingButton.menu = makeLineEndingMenu()
        statusBar.encodingButton.menu = makeEncodingMenu()
        refreshTabs()
    }

    func refreshTabs() {
        guard isViewLoaded else { return }
        tabStrip.show(tabs.items.map { TabStripView.Tab(label: $0.tabLabel, path: $0.fileURL?.path) }, active: tabs.activeIndex)
    }

    func notification(_ notification: UnsafeMutablePointer<SCNotification>) {
        switch Int32(notification.pointee.nmhdr.code) {
        case SCN_MODIFIED:
            incrementalBar.resetCount()
            refresh()
        case SCN_UPDATEUI, SCN_SAVEPOINTREACHED, SCN_SAVEPOINTLEFT:
            refresh()
        case SCN_MARGINCLICK where Int(notification.pointee.margin) == Margin.symbol && notification.pointee.modifiers == 0:
            // A tap in the bookmark margin toggles the line's bookmark, as a click does upstream.
            let editor = document.view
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
