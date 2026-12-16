/// upstream's Find / Replace dialog on Linux (MAC-93): one modeless window with Find, Replace,
/// Find in Files and Mark tabs, the same options, search modes and status line as the Mac's
/// FindReplaceController, driving the shared SearchEngine, Marker and FindInFilesJob. The menu's
/// Find Next / Find Previous (F3 / Shift+F3) use the dialog's text and options even while it is hidden.
final class FindReplaceDialog {
    enum Tab: Int, CaseIterable { case find, replace, findInFiles, mark }

    /// The editor the dialog acts on: the main window's active document.
    var editorProvider: () -> ScintillaView?
    /// Find All's documents: the active one and every open one.
    var documentsProvider: () -> (current: SearchDocument?, all: [SearchDocument]) = { (nil, []) }
    /// Where Find All's results go: the Search results panel.
    var resultsSink: (SearchResultsBlock) -> Void = { _ in }
    /// Yes/no questions (Replace in Files, Replace All in All Opened Documents). Tests replace it.
    var confirm: (_ text: String, _ detail: String, _ yes: String) -> Bool = { _, _, _ in false }
    /// Chooses Find in Files' directory. Tests replace it.
    var chooseDirectory: (_ current: String) -> String? = { _ in nil }
    /// Find in Files runs a slice of files per main-loop turn behind a progress window; the tests
    /// and macros run it in one go.
    var runsFindInFilesSynchronously = false
    /// A search the macro recorder should see (MAC-95).
    var onRecord: ((SearchMacroStep) -> Void)?
    private(set) var runningJob: FindInFilesJob?
    private var progress: FindInFilesProgressWindow?

    private let defaults: UserDefaults
    private(set) var options: SearchOptions { didSet { syncControls(); saveState() } }
    private(set) var findHistory: FindHistory
    private(set) var replaceHistory: FindHistory
    private(set) var filterHistory: FindHistory
    private(set) var directoryHistory: FindHistory
    private(set) var status: SearchStatus?
    private(set) var statusHint: String?
    private(set) var tab: Tab = .find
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

    private static let optionsKey = "FindOptions"
    private static let findHistoryKey = "FindHistory"
    private static let replaceHistoryKey = "ReplaceHistory"
    private static let filterHistoryKey = "FindInFilesFilterHistory"
    private static let directoryHistoryKey = "FindInFilesDirectoryHistory"

    init(parent: Widget?, defaults: UserDefaults = AppEnvironment.defaults, editorProvider: @escaping () -> ScintillaView?) {
        self.parent = parent
        self.defaults = defaults
        self.editorProvider = editorProvider
        options = defaults.data(forKey: Self.optionsKey).flatMap { try? JSONDecoder().decode(SearchOptions.self, from: $0) }
            ?? SearchOptions()
        options.inSelection = false
        findHistory = FindHistory(defaults.stringArray(forKey: Self.findHistoryKey) ?? [])
        replaceHistory = FindHistory(defaults.stringArray(forKey: Self.replaceHistoryKey) ?? [])
        filterHistory = FindHistory(defaults.stringArray(forKey: Self.filterHistoryKey) ?? [])
        directoryHistory = FindHistory(defaults.stringArray(forKey: Self.directoryHistoryKey) ?? [])
        window = gtkToolWindow("Find", parent: parent)
        build()
        reloadHistoryLists()
        syncControls()
        setTab(.find)
    }

    // MARK: - Text

    var findText: String {
        get { entryText(findField) }
        set { setEntryText(findField, newValue) }
    }
    var replaceText: String {
        get { entryText(replaceField) }
        set { setEntryText(replaceField, newValue) }
    }
    var directory: String {
        get { entryText(directoryField) }
        set { setEntryText(directoryField, newValue) }
    }
    var filters: String {
        get { entryText(filtersField) }
        set { setEntryText(filtersField, newValue) }
    }
    var isShown: Bool { isVisible(window) }
    var statusText: String { labelText(statusLabel) }

    func button(_ title: String) -> Widget? { buttons[title] }

    // MARK: - Opening

    /// Search › Find… / Replace… / Find in Files… / Mark…: seeds Find what from the selection or
    /// the word at the caret and focuses it.
    func show(_ tab: Tab) {
        seedFromSelection()
        setTab(tab)
        updateSelectionDependentControls(autoCheck: true)
        if !isShown { gtk_window_set_position(gcast(raw(window)), GTK_WIN_POS_CENTER_ON_PARENT) }
        gtk_widget_show(window)
        gtk_window_present(gcast(raw(window)))
        gtk_widget_grab_focus(entryOf(findField))
    }

    func close() { gtk_widget_hide(window) }

    private func seedFromSelection() {
        let prefs = Preferences.current
        guard prefs.fillFindWithSelection, let editor = editorProvider(),
              let text = Self.seedText(from: editor, maxCharacters: prefs.fillFindMaxCharacters,
                                       selectWord: prefs.selectWordUnderCaret) else { return }
        findText = text
    }

    static let seedLengthLimit = 1024

    /// upstream's setSearchTextWithSettings: 1 to 1024 characters of selection; with no selection
    /// the word at the caret is selected and used.
    static func seedText(from editor: ScintillaView, maxCharacters: Int = seedLengthLimit, selectWord: Bool = true) -> String? {
        var start = editor.send(SCI_GETSELECTIONSTART), end = editor.send(SCI_GETSELECTIONEND)
        if start == end {
            guard selectWord else { return nil }
            start = editor.send(SCI_WORDSTARTPOSITION, start, 1)
            end = editor.send(SCI_WORDENDPOSITION, end, 1)
            guard end > start else { return nil }
            editor.send(SCI_SETSEL, start, end)
        }
        let text = String(decoding: editor.utf8Bytes()[start..<end], as: UTF8.self)
        return (1...max(maxCharacters, 1)).contains(text.count) ? text : nil
    }

    // MARK: - Commands

    func findNext(reversed: Bool = false) {
        guard let editor = editorProvider() else { return }
        let text = findText
        guard !text.isEmpty else { show(.find); return }
        var opts = options
        if reversed {
            guard opts.mode != .regex else { report(SearchMessages.regexBackward); return }
            opts.backward.toggle()
        }
        let outcome = SearchEngine(editor: editor).findNext(text, options: opts)
        remember(find: text)
        switch outcome {
        case .found(_, let wrapped):
            report(wrapped ? (opts.effectiveBackward ? SearchMessages.topReached : SearchMessages.endReached) : nil)
        case .notFound:
            report(SearchMessages.cantFind(text, scope: findScope(opts)), hint: SearchMessages.hint(for: opts))
        case .invalidRegex:
            report(SearchMessages.invalidRegex, hint: Self.regexErrorDetail)
        }
    }

    func replace() {
        guard let editor = editorProvider() else { return }
        let text = findText, replacement = replaceText
        guard !text.isEmpty else { return }
        remember(find: text, replace: replacement)
        switch SearchEngine(editor: editor).replace(text, with: replacement, options: options,
                                                    stopAfterReplacing: Preferences.current.replaceStopsWithoutFindingNext) {
        case .replacedOnly: report(SearchMessages.replacedOnly)
        case .readOnly: report(SearchMessages.replaceReadOnly)
        case .invalidRegex: report(SearchMessages.invalidRegex, hint: Self.regexErrorDetail)
        case .notFound: report(SearchMessages.replaceNotFound(scope: findScope(options)), hint: SearchMessages.hint(for: options))
        case .foundOnly: report(nil)
        case .replaced(let next):
            switch next {
            case .found(_, wrapped: true):
                report(options.effectiveBackward ? SearchMessages.replaceTopReached : SearchMessages.replaceEndReached)
            case .found: report(SearchMessages.replacedNextFound)
            case .notFound: report(SearchMessages.replacedNoMore)
            case .invalidRegex: report(SearchMessages.invalidRegex, hint: Self.regexErrorDetail)
            }
        }
    }

    func replaceAll() {
        guard let editor = editorProvider() else { return }
        let text = findText, replacement = replaceText
        guard !text.isEmpty else { return }
        remember(find: text, replace: replacement)
        switch SearchEngine(editor: editor).replaceAll(text, with: replacement, options: options) {
        case .readOnly: report(SearchMessages.replaceAllReadOnly)
        case .invalidRegex: report(SearchMessages.invalidRegex, hint: Self.regexErrorDetail)
        case .done(let n, let scope): report(SearchMessages.replacedAll(n, scope: scope))
        }
        updateSelectionDependentControls(autoCheck: false)
    }

    func count() {
        guard let editor = editorProvider() else { return }
        let text = findText
        guard !text.isEmpty else { return }
        remember(find: text)
        switch SearchEngine(editor: editor).count(text, options: options) {
        case .invalidRegex: report(SearchMessages.invalidRegex, hint: Self.regexErrorDetail)
        case .readOnly: break
        case .done(let n, let scope):
            report(SearchMessages.count(n, scope: scope), hint: n == 0 ? SearchMessages.hint(for: options) : nil)
        }
    }

    /// Find All in Current Document / in All Opened Documents: the hits go to the Search results
    /// panel. With hits the dialog steps aside, as upstream's does.
    func findAll(inOpenedDocuments: Bool) {
        let text = findText
        guard !text.isEmpty else { return }
        let (current, all) = documentsProvider()
        let documents = inOpenedDocuments ? all : current.map { [$0] } ?? []
        guard !documents.isEmpty else { return }
        remember(find: text)
        var opts = options
        if inOpenedDocuments { opts.inSelection = false }
        var files: [SearchResultsFile] = []
        var total = 0
        for document in documents {
            switch SearchEngine(editor: document.editor).findAll(text, options: opts, path: document.path) {
            case .invalidRegex:
                report(SearchMessages.invalidRegex, hint: Self.regexErrorDetail)
                return
            case .found(let hits) where !hits.isEmpty:
                let count = hits.reduce(0) { $0 + $1.ranges.count }
                files.append(SearchResultsFile(path: document.path, header: SearchResultsFormat.fileHeader(path: document.path, hits: count), hits: hits))
                total += count
            case .found:
                break
            }
        }
        let limited = !inOpenedDocuments && isLimitedToSelection(documents[0].editor, opts)
        let header = SearchResultsFormat.searchHeader(term: text, hits: total, files: files.count, searched: documents.count,
                                                      inSelection: limited, options: opts)
        report(nil)
        resultsSink(SearchResultsBlock(header: header, files: files, hitCount: total))
        if total > 0 && !Preferences.current.findDialogStaysOpen { close() }
    }

    private func isLimitedToSelection(_ editor: ScintillaView, _ opts: SearchOptions) -> Bool {
        guard opts.inSelection, SearchEngine(editor: editor).hasUsableSelection else { return false }
        return !(editor.send(SCI_GETSELECTIONSTART) == 0 && editor.send(SCI_GETSELECTIONEND) == editor.send(SCI_GETLENGTH))
    }

    func replaceAllInOpenedDocuments() {
        let text = findText, replacement = replaceText
        guard !text.isEmpty else { return }
        if Preferences.current.confirmReplaceInAllOpened,
           !confirm("Are you sure?", "Are you sure you want to replace all occurrences in all open documents?", "Replace All") { return }
        remember(find: text, replace: replacement)
        var opts = options
        opts.inSelection = false
        opts.wrapAround = true
        var total = 0
        for document in documentsProvider().all where document.editor.send(SCI_GETREADONLY) == 0 {
            switch SearchEngine(editor: document.editor).replaceAll(text, with: replacement, options: opts) {
            case .invalidRegex:
                report(SearchMessages.invalidRegex, hint: Self.regexErrorDetail)
                return
            case .done(let n, _): total += n
            case .readOnly: break
            }
        }
        report(SearchMessages.replacedInOpenedFiles(total))
    }

    func markAll() {
        guard let editor = editorProvider() else { return }
        let text = findText
        guard !text.isEmpty else { return }
        remember(find: text)
        switch Marker(editor: editor).markAll(text, options: options, bookmarkLine: options.bookmarkLine, purge: options.purge) {
        case .invalidRegex: report(SearchMessages.invalidRegex, hint: Self.regexErrorDetail)
        case .readOnly: break
        case .done(let n, let scope):
            report(SearchMessages.marked(n, scope: scope), hint: n == 0 ? SearchMessages.hint(for: options) : nil)
        }
    }

    func clearMarks() {
        guard let editor = editorProvider() else { return }
        Marker(editor: editor).clearMarks(inSelection: options.inSelection && SearchEngine(editor: editor).hasUsableSelection,
                                          bookmarkLine: options.bookmarkLine)
        report(nil)
    }

    func copyMarkedText() {
        guard let editor = editorProvider(), let text = Marker(editor: editor).markedText([MarkIndicator.findMark]) else { return }
        Clipboard.copy(text)
    }

    /// Use Selection for Find (Ctrl+E on the Mac's ⌘E): the selection becomes Find what.
    func useSelectionForFind() {
        guard let editor = editorProvider(), let text = Self.seedText(from: editor) else { beep(); return }
        findText = text
    }

    /// Select and Find Next / Previous (Ctrl+F3 / Ctrl+Shift+F3): the selection or the word at
    /// the caret, searched in Normal mode with the dialog's case, word and wrap options.
    func selectAndFindNext(reversed: Bool) {
        guard let editor = editorProvider(), let text = Self.seedText(from: editor) else { beep(); return }
        findText = text
        var opts = options
        opts.mode = .normal
        opts.backward = reversed
        let outcome = SearchEngine(editor: editor).findNext(text, options: opts)
        remember(find: text)
        switch outcome {
        case .found(_, let wrapped):
            report(wrapped ? (reversed ? SearchMessages.topReached : SearchMessages.endReached) : nil)
        case .notFound, .invalidRegex:
            report(SearchMessages.cantFind(text, scope: findScope(opts)))
        }
    }

    // MARK: - Macros (MAC-95)

    func currentSearchStep(_ operation: SearchMacroStep.Operation) -> SearchMacroStep {
        SearchMacroStep(operation: operation, findText: findText, replaceText: replaceText,
                        options: options, directory: directory, filters: filters)
    }

    private func record(_ operation: SearchMacroStep.Operation) { onRecord?(currentSearchStep(operation)) }

    /// Playback of a recorded dialog operation; the dialog's own state is put back afterwards.
    func perform(_ step: SearchMacroStep) {
        let saved = (findText, replaceText, options, directory, filters)
        findText = step.findText
        replaceText = step.replaceText
        options = step.options
        directory = step.directory
        filters = step.filters
        let synchronous = runsFindInFilesSynchronously
        runsFindInFilesSynchronously = true
        switch step.operation {
        case .findNext: findNext()
        case .findPrevious: findNext(reversed: true)
        case .replace: replace()
        case .replaceAll: replaceAll()
        case .count: count()
        case .markAll: markAll()
        case .clearMarks: clearMarks()
        case .findAllInCurrent: findAll(inOpenedDocuments: false)
        case .findAllInOpened: findAll(inOpenedDocuments: true)
        case .replaceAllInOpened: replaceAllInOpenedDocuments()
        case .findInFiles: findInFiles(replacing: false)
        case .replaceInFiles: findInFiles(replacing: true)
        }
        runsFindInFilesSynchronously = synchronous
        (findText, replaceText, options, directory, filters) = saved
    }

    // MARK: - Find in Files

    /// "<<": the folder of the active document.
    func fillDirectoryFromActiveDocument() {
        guard let path = documentsProvider().current?.path, path.hasPrefix("/") else { return }
        let folder = (path as NSString).deletingLastPathComponent
        var isDirectory: ObjCBool = false
        if FileManager.default.fileExists(atPath: folder, isDirectory: &isDirectory), isDirectory.boolValue {
            directory = folder
        }
    }

    /// Find All / Replace in Files: every file under Directory matching Filters. Open documents
    /// are searched in their editor (unsaved edits included) and saved after a replace.
    func findInFiles(replacing: Bool) {
        guard runningJob == nil else { return }
        let text = findText, replacement = replaceText
        let folder = (directory as NSString).expandingTildeInPath.trimmingCharacters(in: .whitespaces)
        var isDirectory: ObjCBool = false
        guard !folder.isEmpty, FileManager.default.fileExists(atPath: folder, isDirectory: &isDirectory), isDirectory.boolValue else {
            beep()
            gtk_widget_grab_focus(entryOf(directoryField))
            return
        }
        let filter = FileFilter(filters)
        filters = filter.text
        if replacing && !confirm("Are you sure?", "Are you sure you want to replace all occurrences in:\n\n\(directory)\n\nFor file type:\n\n\(filter.text)", "Replace") {
            return
        }
        remember(find: text, replace: replacing ? replacement : nil)
        filterHistory.add(filter.text)
        directoryHistory.add(directory)
        reloadHistoryLists()
        saveState()

        let opts = options
        let open = Dictionary(documentsProvider().all.compactMap { document -> (String, FindInFilesJob.OpenDocument)? in
            guard document.path.hasPrefix("/") else { return nil }
            let key = URL(fileURLWithPath: document.path).resolvingSymlinksInPath().path
            return (key, FindInFilesJob.OpenDocument(editor: document.editor, save: document.save ?? {}))
        }, uniquingKeysWith: { first, _ in first })
        let makeJob: ([URL]) -> FindInFilesJob = { files in
            FindInFilesJob(text: text, kind: replacing ? .replace(replacement) : .findAll, options: opts, files: files) {
                open[$0.resolvingSymlinksInPath().path]
            }
        }
        let root = URL(fileURLWithPath: folder, isDirectory: true)

        if runsFindInFilesSynchronously {
            let files = FileCollector.files(in: root, filter: filter, recursive: opts.inAllSubfolders,
                                            includeHiddenFolders: opts.inHiddenFolders) ?? []
            finish(makeJob(files).runToCompletion())
            return
        }

        let progress = FindInFilesProgressWindow(title: replacing ? "Replace In Files progress..." : "Find In Files progress...", parent: parent)
        self.progress = progress
        let cancelled = CancelFlag()
        progress.onCancel = { [weak self] in
            cancelled.set()
            self?.runningJob?.cancel()
        }
        progress.showDiscovering(folder)
        // The folder walk runs on a background thread; the search itself on the main loop, a
        // slice per turn, so the window keeps drawing and Cancel is heard.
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

    private func finish(_ outcome: FindInFilesJob.Outcome) {
        switch outcome {
        case .invalidRegex:
            report(SearchMessages.invalidRegex, hint: Self.regexErrorDetail)
        case .found(let block):
            report(nil)
            resultsSink(block)
            if block.hitCount > 0 && !Preferences.current.findDialogStaysOpen { close() }
        case .replaced(let n, let failed):
            report(SearchMessages.replacedInFiles(n), hint: failed.isEmpty ? nil : "Could not write:\n" + failed.joined(separator: "\n"))
        case .cancelled:
            report(nil)
        }
    }

    // MARK: - State

    /// Boost's own explanation of the last invalid regex, shown as the status line's tooltip.
    static var regexErrorDetail: String? {
        let message = String(cString: InkpadRegexErrorMessage())
        return message.isEmpty ? nil : message
    }

    private func findScope(_ opts: SearchOptions) -> SearchScope {
        opts.wrapAround ? .entireFile : (opts.effectiveBackward ? .startToCaret : .caretToEnd)
    }

    static func color(_ kind: SearchStatusKind) -> String {
        switch kind {
        case .notFound: return "#c01c28"
        case .message: return "#1c71d8"
        case .wrapped: return "#26a269"
        case .warning: return "#e66100"
        }
    }

    private func report(_ newStatus: SearchStatus?, hint: String? = nil) {
        status = newStatus
        statusHint = hint
        if let newStatus {
            let escaped = takeString(g_markup_escape_text(newStatus.text, -1)) ?? newStatus.text
            gtk_label_set_markup(gcast(raw(statusLabel)), "<span foreground=\"\(Self.color(newStatus.kind))\">\(escaped)</span>")
        } else {
            gtk_label_set_text(gcast(raw(statusLabel)), "")
        }
        gtk_widget_set_tooltip_text(statusLabel, hint)
        if newStatus?.kind == .notFound { beep() }
    }

    private func remember(find: String, replace: String? = nil) {
        findHistory.add(find)
        if let replace { replaceHistory.add(replace) }
        reloadHistoryLists()
        saveState()
    }

    private func reloadHistoryLists() {
        for (field, history) in [(findField, findHistory), (replaceField, replaceHistory),
                                 (filtersField, filterHistory), (directoryField, directoryHistory)] {
            setComboItems(field, history.items)
        }
    }

    private func saveState() {
        if let data = try? JSONEncoder().encode(options) { defaults.set(data, forKey: Self.optionsKey) }
        defaults.set(findHistory.saved, forKey: Self.findHistoryKey)
        defaults.set(replaceHistory.saved, forKey: Self.replaceHistoryKey)
        defaults.set(filterHistory.saved, forKey: Self.filterHistoryKey)
        defaults.set(directoryHistory.saved, forKey: Self.directoryHistoryKey)
    }

    func setOptions(_ change: (inout SearchOptions) -> Void) { change(&options) }

    func setTab(_ newTab: Tab) {
        tab = newTab
        isSyncing = true
        setOn(tabButtons[newTab.rawValue], true)
        isSyncing = false
        let replacing = newTab == .replace, marking = newTab == .mark, inFiles = newTab == .findInFiles
        gtk_window_set_title(gcast(raw(window)), ["Find", "Replace", "Find in Files", "Mark"][newTab.rawValue])
        replaceRow.forEach { setVisible($0, replacing || inFiles) }
        filesRows.forEach { setVisible($0, inFiles) }
        setVisible(bookmarkLineBox, marking)
        setVisible(purgeBox, marking)
        setVisible(backwardBox, !inFiles && !marking)
        setVisible(wrapBox, !inFiles)
        setVisible(inSelectionBox, !inFiles)
        setVisible(subfoldersBox, inFiles)
        setVisible(hiddenFoldersBox, inFiles)
        let shown: [Tab: [String]] = [
            .find: ["Find Next", "Count", "Find All in Current Document", "Find All in All Opened Documents"],
            .replace: ["Find Next", "Replace", "Replace All", "Replace All in All Opened Documents"],
            .findInFiles: ["Find All", "Replace in Files"],
            .mark: ["Mark All", "Clear all marks", "Copy Marked Text"],
        ]
        for (title, widget) in buttons where title != "Close" { setVisible(widget, shown[newTab]!.contains(title)) }
        gtk_window_resize(gcast(raw(window)), 1, 1)
    }

    func updateSelectionDependentControls(autoCheck: Bool) {
        guard let editor = editorProvider() else { return }
        let usable = SearchEngine(editor: editor).hasUsableSelection
        setEnabled(inSelectionBox, usable)
        if !usable {
            options.inSelection = false
        } else if autoCheck {
            let length = editor.send(SCI_GETSELECTIONEND) - editor.send(SCI_GETSELECTIONSTART)
            let threshold = Preferences.current.inSelectionThreshold
            if threshold > 0 && length >= threshold { options.inSelection = true }
        }
    }

    private func syncControls() {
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
            let title = ["Find", "Replace", "Find in Files", "Mark"][tab.rawValue]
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
        let actions: [(String, () -> Void)] = [
            ("Find Next", { [weak self] in self?.record(.findNext); self?.findNext() }),
            ("Count", { [weak self] in self?.record(.count); self?.count() }),
            ("Replace", { [weak self] in self?.record(.replace); self?.replace() }),
            ("Replace All", { [weak self] in self?.record(.replaceAll); self?.replaceAll() }),
            ("Replace All in All Opened Documents", { [weak self] in self?.record(.replaceAllInOpened); self?.replaceAllInOpenedDocuments() }),
            ("Find All in Current Document", { [weak self] in self?.record(.findAllInCurrent); self?.findAll(inOpenedDocuments: false) }),
            ("Find All in All Opened Documents", { [weak self] in self?.record(.findAllInOpened); self?.findAll(inOpenedDocuments: true) }),
            ("Find All", { [weak self] in self?.record(.findInFiles); self?.findInFiles(replacing: false) }),
            ("Replace in Files", { [weak self] in self?.record(.replaceInFiles); self?.findInFiles(replacing: true) }),
            ("Mark All", { [weak self] in self?.record(.markAll); self?.markAll() }),
            ("Clear all marks", { [weak self] in self?.record(.clearMarks); self?.clearMarks() }),
            ("Copy Marked Text", { [weak self] in self?.copyMarkedText() }),
            ("Close", { [weak self] in self?.close() }),
        ]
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

    private func enterPressed(reversed: Bool) {
        switch tab {
        case .findInFiles: record(.findInFiles); findInFiles(replacing: false)
        case .mark: record(.markAll); markAll()
        default: record(reversed ? .findPrevious : .findNext); findNext(reversed: reversed)
        }
    }
}

/// Cancel, as seen from the folder walk on its background thread.
final class CancelFlag: @unchecked Sendable {
    private let lock = NSLock()
    private var value = false
    var isSet: Bool { lock.lock(); defer { lock.unlock() }; return value }
    func set() { lock.lock(); value = true; lock.unlock() }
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
