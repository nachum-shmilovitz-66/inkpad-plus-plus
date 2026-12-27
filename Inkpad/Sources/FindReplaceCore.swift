#if os(Linux) || os(iOS)
import Foundation

/// The platform-neutral part of upstream's Find / Replace dialog (MAC-93 on Linux, shared since
/// MAC-102 for iOS): Find, Replace, Find in Files and Mark with upstream's options, search modes,
/// status messages, histories and macro steps, driving the shared SearchEngine, Marker and
/// FindInFilesJob. Linux's dialog and iOS's sheet subclass it and supply the controls through the
/// overridable hooks below; the Mac keeps its AppKit FindReplaceController, so the file is empty there.
class FindReplaceCore {
    enum Tab: Int, CaseIterable { case find, replace, findInFiles, mark }
    enum Field: CaseIterable { case find, replace, filters, directory }

    static let tabTitles = ["Find", "Replace", "Find in Files", "Mark"]

    /// The editor the dialog acts on: the window's active document.
    var editorProvider: () -> ScintillaView?
    /// Find All's documents: the active one and every open one.
    var documentsProvider: () -> (current: SearchDocument?, all: [SearchDocument]) = { (nil, []) }
    /// Where Find All's results go: the Search results panel.
    var resultsSink: (SearchResultsBlock) -> Void = { _ in }
    /// Yes/no questions (Replace in Files, Replace All in All Opened Documents). Tests replace it.
    var confirm: (_ text: String, _ detail: String, _ yes: String) -> Bool = { _, _, _ in false }
    /// Puts text on the clipboard (Copy Marked Text).
    var copyToClipboard: (String) -> Void = { _ in }
    /// Find in Files runs a slice of files per main-loop turn behind a progress display; the tests
    /// and macros run it in one go.
    var runsFindInFilesSynchronously = false
    /// A search the macro recorder should see (MAC-95).
    var onRecord: ((SearchMacroStep) -> Void)?
    var runningJob: FindInFilesJob?

    private let defaults: UserDefaults
    var options: SearchOptions { didSet { optionsDidChange(); saveState() } }
    private(set) var findHistory: FindHistory
    private(set) var replaceHistory: FindHistory
    private(set) var filterHistory: FindHistory
    private(set) var directoryHistory: FindHistory
    private(set) var status: SearchStatus?
    private(set) var statusHint: String?
    private(set) var tab: Tab = .find
    /// Whether In selection can be ticked: the active editor has a usable selection.
    private(set) var isInSelectionUsable = true
    private var storedText: [Field: String] = [:]

    private static let optionsKey = "FindOptions"
    private static let findHistoryKey = "FindHistory"
    private static let replaceHistoryKey = "ReplaceHistory"
    private static let filterHistoryKey = "FindInFilesFilterHistory"
    static let directoryHistoryKey = "FindInFilesDirectoryHistory"

    init(defaults: UserDefaults = AppEnvironment.defaults, editorProvider: @escaping () -> ScintillaView?) {
        self.defaults = defaults
        self.editorProvider = editorProvider
        var saved = defaults.data(forKey: Self.optionsKey).flatMap { try? JSONDecoder().decode(SearchOptions.self, from: $0) }
            ?? SearchOptions()
        saved.inSelection = false
        options = saved
        findHistory = FindHistory(defaults.stringArray(forKey: Self.findHistoryKey) ?? [])
        replaceHistory = FindHistory(defaults.stringArray(forKey: Self.replaceHistoryKey) ?? [])
        filterHistory = FindHistory(defaults.stringArray(forKey: Self.filterHistoryKey) ?? [])
        directoryHistory = FindHistory(defaults.stringArray(forKey: Self.directoryHistoryKey) ?? [])
    }

    // MARK: - Hooks for the platform's controls (the defaults keep everything in memory)

    func text(of field: Field) -> String { storedText[field] ?? "" }
    func setText(_ text: String, of field: Field) { storedText[field] = text }
    /// Brings the dialog up with Find what focused.
    func present() {}
    func close() {}
    var isShown: Bool { false }
    func statusDidChange() {}
    func historiesDidChange() {}
    func optionsDidChange() {}
    func tabDidChange() {}
    func inSelectionUsabilityDidChange() {}
    /// Find in Files was asked for with no usable directory.
    func directoryIsMissing() { beep() }
    func beep() {}
    /// Find in Files' asynchronous run: collect `root`'s files, then step the job, reporting
    /// through `finish`. The default runs in one go.
    func runFindInFiles(root: URL, filter: FileFilter, options opts: SearchOptions, replacing: Bool,
                        makeJob: @escaping ([URL]) -> FindInFilesJob) {
        let files = FileCollector.files(in: root, filter: filter, recursive: opts.inAllSubfolders,
                                        includeHiddenFolders: opts.inHiddenFolders) ?? []
        finish(makeJob(files).runToCompletion())
    }

    // MARK: - Text

    var findText: String {
        get { text(of: .find) }
        set { setText(newValue, of: .find) }
    }
    var replaceText: String {
        get { text(of: .replace) }
        set { setText(newValue, of: .replace) }
    }
    var directory: String {
        get { text(of: .directory) }
        set { setText(newValue, of: .directory) }
    }
    var filters: String {
        get { text(of: .filters) }
        set { setText(newValue, of: .filters) }
    }

    // MARK: - Opening

    /// Search › Find… / Replace… / Find in Files… / Mark…: seeds Find what from the selection or
    /// the word at the caret and focuses it.
    func show(_ tab: Tab) {
        seedFromSelection()
        setTab(tab)
        updateSelectionDependentControls(autoCheck: true)
        present()
    }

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
        case .tooComplex: reportGivenUp()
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
        case .tooComplex: reportGivenUp()
        case .notFound: report(SearchMessages.replaceNotFound(scope: findScope(options)), hint: SearchMessages.hint(for: options))
        case .foundOnly: report(nil)
        case .replaced(let next):
            switch next {
            case .found(_, wrapped: true):
                report(options.effectiveBackward ? SearchMessages.replaceTopReached : SearchMessages.replaceEndReached)
            case .found: report(SearchMessages.replacedNextFound)
            case .notFound: report(SearchMessages.replacedNoMore)
            case .invalidRegex: report(SearchMessages.invalidRegex, hint: Self.regexErrorDetail)
            case .tooComplex: reportGivenUp(SearchMessages.replacedNextTooComplex)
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
        case .tooComplex: reportGivenUp(SearchMessages.replaceAllTooComplex)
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
        case .tooComplex: reportGivenUp()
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
            case .tooComplex:
                reportGivenUp()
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
        var givenUp: [String] = []
        for document in documentsProvider().all where document.editor.send(SCI_GETREADONLY) == 0 {
            switch SearchEngine(editor: document.editor).replaceAll(text, with: replacement, options: opts) {
            case .invalidRegex:
                report(SearchMessages.invalidRegex, hint: Self.regexErrorDetail)
                return
            case .tooComplex: givenUp.append(document.path)
            case .done(let n, _): total += n
            case .readOnly: break
            }
        }
        let status = SearchMessages.replacedInOpenedFiles(total, givenUp: givenUp.count)
        if givenUp.isEmpty { report(status) } else { reportGivenUp(status, hint: SearchMessages.problems(givenUp: givenUp)) }
    }

    func markAll() {
        guard let editor = editorProvider() else { return }
        let text = findText
        guard !text.isEmpty else { return }
        remember(find: text)
        switch Marker(editor: editor).markAll(text, options: options, bookmarkLine: options.bookmarkLine, purge: options.purge) {
        case .invalidRegex: report(SearchMessages.invalidRegex, hint: Self.regexErrorDetail)
        case .tooComplex: reportGivenUp()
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
        copyToClipboard(text)
    }

    /// Use Selection for Find (Ctrl+E; ⌘E on the Mac and iPad): the selection becomes Find what.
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
        case .notFound, .invalidRegex, .tooComplex:  // plain text has no time limit
            report(SearchMessages.cantFind(text, scope: findScope(opts)))
        }
    }

    /// A button press: the operation is recorded for macros, then run.
    func run(_ operation: SearchMacroStep.Operation) {
        record(operation)
        switch operation {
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
    }

    /// Return in a field: the tab's main command; Shift+Return searches backward.
    func enterPressed(reversed: Bool) {
        switch tab {
        case .findInFiles: run(.findInFiles)
        case .mark: run(.markAll)
        default: run(reversed ? .findPrevious : .findNext)
        }
    }

    // MARK: - Macros (MAC-95)

    func currentSearchStep(_ operation: SearchMacroStep.Operation) -> SearchMacroStep {
        SearchMacroStep(operation: operation, findText: findText, replaceText: replaceText,
                        options: options, directory: directory, filters: filters)
    }

    func record(_ operation: SearchMacroStep.Operation) { onRecord?(currentSearchStep(operation)) }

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
        let recorder = onRecord
        onRecord = nil
        run(step.operation)
        onRecord = recorder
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
            directoryIsMissing()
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
        historiesDidChange()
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
        } else {
            runFindInFiles(root: root, filter: filter, options: opts, replacing: replacing, makeJob: makeJob)
        }
    }

    /// Reports a finished Find in Files job.
    func finish(_ outcome: FindInFilesJob.Outcome) {
        switch outcome {
        case .invalidRegex:
            report(SearchMessages.invalidRegex, hint: Self.regexErrorDetail)
        case .found(let block, let givenUp):
            if givenUp.isEmpty {
                report(nil)
            } else {
                reportGivenUp(SearchMessages.notSearched(givenUp.count), hint: SearchMessages.problems(givenUp: givenUp, replacing: false))
            }
            resultsSink(block)
            // With files left out it stays open: its status line says so.
            if block.hitCount > 0 && givenUp.isEmpty && !Preferences.current.findDialogStaysOpen { close() }
        case .replaced(let n, let failed, let givenUp):
            let status = SearchMessages.replacedInFiles(n, givenUp: givenUp.count)
            let hint = SearchMessages.problems(notWritten: failed, givenUp: givenUp)
            if givenUp.isEmpty { report(status, hint: hint) } else { reportGivenUp(status, hint: hint) }
        case .cancelled:
            report(nil)
        }
    }

    // MARK: - State

    /// Boost's own explanation of the last invalid regex, shown with the status line.
    static var regexErrorDetail: String? {
        let message = String(cString: InkpadRegexErrorMessage())
        return message.isEmpty ? nil : message
    }

    private func findScope(_ opts: SearchOptions) -> SearchScope {
        opts.wrapAround ? .entireFile : (opts.effectiveBackward ? .startToCaret : .caretToEnd)
    }

    func report(_ newStatus: SearchStatus?, hint: String? = nil) {
        status = newStatus
        statusHint = hint
        statusDidChange()
        if newStatus?.kind == .notFound { beep() }
    }

    /// The expression takes too long for the text (#21): said in the status line, and a macro ends there.
    private func reportGivenUp(_ status: SearchStatus = SearchMessages.tooComplex, hint: String? = SearchMessages.tooComplexHint) {
        MacroRecorder.shared.searchGaveUp()
        report(status, hint: hint)
    }

    private func remember(find: String, replace: String? = nil) {
        findHistory.add(find)
        if let replace { replaceHistory.add(replace) }
        historiesDidChange()
        saveState()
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
        tabDidChange()
    }

    /// The commands each tab shows, upstream's order.
    static let commands: [Tab: [(title: String, operation: SearchMacroStep.Operation?)]] = [
        .find: [("Find Next", .findNext), ("Count", .count), ("Find All in Current Document", .findAllInCurrent),
                ("Find All in All Opened Documents", .findAllInOpened)],
        .replace: [("Find Next", .findNext), ("Replace", .replace), ("Replace All", .replaceAll),
                   ("Replace All in All Opened Documents", .replaceAllInOpened)],
        .findInFiles: [("Find All", .findInFiles), ("Replace in Files", .replaceInFiles)],
        .mark: [("Mark All", .markAll), ("Clear all marks", .clearMarks), ("Copy Marked Text", nil)],
    ]

    func updateSelectionDependentControls(autoCheck: Bool) {
        guard let editor = editorProvider() else { return }
        let usable = SearchEngine(editor: editor).hasUsableSelection
        isInSelectionUsable = usable
        inSelectionUsabilityDidChange()
        if !usable {
            options.inSelection = false
        } else if autoCheck {
            let length = editor.send(SCI_GETSELECTIONEND) - editor.send(SCI_GETSELECTIONSTART)
            let threshold = Preferences.current.inSelectionThreshold
            if threshold > 0 && length >= threshold { options.inSelection = true }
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
#endif
