/// upstream's Find / Replace dialog on Linux (MAC-93): one modeless window with Find, Replace,
/// Find in Files and Mark tabs over the shared FindReplaceCore (the same options, search modes and
/// status line as the Mac's FindReplaceController). The menu's Find Next / Find Previous (F3 /
/// Shift+F3) use the dialog's text and options even while it is hidden.
final class FindReplaceDialog: FindReplaceCore {
    /// Chooses Find in Files' directory. Tests replace it.
    var chooseDirectory: (_ current: String) -> String? = { _ in nil }
    private var progress: FindInFilesProgressWindow?
    private var isSyncing = false

    let window: Widget
    private let parent: Widget?
    private var tabButtons: [Widget] = []
    let findField = gtkComboEntry()
    let replaceField = gtkComboEntry()
    let filtersField = gtkComboEntry()
    let directoryField = gtkComboEntry()
    private var replaceRow: [Widget] = []
    private var filesRows: [Widget] = []
    private(set) var inSelectionBox: Widget!
    private(set) var backwardBox: Widget!
    private(set) var wholeWordBox: Widget!
    private(set) var matchCaseBox: Widget!
    private(set) var wrapBox: Widget!
    private(set) var normalRadio: Widget!
    private(set) var extendedRadio: Widget!
    private(set) var regexRadio: Widget!
    private(set) var dotNewlineBox: Widget!
    private(set) var bookmarkLineBox: Widget!
    private(set) var purgeBox: Widget!
    private(set) var subfoldersBox: Widget!
    private(set) var hiddenFoldersBox: Widget!
    private var buttons: [String: Widget] = [:]
    let statusLabel = gtkLabel("")

    init(parent: Widget?, defaults: UserDefaults = AppEnvironment.defaults, editorProvider: @escaping () -> ScintillaView?) {
        self.parent = parent
        window = gtkToolWindow("Find", parent: parent)
        super.init(defaults: defaults, editorProvider: editorProvider)
        copyToClipboard = { Clipboard.copy($0) }
        build()
        historiesDidChange()
        optionsDidChange()
        setTab(.find)
    }

    var statusText: String { labelText(statusLabel) }

    func button(_ title: String) -> Widget? { buttons[title] }

    // MARK: - Hooks

    private func combo(_ field: Field) -> Widget {
        switch field {
        case .find: return findField
        case .replace: return replaceField
        case .filters: return filtersField
        case .directory: return directoryField
        }
    }

    override func text(of field: Field) -> String { entryText(combo(field)) }
    override func setText(_ text: String, of field: Field) { setEntryText(combo(field), text) }

    override var isShown: Bool { isVisible(window) }

    override func present() {
        if !isShown { gtk_window_set_position(gcast(raw(window)), GTK_WIN_POS_CENTER_ON_PARENT) }
        gtk_widget_show(window)
        gtk_window_present(gcast(raw(window)))
        gtk_widget_grab_focus(entryOf(findField))
    }

    override func close() { gtk_widget_hide(window) }

    override func beep() { Inkpad.beep() }

    override func directoryIsMissing() {
        beep()
        gtk_widget_grab_focus(entryOf(directoryField))
    }

    static func color(_ kind: SearchStatusKind) -> String {
        switch kind {
        case .notFound: return "#c01c28"
        case .message: return "#1c71d8"
        case .wrapped: return "#26a269"
        case .warning: return "#e66100"
        }
    }

    override func statusDidChange() {
        if let status {
            let escaped = takeString(g_markup_escape_text(status.text, -1)) ?? status.text
            gtk_label_set_markup(gcast(raw(statusLabel)), "<span foreground=\"\(Self.color(status.kind))\">\(escaped)</span>")
        } else {
            gtk_label_set_text(gcast(raw(statusLabel)), "")
        }
        gtk_widget_set_tooltip_text(statusLabel, statusHint)
    }

    override func historiesDidChange() {
        for (field, history) in [(findField, findHistory), (replaceField, replaceHistory),
                                 (filtersField, filterHistory), (directoryField, directoryHistory)] {
            setComboItems(field, history.items)
        }
    }

    override func tabDidChange() {
        isSyncing = true
        setOn(tabButtons[tab.rawValue], true)
        isSyncing = false
        let replacing = tab == .replace, marking = tab == .mark, inFiles = tab == .findInFiles
        gtk_window_set_title(gcast(raw(window)), Self.tabTitles[tab.rawValue])
        replaceRow.forEach { setVisible($0, replacing || inFiles) }
        filesRows.forEach { setVisible($0, inFiles) }
        setVisible(bookmarkLineBox, marking)
        setVisible(purgeBox, marking)
        setVisible(backwardBox, !inFiles && !marking)
        setVisible(wrapBox, !inFiles)
        setVisible(inSelectionBox, !inFiles)
        setVisible(subfoldersBox, inFiles)
        setVisible(hiddenFoldersBox, inFiles)
        let shown = Self.commands[tab]!.map(\.title)
        for (title, widget) in buttons where title != "Close" { setVisible(widget, shown.contains(title)) }
        gtk_window_resize(gcast(raw(window)), 1, 1)
    }

    override func inSelectionUsabilityDidChange() { setEnabled(inSelectionBox, isInSelectionUsable) }

    override func optionsDidChange() {
        guard inSelectionBox != nil else { return }
        isSyncing = true
        defer { isSyncing = false }
        setOn(inSelectionBox, options.inSelection)
        setOn(backwardBox, options.effectiveBackward)
        setEnabled(backwardBox, options.mode != .regex)
        setOn(wholeWordBox, options.effectiveWholeWord)
        setEnabled(wholeWordBox, options.mode != .regex)
        setOn(matchCaseBox, options.matchCase)
        setOn(wrapBox, options.wrapAround)
        setOn(normalRadio, options.mode == .normal)
        setOn(extendedRadio, options.mode == .extended)
        setOn(regexRadio, options.mode == .regex)
        setOn(dotNewlineBox, options.effectiveDotMatchesNewline)
        setEnabled(dotNewlineBox, options.mode == .regex)
        setOn(subfoldersBox, options.inAllSubfolders)
        setOn(hiddenFoldersBox, options.inHiddenFolders)
        setOn(bookmarkLineBox, options.bookmarkLine)
        setOn(purgeBox, options.purge)
    }

    /// The folder walk runs on a background thread; the search itself on the main loop, a slice
    /// per turn, so the progress window keeps drawing and Cancel is heard.
    override func runFindInFiles(root: URL, filter: FileFilter, options opts: SearchOptions, replacing: Bool,
                                 makeJob: @escaping ([URL]) -> FindInFilesJob) {
        let progress = FindInFilesProgressWindow(title: replacing ? "Replace In Files progress..." : "Find In Files progress...", parent: parent)
        self.progress = progress
        let cancelled = CancelFlag()
        progress.onCancel = { [weak self] in
            cancelled.set()
            self?.runningJob?.cancel()
        }
        progress.showDiscovering(root.path)
        Thread.detachNewThread {
            let files = FileCollector.files(in: root, filter: filter, recursive: opts.inAllSubfolders,
                                            includeHiddenFolders: opts.inHiddenFolders, isCancelled: { cancelled.isSet })
            onMainLoop { [weak self] in
                guard let self else { return }
                guard let files, !cancelled.isSet else { self.endProgress(); return }
                let job = makeJob(files)
                self.runningJob = job
                every(milliseconds: 1) { [weak self] in
                    guard let self else { return false }
                    let more = job.step()
                    self.progress?.update(file: job.currentFile?.path ?? "", hits: job.hits, done: job.index, total: job.files.count)
                    if !more {
                        self.runningJob = nil
                        self.endProgress()
                        self.finish(job.outcome)
                    }
                    return more
                }
            }
        }
    }

    private func endProgress() {
        progress?.close()
        progress = nil
    }

    private func optionChanged(_ widget: Widget) {
        guard !isSyncing else { return }
        let on = isOn(widget)
        switch widget {
        case inSelectionBox: options.inSelection = on
        case backwardBox: options.backward = on
        case wholeWordBox: options.wholeWord = on
        case matchCaseBox: options.matchCase = on
        case wrapBox: options.wrapAround = on
        case dotNewlineBox: options.dotMatchesNewline = on
        case bookmarkLineBox: options.bookmarkLine = on
        case purgeBox: options.purge = on
        case subfoldersBox: options.inAllSubfolders = on
        case hiddenFoldersBox: options.inHiddenFolders = on
        case normalRadio where on: options.mode = .normal
        case extendedRadio where on: options.mode = .extended
        case regexRadio where on: options.mode = .regex
        default: break
        }
    }

    // MARK: - Layout

    private func build() {
        let outer = gtkBox(true, spacing: 8)

        // The tabs: linked toggle buttons, one pressed at a time.
        let tabsBox = gtkBox(false, spacing: 0)
        gtk_style_context_add_class(gtk_widget_get_style_context(tabsBox), "linked")
        var group: UnsafeMutablePointer<GSList>? = nil
        for tab in Tab.allCases {
            let title = Self.tabTitles[tab.rawValue]
            let button = gtk_radio_button_new_with_label(group, title)!
            group = gtk_radio_button_get_group(gcast(raw(button)))
            gtk_toggle_button_set_mode(gcast(raw(button)), 0)
            onSignal(raw(button), "toggled") { [weak self] in
                guard let self, !self.isSyncing, isOn(button) else { return }
                self.setTab(tab)
            }
            tabButtons.append(button)
            pack(tabsBox, button)
        }
        pack(outer, tabsBox)

        let columns = gtkBox(false, spacing: 12)
        let left = gtkBox(true, spacing: 8)

        let grid = gtk_grid_new()!
        gtk_grid_set_row_spacing(gcast(raw(grid)), 6)
        gtk_grid_set_column_spacing(gcast(raw(grid)), 6)
        func row(_ title: String, _ field: Widget, _ at: Int32, extra: [Widget] = []) -> [Widget] {
            let label = gtkLabel(title, xalign: 1)
            gtk_grid_attach(gcast(raw(grid)), label, 0, at, 1, 1)
            gtk_grid_attach(gcast(raw(grid)), field, 1, at, 1, 1)
            for (i, widget) in extra.enumerated() { gtk_grid_attach(gcast(raw(grid)), widget, 2 + Int32(i), at, 1, 1) }
            return [label, field] + extra
        }
        gtk_widget_set_size_request(findField, 320, -1)
        _ = row("Find what:", findField, 0)
        replaceRow = row("Replace with:", replaceField, 1)
        filesRows = row("Filters:", filtersField, 2)
        let fill = gtkButton("<<") { [weak self] in self?.fillDirectoryFromActiveDocument() }
        gtk_widget_set_tooltip_text(fill, "Fill with the current document's folder")
        let browse = gtkButton("…") { [weak self] in
            guard let self, let chosen = self.chooseDirectory((self.directory as NSString).expandingTildeInPath) else { return }
            self.directory = chosen
        }
        filesRows += row("Directory:", directoryField, 3, extra: [fill, browse])
        for field in [findField, replaceField, filtersField, directoryField] {
            onSignal(raw(entryOf(field)), "activate") { [weak self] in self?.enterPressed(reversed: false) }
        }
        onEventPointer(raw(window), "key-press-event") { [weak self] event in
            guard let self, let event else { return false }
            let key = event.assumingMemoryBound(to: GdkEventKey.self).pointee
            guard Int32(key.keyval) == GDK_KEY_Return || Int32(key.keyval) == GDK_KEY_KP_Enter,
                  key.state & GDK_SHIFT_MASK.rawValue != 0 else { return false }
            self.enterPressed(reversed: true)
            return true
        }
        pack(left, grid)

        let checks = gtkBox(true, spacing: 2)
        let optionsRow = gtkBox(false, spacing: 18)
        func check(_ title: String) -> Widget {
            var widget: Widget!
            widget = gtkCheck(title) { [weak self] in self?.optionChanged(widget) }
            return widget
        }
        bookmarkLineBox = check("Bookmark line")
        purgeBox = check("Purge for each search")
        backwardBox = check("Backward direction")
        wholeWordBox = check("Match _whole word only")
        matchCaseBox = check("Match _case")
        wrapBox = check("Wra_p around")
        inSelectionBox = check("In select_ion")
        subfoldersBox = check("In all sub-folders")
        hiddenFoldersBox = check("In hidden folders")
        for box in [bookmarkLineBox!, purgeBox!, backwardBox!, wholeWordBox!, matchCaseBox!, wrapBox!, inSelectionBox!,
                    subfoldersBox!, hiddenFoldersBox!] { pack(checks, box) }
        pack(optionsRow, checks)

        let modeFrame = gtk_frame_new("Search Mode")!
        let modes = gtkBox(true, spacing: 2)
        gtk_container_set_border_width(gcast(raw(modes)), 6)
        func radio(_ title: String, _ group: Widget?) -> Widget {
            let button = group.map { gtk_radio_button_new_with_mnemonic_from_widget(gcast(raw($0)), title)! }
                ?? gtk_radio_button_new_with_mnemonic(nil, title)!
            onSignal(raw(button), "toggled") { [weak self] in self?.optionChanged(button) }
            pack(modes, button)
            return button
        }
        normalRadio = radio("_Normal", nil)
        extendedRadio = radio("E_xtended (\\n, \\r, \\t, \\0, \\x...)", normalRadio)
        regexRadio = radio("Re_gular expression", normalRadio)
        dotNewlineBox = check(". matches _newline")
        gtk_widget_set_margin_start(dotNewlineBox, 20)
        pack(modes, dotNewlineBox)
        gtk_container_add(gcast(raw(modeFrame)), modes)
        pack(optionsRow, modeFrame)
        pack(left, optionsRow)
        pack(columns, left, expand: true)

        let buttonColumn = gtkBox(true, spacing: 4)
        var actions: [(String, () -> Void)] = []
        for (title, operation) in Self.commands.values.joined() where !actions.contains(where: { $0.0 == title }) {
            actions.append((title, { [weak self] in
                if let operation { self?.run(operation) } else { self?.copyMarkedText() }
            }))
        }
        let order = ["Find Next", "Count", "Replace", "Replace All", "Replace All in All Opened Documents",
                     "Find All in Current Document", "Find All in All Opened Documents", "Find All", "Replace in Files",
                     "Mark All", "Clear all marks", "Copy Marked Text"]
        actions.sort { order.firstIndex(of: $0.0)! < order.firstIndex(of: $1.0)! }
        actions.append(("Close", { [weak self] in self?.close() }))
        for (title, action) in actions {
            let button = gtk_button_new_with_label(title)!
            onSignal(raw(button), "clicked", action)
            buttons[title] = button
            pack(buttonColumn, button)
        }
        pack(columns, buttonColumn)
        pack(outer, columns)

        gtk_label_set_line_wrap(gcast(raw(statusLabel)), 1)
        gtk_label_set_max_width_chars(gcast(raw(statusLabel)), 70)
        pack(outer, statusLabel)
        gtk_container_add(gcast(raw(window)), outer)
        gtk_widget_show_all(outer)
    }
}

/// Find / Replace in Files' progress window: the folder being read, then the file being searched,
/// the hits so far and a progress bar, with Cancel.
final class FindInFilesProgressWindow {
    let window: Widget
    private let label = gtkLabel("")
    private let bar = gtk_progress_bar_new()!
    var onCancel: (() -> Void)?

    init(title: String, parent: Widget?) {
        window = gtk_window_new(GTK_WINDOW_TOPLEVEL)
        gtk_window_set_title(gcast(raw(window)), title)
        if let parent { gtk_window_set_transient_for(gcast(raw(window)), gcast(raw(parent))) }
        gtk_window_set_modal(gcast(raw(window)), 1)
        gtk_window_set_default_size(gcast(raw(window)), 460, -1)
        gtk_container_set_border_width(gcast(raw(window)), 12)
        let box = gtkBox(true, spacing: 8)
        gtk_label_set_ellipsize(gcast(raw(label)), PANGO_ELLIPSIZE_MIDDLE)
        pack(box, label)
        pack(box, bar)
        let cancel = gtkButton("_Cancel") { [weak self] in self?.onCancel?() }
        gtk_widget_set_halign(cancel, GTK_ALIGN_END)
        pack(box, cancel)
        gtk_container_add(gcast(raw(window)), box)
        onEvent(raw(window), "delete-event") { [weak self] in self?.onCancel?(); return true }
    }

    func showDiscovering(_ directory: String) {
        gtk_label_set_text(gcast(raw(label)), "Reading folders: \(directory)")
        gtk_progress_bar_pulse(gcast(raw(bar)))
        gtk_widget_show_all(window)
    }

    func update(file: String, hits: Int, done: Int, total: Int) {
        gtk_label_set_text(gcast(raw(label)), "\(file)\nHits: \(hits)")
        gtk_progress_bar_set_fraction(gcast(raw(bar)), total > 0 ? Double(done) / Double(total) : 1)
    }

    func close() { gtk_widget_destroy(window) }
}
