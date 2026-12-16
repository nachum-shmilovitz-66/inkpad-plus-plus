/// The Linux window (MAC-91, tabs since MAC-92): a menu bar, a notebook of documents and upstream's
/// status bar. Each tab is a `Document`; the tab order and the active tab are a shared `TabList`,
/// the session and the recent files the Mac's own formats. This file is only the GTK around them.
final class MainWindow {
    let window: Widget
    let notebook: Widget
    private(set) var documents = TabList<Document>()
    private var nextUntitledNumber = 1
    let accelerators = gtk_accel_group_new()
    /// Every menu command by "action#tag" (the Mac's selector names, so macros and the Shortcut
    /// Mapper's file are the same on both): its menu item and what it does (MAC-93…95).
    var commands: [String: MenuCommand] = [:]
    /// The documents area above the Search results panel.
    private(set) var resultsSplit: Widget!
    /// Left dock | documents | right dock (MAC-96).
    private(set) var dockSplit: Widget!
    private(set) var rightSplit: Widget!
    private(set) var contentBox: Widget!
    lazy var findDialog: FindReplaceDialog = makeFindDialog()
    lazy var goToDialog = GoToDialog(parent: window) { [weak self] in self?.activeDocument?.view }
    let searchResults = SearchResultsPanel()
    let incrementalBar = IncrementalSearchBar()
    var observers: [NSObjectProtocol] = []
    var viewMenu: Widget?
    var languageMenu: Widget?
    var settingsMenu: Widget?
    var languageItems: [String: Widget] = [:]
    lazy var preferencesWindow = PreferencesWindow(parent: window)
    lazy var styleConfigurator = StyleConfiguratorWindow(parent: window)
    lazy var columnEditor = ColumnEditorDialog(parent: window) { [weak self] in self?.activeDocument?.view }
    lazy var shortcutMapper = ShortcutMapperWindow(main: self)
    var beginSelectPosition: Int?
    var beginSelectColumnMode = false
    var macroMenu: Widget?
    var macroCommandIDs: Set<String> = []
    /// The macro dialogs; tests replace them.
    lazy var askShortcut: (String, Bool, KeyShortcut?) -> (String, KeyShortcut?)? = { [unowned self] name, editable, shortcut in
        runShortcutDialog(parent: self.window, name: name, nameEditable: editable, shortcut: shortcut) { self.conflict(for: $0)?.title }
    }
    lazy var askRunMacro: (Bool, [String]) -> (Int?, Int?)? = { [unowned self] hasRecording, saved in
        runRunMacroDialog(parent: self.window, hasRecording: hasRecording, saved: saved)
    }
    private var statusLabels: [StatusField: Widget] = [:]
    private var tabLabels: [ObjectIdentifier: Widget] = [:]
    private var fileMenu: Widget!
    private var recentItem: Widget!
    /// Suppresses session writes while the session itself is being reopened.
    private var isRestoring = false
    /// A disk-change prompt is up: the poll that runs inside its modal loop must not ask again.
    private var isAskingAboutDisk = false

    enum StatusField: CaseIterable { case language, length, position, lineEnding, encoding, typing }

    /// A modal question returning the chosen button's response id. Tests replace it.
    var asker: (_ text: String, _ detail: String, _ buttons: [(String, Int32)], _ defaultResponse: Int32) -> Int32
    /// The Open / Save As dialog. Tests replace it.
    var fileChooser: (_ save: Bool, _ suggested: URL?) -> URL?
    /// Where the session is written; tests point it at a temporary file.
    var sessionURL = SessionStore.defaultURL

    init() {
        window = gtk_window_new(GTK_WINDOW_TOPLEVEL)
        notebook = gtk_notebook_new()
        asker = { _, _, _, d in d }
        fileChooser = { _, _ in nil }
        asker = { [unowned self] in self.runDialog($0, detail: $1, buttons: $2, default: $3) }
        fileChooser = { [unowned self] in self.runFileChooser(save: $0, suggested: $1) }

        gtk_window_set_default_size(gcast(raw(window)), 1000, 700)
        gtk_window_add_accel_group(gcast(raw(window)), accelerators)
        gtk_notebook_set_scrollable(gcast(raw(notebook)), 1)
        gtk_notebook_set_show_border(gcast(raw(notebook)), 0)

        let box = gtk_box_new(GTK_ORIENTATION_VERTICAL, 0)!
        contentBox = box
        gtk_box_pack_start(gcast(raw(box)), buildMenuBar(), 0, 0, 0)
        // Documents (between the left and right docks) over the Search results panel.
        dockSplit = gtk_paned_new(GTK_ORIENTATION_HORIZONTAL)
        rightSplit = gtk_paned_new(GTK_ORIENTATION_HORIZONTAL)
        gtk_paned_pack1(gcast(raw(rightSplit)), notebook, 1, 0)
        gtk_paned_pack2(gcast(raw(dockSplit)), rightSplit, 1, 0)
        resultsSplit = gtk_paned_new(GTK_ORIENTATION_VERTICAL)
        gtk_paned_pack1(gcast(raw(resultsSplit)), dockSplit, 1, 0)
        gtk_paned_pack2(gcast(raw(resultsSplit)), searchResults.widget, 0, 1)
        gtk_box_pack_start(gcast(raw(box)), resultsSplit, 1, 1, 0)
        gtk_box_pack_start(gcast(raw(box)), incrementalBar.widget, 0, 0, 0)
        gtk_box_pack_start(gcast(raw(box)), buildStatusBar(), 0, 0, 0)
        gtk_container_add(gcast(raw(window)), box)
        setUpSearch()
        observeThemeAndPreferences()

        onEvent(raw(window), "delete-event") { [weak self] in
            guard let self else { return false }
            if self.closeAllForQuit() { gtk_main_quit(); return false }
            return true
        }
        onEventPointer(raw(window), "key-press-event") { [weak self] event in
            guard let self, let event else { return false }
            let key = event.assumingMemoryBound(to: GdkEventKey.self).pointee
            return self.handleKey(keyval: Int32(key.keyval), state: key.state)
        }
        onEvent(raw(window), "focus-in-event") { [weak self] in
            self?.checkActiveDocumentOnDisk()
            return false
        }
        onPageSignal(raw(notebook), "switch-page") { [weak self] _, number in
            guard let self, number < self.documents.count else { return }
            self.documents.select(number)
            self.refresh()
            self.checkActiveDocumentOnDisk()
            self.saveSession()
        }
        onPageSignal(raw(notebook), "page-reordered") { [weak self] child, number in
            guard let self, let from = self.documents.firstIndex(where: { raw($0.view.widget) == child }) else { return }
            self.documents.move(from: from, to: number)
            self.saveSession()
        }
        // File Status Auto-Detection: GTK's loop does not drain DispatchQueue.main on Linux, so
        // the active document's file is looked at from a GLib timer.
        every(milliseconds: 1000) { [weak self] in
            self?.checkActiveDocumentOnDisk()
            return self != nil
        }
        gtk_widget_show_all(window)
    }

    deinit { observers.forEach(NotificationCenter.default.removeObserver) }

    var activeDocument: Document? { documents.active }
    var title: String { gtk_window_get_title(gcast(raw(window))).map { String(cString: $0) } ?? "" }

    // MARK: - Tabs

    @discardableResult
    func newDocument() -> Document {
        let document = Document(untitledNumber: nextUntitledNumber)
        nextUntitledNumber += 1
        add(document)
        return document
    }

    private func add(_ document: Document) {
        if MacroRecorder.shared.isRecording { MacroRecorder.shared.attach(document.view) }
        document.onChange = { [weak self, weak document] in
            guard let self, let document else { return }
            self.documentChanged(document)
        }
        document.view.onNotify = { [weak self, weak document] note in
            guard let self, let document, document === self.activeDocument else { return }
            switch Int32(note.nmhdr.code) {
            case SCN_UPDATEUI: self.updateStatus()
            case SCN_MODIFIED:
                self.updateStatus()
                if Int32(note.modificationType) & (SC_MOD_INSERTTEXT | SC_MOD_DELETETEXT) != 0 { self.incrementalBar.resetCount() }
            case SCN_SAVEPOINTREACHED, SCN_SAVEPOINTLEFT: document.changed()
            case SCN_MARGINCLICK where Int(note.margin) == Margin.symbol:
                Marker(editor: document.view).toggleBookmark(document.view.send(SCI_LINEFROMPOSITION, Int(note.position)))
            default: self.notified(note, in: document)
            }
        }
        let index = documents.append(document)
        let page = document.view.widget
        gtk_widget_show(page)
        gtk_notebook_append_page(gcast(raw(notebook)), page, tabHeader(for: document))
        gtk_notebook_set_tab_reorderable(gcast(raw(notebook)), page, 1)
        select(index)
    }

    func select(_ index: Int) {
        guard index >= 0, index < documents.count else { return }
        documents.select(index)
        gtk_notebook_set_current_page(gcast(raw(notebook)), Int32(index))
        refresh()
        if let view = activeDocument?.view.widget { gtk_widget_grab_focus(view) }
    }

    func selectNext() {
        documents.selectNext()
        select(documents.activeIndex ?? 0)
    }

    func selectPrevious() {
        documents.selectPrevious()
        select(documents.activeIndex ?? 0)
    }

    /// Closes a tab, asking about unsaved changes first unless `force`. The last tab closed leaves
    /// an empty "new N", as upstream. Returns false when the user cancelled.
    @discardableResult
    func close(_ document: Document, force: Bool = false) -> Bool {
        guard let index = documents.firstIndex(where: { $0 === document }) else { return true }
        if !force {
            select(index)
            guard confirmDiscard(document) else { return false }
        }
        documents.remove(at: index)
        tabLabels[ObjectIdentifier(document)] = nil
        gtk_notebook_remove_page(gcast(raw(notebook)), Int32(index))
        if documents.isEmpty { newDocument() } else { select(documents.activeIndex ?? 0) }
        saveSession()
        return true
    }

    /// Closes every tab; false (and nothing more closed) when the user cancels one.
    @discardableResult
    func closeAll() -> Bool {
        for document in documents.items.reversed() where !close(document) { return false }
        return true
    }

    /// Quitting: every unsaved document is asked about, and the session is written with all of
    /// them, as upstream reopens what was open even when its edits were discarded.
    func closeAllForQuit() -> Bool {
        for (index, document) in documents.items.enumerated() where document.isModified {
            select(index)
            guard confirmDiscard(document) else { return false }
        }
        saveSession()
        return true
    }

    // MARK: - Files

    /// Opens `url` in a tab: the one already showing it, the active empty "new N", or a new one.
    @discardableResult
    func open(_ url: URL) -> Document? {
        let url = url.standardizedFileURL
        if let index = documents.firstIndex(where: { $0.fileURL?.standardizedFileURL == url }) {
            select(index)
            return documents.items[index]
        }
        let reused = activeDocument?.isPristineUntitled == true ? activeDocument : nil
        let document = reused ?? newDocument()
        do {
            try document.load(url)
        } catch {
            if reused == nil { close(document, force: true) }
            showError("Could not open \(url.lastPathComponent).", detail: error.localizedDescription)
            return nil
        }
        refreshRecentFiles()
        saveSession()
        return document
    }

    func openWithDialog() {
        guard let url = fileChooser(false, nil) else { return }
        open(url)
    }

    @discardableResult
    func save(_ document: Document) -> Bool {
        guard let url = document.fileURL else { return saveAs(document) }
        return write(document, to: url)
    }

    @discardableResult
    func saveAs(_ document: Document) -> Bool {
        let suggested = document.fileURL ?? URL(fileURLWithPath: "\(document.displayName).txt")
        guard let url = fileChooser(true, suggested) else { return false }
        return write(document, to: url)
    }

    func saveAll() {
        for document in documents.items where document.isModified { _ = save(document) }
    }

    private func write(_ document: Document, to url: URL) -> Bool {
        do {
            try document.write(to: url)
            refreshRecentFiles()
            saveSession()
            return true
        } catch {
            showError("Could not save \(url.lastPathComponent).", detail: error.localizedDescription)
            return false
        }
    }

    /// Unsaved changes: Save, Don't Save or Cancel. True when the document may be closed.
    func confirmDiscard(_ document: Document) -> Bool {
        guard document.isModified else { return true }
        switch asker("Save changes to \(document.displayName)?", "Your changes will be lost if you don't save them.",
                     [("_Don't Save", 2), ("_Cancel", 0), ("_Save", 1)], 1) {
        case 1: return save(document)
        case 2: return true
        default: return false
        }
    }

    // MARK: - File Status Auto-Detection (MAC-20's policy, shared)

    func checkActiveDocumentOnDisk() {
        guard !isAskingAboutDisk, FileStatusPreferences.isEnabled, let document = activeDocument,
              let path = document.fileURL?.path else { return }
        switch document.checkDisk(updateSilently: FileStatusPreferences.updateSilently) {
        case .none:
            break
        case .reloadSilently:
            reload(document)
        case .ask(let prompt):
            isAskingAboutDisk = true
            defer { isAskingAboutDisk = false }
            let texts = prompt.texts(path: path)
            let yes = asker(texts.title, texts.message, [("_\(texts.no)", 0), ("_\(texts.yes)", 1)], 1) == 1
            switch (prompt, yes) {
            case (.reload, true): reload(document)
            case (.reload, false): break
            case (.keepDeleted, true): document.keepDeleted()
            case (.keepDeleted, false): close(document, force: true)
            }
        }
    }

    private func reload(_ document: Document) {
        do {
            try document.reload()
        } catch {
            showError("Could not reload \(document.displayName).", detail: error.localizedDescription)
        }
    }

    // MARK: - Session

    func saveSession() {
        guard !isRestoring else { return }
        var entries: [SessionState.Document] = []
        var active = 0
        for (index, document) in documents.items.enumerated() {
            guard let entry = document.sessionEntry else { continue }
            if index == documents.activeIndex { active = entries.count }
            entries.append(entry)
        }
        _ = SessionStore.save(SessionState(documents: entries, activeIndex: active), to: sessionURL)
    }

    /// Reopens a stored session. False when nothing could be reopened, so the caller can fall
    /// back to an empty "new 1". The Linux window has one view: a Mac session's other view is
    /// reopened after the main one's documents.
    @discardableResult
    func restore(_ state: SessionState) -> Bool {
        let state = state.filtered { FileManager.default.fileExists(atPath: $0) }
        guard !state.isEmpty else { return false }
        isRestoring = true
        defer { isRestoring = false }
        var restored: [Int] = []
        for entry in state.documents + state.subDocuments {
            guard let document = open(URL(fileURLWithPath: entry.path)),
                  let index = documents.firstIndex(where: { $0 === document }), !restored.contains(index) else { continue }
            restored.append(index)
            if let name = entry.language, let info = LanguageCatalog.shared.language(named: name) {
                document.setLanguage(info)
            }
            document.bookmarks = entry.bookmarks
            document.restoreViewport(caretPosition: entry.caretPosition, firstVisibleLine: entry.firstVisibleLine)
            if entry.isMonitoring { try? document.startMonitoring() }
        }
        guard !restored.isEmpty else { return false }
        select(min(max(state.activeIndex, 0), documents.count - 1))
        return true
    }

    // MARK: - Title, tabs and status bar

    private func documentChanged(_ document: Document) {
        if let label = tabLabels[ObjectIdentifier(document)] {
            gtk_label_set_text(gcast(raw(label)), document.tabLabel)
        }
        if document === activeDocument { refresh() }
    }

    func refresh() {
        updateTitle()
        updateStatus()
    }

    /// The full path in the title, as on the Mac (MAC-81), "*" while modified, as upstream.
    func updateTitle() {
        guard let document = activeDocument else { return }
        let name = WindowTitle.text(displayName: document.displayName, fileURL: document.fileURL,
                                    fullPath: Preferences.current.showFullPathInTitle)
        gtk_window_set_title(gcast(raw(window)), "\(document.isModified ? "*" : "")\(name) - \(AppName.display)")
    }

    func updateStatus() {
        guard let document = activeDocument else { return }
        let view = document.view
        let pos = view.send(SCI_GETCURRENTPOS)
        let line = view.send(SCI_LINEFROMPOSITION, pos)
        let column = view.send(SCI_GETCOLUMN, pos)
        set(.language, document.language.longName)
        set(.length, "length : \(view.send(SCI_GETLENGTH))    lines : \(view.send(SCI_GETLINECOUNT))")
        set(.position, "Ln : \(line + 1)    Col : \(column + 1)    Pos : \(pos + 1)")
        set(.lineEnding, document.lineEnding.statusName)
        set(.encoding, document.format.encoding.statusName)
        set(.typing, view.send(SCI_GETOVERTYPE) != 0 ? "OVR" : "INS")
    }

    func statusText(_ field: StatusField) -> String {
        guard let label = statusLabels[field], let text = gtk_label_get_text(gcast(raw(label))) else { return "" }
        return String(cString: text)
    }

    func tabLabelText(_ document: Document) -> String {
        guard let label = tabLabels[ObjectIdentifier(document)], let text = gtk_label_get_text(gcast(raw(label))) else { return "" }
        return String(cString: text)
    }

    private func set(_ field: StatusField, _ text: String) {
        if let label = statusLabels[field] { gtk_label_set_text(gcast(raw(label)), text) }
    }

    // MARK: - Status bar menus (encoding, line ending)

    func encodingMenuItems() -> [StatusBarMenu.Item<TextEncoding>] {
        StatusBarMenu.encodingItems(current: activeDocument?.format.encoding ?? .utf8)
    }

    func lineEndingMenuItems() -> [StatusBarMenu.Item<LineEnding>] {
        StatusBarMenu.lineEndingItems(current: activeDocument?.lineEnding ?? .lf)
    }

    func convertActive(to encoding: TextEncoding) {
        guard let document = activeDocument else { return }
        do {
            try document.convertEncoding(to: encoding)
        } catch {
            showError("Cannot convert to \(encoding.statusName).",
                      detail: "The document has characters that \(encoding.statusName) cannot represent.")
        }
    }

    func convertActive(to lineEnding: LineEnding) { activeDocument?.convertLineEndings(to: lineEnding) }

    private func popUp<Value>(_ items: [StatusBarMenu.Item<Value>], _ choose: @escaping (Value) -> Void) {
        let menu = gtk_menu_new()!
        for item in items {
            let entry = gtk_check_menu_item_new_with_label(item.title)!
            gtk_check_menu_item_set_draw_as_radio(gcast(raw(entry)), 1)
            gtk_check_menu_item_set_active(gcast(raw(entry)), item.isCurrent ? 1 : 0)  // before "activate" is connected
            let value = item.value
            onSignal(raw(entry), "activate") { choose(value) }
            gtk_menu_shell_append(gcast(raw(menu)), entry)
        }
        gtk_widget_show_all(menu)
        gtk_menu_popup_at_pointer(gcast(raw(menu)), nil)
    }

    // MARK: - Keys

    /// Ctrl+Tab / Ctrl+Shift+Tab switch tabs, as upstream. (GTK refuses Tab as an accelerator.)
    func handleKey(keyval: Int32, state: UInt32) -> Bool {
        guard state & GDK_CONTROL_MASK.rawValue != 0 else { return false }
        switch keyval {
        case GDK_KEY_Tab where state & GDK_SHIFT_MASK.rawValue == 0: selectNext(); return true
        case GDK_KEY_ISO_Left_Tab, GDK_KEY_Tab: selectPrevious(); return true
        default: return false
        }
    }

    // MARK: - Building

    private func tabHeader(for document: Document) -> Widget {
        let box = gtk_box_new(GTK_ORIENTATION_HORIZONTAL, 4)!
        let label = gtk_label_new(document.tabLabel)!
        let close = gtk_button_new_from_icon_name("window-close-symbolic", GTK_ICON_SIZE_MENU)!
        gtk_button_set_relief(gcast(raw(close)), GTK_RELIEF_NONE)
        gtk_widget_set_focus_on_click(close, 0)
        gtk_widget_set_tooltip_text(close, "Close")
        onSignal(raw(close), "clicked") { [weak self, weak document] in
            guard let self, let document else { return }
            self.close(document)
        }
        gtk_box_pack_start(gcast(raw(box)), label, 1, 1, 0)
        gtk_box_pack_start(gcast(raw(box)), close, 0, 0, 0)
        gtk_widget_show_all(box)
        tabLabels[ObjectIdentifier(document)] = label
        return box
    }

    private func buildMenuBar() -> Widget {
        let bar = gtk_menu_bar_new()!
        menuBar = bar
        let file = addMenu("_File", to: bar)
        fileMenu = file
        addItem("_New", to: file, key: GDK_KEY_n, command: "newDocument:") { [weak self] in self?.newDocument() }
        addItem("_Open…", to: file, key: GDK_KEY_o, command: "openDocument:") { [weak self] in self?.openWithDialog() }
        addItem("Re_load from Disk", to: file) { [weak self] in
            guard let self, let document = self.activeDocument, document.fileURL != nil else { return }
            if document.isModified,
               self.asker("Reload \(document.displayName)?", "Your changes will be lost.", [("_Cancel", 0), ("_Reload", 1)], 0) != 1 { return }
            self.reload(document)
        }
        recentItem = gtk_menu_item_new_with_mnemonic("Recent _Files")!
        gtk_menu_shell_append(gcast(raw(file)), recentItem)
        refreshRecentFiles()
        gtk_menu_shell_append(gcast(raw(file)), gtk_separator_menu_item_new())
        addItem("_Save", to: file, key: GDK_KEY_s, command: "saveDocument:") { [weak self] in
            guard let self, let document = self.activeDocument else { return }
            self.save(document)
        }
        addItem("Save _As…", to: file, key: GDK_KEY_s, shift: true, command: "saveDocumentAs:") { [weak self] in
            guard let self, let document = self.activeDocument else { return }
            self.saveAs(document)
        }
        addItem("Sa_ve All", to: file) { [weak self] in self?.saveAll() }
        gtk_menu_shell_append(gcast(raw(file)), gtk_separator_menu_item_new())
        addItem("_Close", to: file, key: GDK_KEY_w, command: "closeTab:") { [weak self] in
            guard let self, let document = self.activeDocument else { return }
            self.close(document)
        }
        addItem("Clos_e All", to: file, key: GDK_KEY_w, shift: true) { [weak self] in self?.closeAll() }
        gtk_menu_shell_append(gcast(raw(file)), gtk_separator_menu_item_new())
        addItem("_Quit", to: file, key: GDK_KEY_q) { [weak self] in
            guard let self, self.closeAllForQuit() else { return }
            gtk_main_quit()
        }
        buildMenus(bar)
        return bar
    }

    private(set) var menuBar: Widget!

    /// File › Recent Files, rebuilt whenever the list changes (shared RecentFiles, upstream's order).
    func refreshRecentFiles() {
        guard let recentItem else { return }
        let menu = gtk_menu_new()!
        let recent = RecentFilesStore.shared.files
        for (index, url) in recent.urls.enumerated() {
            let item = gtk_menu_item_new_with_label("\(index + 1): \(url.path)")!
            onSignal(raw(item), "activate") { [weak self] in
                guard let self else { return }
                if FileManager.default.fileExists(atPath: url.path) {
                    self.open(url)
                } else {
                    RecentFilesStore.shared.remove(url)
                    self.refreshRecentFiles()
                    self.showError("\(url.lastPathComponent) doesn't exist anymore.", detail: url.path)
                }
            }
            gtk_menu_shell_append(gcast(raw(menu)), item)
        }
        if !recent.isEmpty { gtk_menu_shell_append(gcast(raw(menu)), gtk_separator_menu_item_new()) }
        let clear = gtk_menu_item_new_with_mnemonic("_Clear Recent Files List")!
        gtk_widget_set_sensitive(clear, recent.isEmpty ? 0 : 1)
        onSignal(raw(clear), "activate") { [weak self] in
            RecentFilesStore.shared.clear()
            self?.refreshRecentFiles()
        }
        gtk_menu_shell_append(gcast(raw(menu)), clear)
        gtk_widget_show_all(menu)
        gtk_menu_item_set_submenu(gcast(raw(recentItem)), menu)
    }

    var recentMenuTitles: [String] {
        guard let recentItem, let menu = gtk_menu_item_get_submenu(gcast(raw(recentItem))) else { return [] }
        var titles: [String] = []
        var node = gtk_container_get_children(gcast(raw(menu)))
        let list = node
        defer { g_list_free(list) }
        while let current = node {
            if let label = gtk_menu_item_get_label(gcast(current.pointee.data)) { titles.append(String(cString: label)) }
            node = current.pointee.next
        }
        return titles
    }

    func addMenu(_ title: String, to bar: Widget) -> Widget {
        let item = gtk_menu_item_new_with_mnemonic(title)!
        let menu = gtk_menu_new()!
        gtk_menu_set_accel_group(gcast(raw(menu)), accelerators)
        gtk_menu_item_set_submenu(gcast(raw(item)), menu)
        gtk_menu_shell_append(gcast(raw(bar)), item)
        return menu
    }

    /// A menu item. `key` with Ctrl unless `plain` (F-keys); `command` names it for macros and the
    /// Shortcut Mapper ("action#tag", the Mac's selector names).
    @discardableResult
    func addItem(_ title: String, to menu: Widget, key: Int32? = nil, shift: Bool = false, alt: Bool = false, plain: Bool = false,
                 command: String? = nil, tag: Int = 0, check: Bool = false, _ action: @escaping () -> Void) -> Widget {
        let item = check ? gtk_check_menu_item_new_with_mnemonic(title)! : gtk_menu_item_new_with_mnemonic(title)!
        var shortcut: KeyShortcut?
        if let key {
            shortcut = KeyShortcut(key: key, control: !plain, shift: shift, alt: alt)
        }
        let name = command ?? "linux.\(title.replacingOccurrences(of: "_", with: ""))"
        let entry = MenuCommand(id: MenuCommand.id(name, tag), title: title.replacingOccurrences(of: "_", with: ""),
                                item: item, defaultShortcut: shortcut, run: action)
        entry.category = gtk_menu_get_attach_widget(gcast(raw(menu))).flatMap {
            gtk_menu_item_get_label(gcast(raw($0))).map { String(cString: $0).replacingOccurrences(of: "_", with: "") }
        } ?? ""
        commands[entry.id] = entry
        apply(shortcut: self.shortcut(for: entry.id, default: shortcut), to: entry)
        onSignal(raw(item), "activate") { [weak self] in
            guard let self else { return }
            if check, self.isSyncingChecks { return }
            self.run(entry)
        }
        gtk_menu_shell_append(gcast(raw(menu)), item)
        return item
    }

    /// Suppresses check items' "activate" while their state is set from the model.
    var isSyncingChecks = false

    func addSeparator(to menu: Widget) { gtk_menu_shell_append(gcast(raw(menu)), gtk_separator_menu_item_new()) }

    func addSubmenu(_ title: String, to menu: Widget) -> Widget {
        let item = gtk_menu_item_new_with_mnemonic(title)!
        let submenu = gtk_menu_new()!
        gtk_menu_set_accel_group(gcast(raw(submenu)), accelerators)
        gtk_menu_item_set_submenu(gcast(raw(item)), submenu)
        gtk_menu_shell_append(gcast(raw(menu)), item)
        return submenu
    }

    /// Runs a menu command as the menu would (the macro recorder sees it).
    func run(_ entry: MenuCommand) {
        let (action, tag) = entry.actionAndTag
        MacroRecorder.shared.commandWillRun(action)
        entry.run()
        MacroRecorder.shared.commandDidRun(action, tag: tag)
    }

    /// Runs a command by its action name and tag (tests, macros).
    @discardableResult
    func perform(_ action: String, tag: Int = 0) -> Bool {
        guard let entry = commands[MenuCommand.id(action, tag)] else { return false }
        run(entry)
        return true
    }

    func apply(shortcut: KeyShortcut?, to entry: MenuCommand) {
        if let old = entry.installed {
            gtk_widget_remove_accelerator(entry.item, accelerators, guint(old.key), old.modifiers)
        }
        entry.installed = shortcut
        if let shortcut {
            gtk_widget_add_accelerator(entry.item, "activate", accelerators, guint(shortcut.key), shortcut.modifiers, GTK_ACCEL_VISIBLE)
        }
    }

    private func buildStatusBar() -> Widget {
        let bar = gtk_box_new(GTK_ORIENTATION_HORIZONTAL, 0)!
        gtk_container_set_border_width(gcast(raw(bar)), 3)
        for (index, field) in StatusField.allCases.enumerated() {
            if index > 0 {
                gtk_box_pack_start(gcast(raw(bar)), gtk_separator_new(GTK_ORIENTATION_VERTICAL), 0, 0, 6)
            }
            let label = gtk_label_new("")!
            gtk_label_set_xalign(gcast(raw(label)), 0)
            statusLabels[field] = label
            var widget = label
            // The line ending and the encoding open their conversion menus on a click, as upstream.
            if field == .lineEnding || field == .encoding {
                let clickable = gtk_event_box_new()!
                gtk_container_add(gcast(raw(clickable)), label)
                gtk_widget_set_tooltip_text(clickable, field == .encoding ? "Convert to another encoding" : "Convert line endings")
                onEventPointer(raw(clickable), "button-press-event") { [weak self] _ in
                    guard let self else { return false }
                    if field == .encoding {
                        self.popUp(self.encodingMenuItems()) { [weak self] in self?.convertActive(to: $0) }
                    } else {
                        self.popUp(self.lineEndingMenuItems()) { [weak self] in self?.convertActive(to: $0) }
                    }
                    return true
                }
                widget = clickable
            }
            gtk_box_pack_start(gcast(raw(bar)), widget, field == .language ? 1 : 0, 1, 0)
        }
        return bar
    }

    // MARK: - Dialogs

    private func runFileChooser(save: Bool, suggested: URL?) -> URL? {
        // GtkFileChooserNative is an opaque (final) GObject type; it is also a GtkFileChooser.
        guard let chooser = gtk_file_chooser_native_new(save ? "Save As" : "Open", gcast(raw(window)),
                                                        save ? GTK_FILE_CHOOSER_ACTION_SAVE : GTK_FILE_CHOOSER_ACTION_OPEN,
                                                        save ? "_Save" : "_Open", "_Cancel") else { return nil }
        defer { g_object_unref(UnsafeMutableRawPointer(chooser)) }
        if save {
            gtk_file_chooser_set_do_overwrite_confirmation(chooser, 1)
            if let suggested, FileManager.default.fileExists(atPath: suggested.path) {
                _ = gtk_file_chooser_set_filename(chooser, suggested.path)
            } else {
                gtk_file_chooser_set_current_name(chooser, suggested?.lastPathComponent ?? "new 1.txt")
            }
        } else {
            gtk_file_chooser_set_select_multiple(chooser, 0)
        }
        guard gtk_native_dialog_run(gcast(UnsafeMutableRawPointer(chooser))) == GTK_RESPONSE_ACCEPT.rawValue,
              let path = takeString(gtk_file_chooser_get_filename(chooser)) else { return nil }
        return URL(fileURLWithPath: path)
    }

    private func runDialog(_ text: String, detail: String, buttons: [(String, Int32)], default defaultResponse: Int32) -> Int32 {
        let dialog = gtk_dialog_new()!
        gtk_window_set_transient_for(gcast(raw(dialog)), gcast(raw(window)))
        gtk_window_set_modal(gcast(raw(dialog)), 1)
        gtk_window_set_title(gcast(raw(dialog)), AppName.display)
        for (label, id) in buttons { _ = gtk_dialog_add_button(gcast(raw(dialog)), label, id) }
        gtk_dialog_set_default_response(gcast(raw(dialog)), defaultResponse)
        let content = gtk_dialog_get_content_area(gcast(raw(dialog)))!
        gtk_container_set_border_width(gcast(raw(content)), 12)
        gtk_box_set_spacing(gcast(raw(content)), 8)
        let title = gtk_label_new(nil)!
        let escaped = takeString(g_markup_escape_text(text, -1)) ?? text
        gtk_label_set_markup(gcast(raw(title)), "<b>\(escaped)</b>")
        gtk_label_set_xalign(gcast(raw(title)), 0)
        let body = gtk_label_new(detail)!
        gtk_label_set_xalign(gcast(raw(body)), 0)
        gtk_label_set_line_wrap(gcast(raw(body)), 1)
        gtk_box_pack_start(gcast(raw(content)), title, 0, 0, 0)
        gtk_box_pack_start(gcast(raw(content)), body, 0, 0, 0)
        gtk_widget_show_all(dialog)
        let response = gtk_dialog_run(gcast(raw(dialog)))
        gtk_widget_destroy(dialog)
        return response
    }

    func showError(_ text: String, detail: String) {
        _ = asker(text, detail, [("_OK", 1)], 1)
    }
}
