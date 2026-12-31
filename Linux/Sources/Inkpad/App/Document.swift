/// One open document of the Linux window (MAC-92): a tab's editor and its file state. It plays the
/// part EditorTab plays on the Mac, with the same shared pieces underneath (TextFile, FileFormat,
/// LanguageCatalog, EditorStyler, FileSnapshot, ExternalChangePolicy).
final class Document {
    let view = ScintillaView()
    let untitledNumber: Int

    private(set) var fileURL: URL?
    private(set) var format = FileFormat(encoding: .utf8)
    private(set) var language: LanguageInfo = LanguageCatalog.shared.plainText
    /// The file was deleted behind the editor and the user kept it: it counts as unsaved.
    private(set) var isMissingOnDisk = false
    /// What the file on disk looked like when it was last read or written, for File Status
    /// Auto-Detection.
    private(set) var diskSnapshot: FileSnapshot?
    /// View › Monitoring (tail -f): the tab follows the file, read-only (MAC-94).
    private(set) var isMonitoring = false
    private var monitorSnapshot: FileSnapshot?
    private var monitorDecoder: IncrementalDecoder?
    private var monitorTimer: guint = 0
    /// Edit › Read-Only (MAC-95): the user's own lock, apart from monitoring's.
    var isReadOnlyByUser = false { didSet { applyReadOnly() } }

    /// Called after anything the tab label, the title or the status bar shows has changed.
    var onChange: (() -> Void)?

    init(untitledNumber: Int) {
        self.untitledNumber = untitledNumber
        EditorStyler.configureEditor(view)
        let prefs = Preferences.current
        view.send(SCI_SETEOLMODE, prefs.newDocLineEnding.rawValue)
        format = FileFormat(encoding: prefs.newDocEncoding.encoding)
        applyLanguage(LanguageCatalog.shared.language(named: prefs.newDocLanguage) ?? LanguageCatalog.shared.plainText)
        view.send(SCI_EMPTYUNDOBUFFER)
        view.send(SCI_SETSAVEPOINT)
    }

    // MARK: - Clones (MAC-96, as the Mac's EditorTab twins)

    /// The other view's editor on the same document.
    private(set) weak var twin: Document?
    /// The clone; the original owns saving and the file watching.
    private(set) var isClone = false

    /// Clone to Other View: a second editor on `original`'s document. Edits, undo and saving are
    /// shared; caret and scrolling are each view's own.
    init(cloneOf original: Document) {
        untitledNumber = original.untitledNumber
        EditorStyler.configureEditor(view)
        view.send(SCI_SETDOCPOINTER, 0, original.view.send(SCI_GETDOCPOINTER))
        isClone = true
        twin = original
        original.twin = self
        applyLanguage(original.language)
        adoptDocumentState(from: original)
    }

    /// The twin's path, encoding, language and disk state (after a save, reload or Save As).
    func adoptDocumentState(from other: Document) {
        fileURL = other.fileURL
        format = other.format
        diskSnapshot = other.diskSnapshot
        isMissingOnDisk = other.isMissingOnDisk
        if isTable != other.isTable { isTable = other.isTable; applyReadOnly() }
        if language.name != other.language.name { applyLanguage(other.language) }
        changed()
    }

    /// Closing one of two twins: the one left owns the document.
    func detachFromTwin() {
        guard let twin else { return }
        twin.twin = nil
        twin.isClone = false
        twin.changed()
        self.twin = nil
    }

    var isModified: Bool { view.send(SCI_GETMODIFY) != 0 || format.isEncodingChanged || isMissingOnDisk }
    /// An empty, untouched "new N": opening a file replaces it instead of adding a tab, as upstream.
    var isPristineUntitled: Bool { fileURL == nil && !isModified && view.send(SCI_GETLENGTH) == 0 }
    var displayName: String { TabTitle.displayName(url: fileURL, untitledNumber: untitledNumber) }
    var tabLabel: String { TabTitle.tabLabel(displayName: displayName, isModified: isModified) }
    var lineEnding: LineEnding { LineEnding(rawValue: view.send(SCI_GETEOLMODE)) ?? .lf }
    var text: String { String(decoding: view.utf8Bytes(), as: UTF8.self) }

    var caretPosition: Int { view.send(SCI_GETCURRENTPOS) }
    var firstVisibleLine: Int { view.send(SCI_GETFIRSTVISIBLELINE) }
    var bookmarks: [Int] {
        get { Marker(editor: view).bookmarkedLines }
        set { Marker(editor: view).setBookmarks(newValue) }
    }

    // MARK: - Files

    func load(_ url: URL) throws {
        let (data, loaded) = try TextFile.load(url)
        view.send(SCI_SETREADONLY, 0)  // reloading a read-only document
        view.setUTF8Bytes(loaded.utf8)
        if let eol = loaded.lineEnding { view.send(SCI_SETEOLMODE, eol.rawValue) }
        view.send(SCI_EMPTYUNDOBUFFER)
        view.send(SCI_SETSAVEPOINT)
        view.send(SCI_SETEMPTYSELECTION, 0)
        view.send(SCI_SETFIRSTVISIBLELINE, 0)
        fileURL = url
        format = FileFormat(encoding: loaded.encoding)
        isMissingOnDisk = false
        diskSnapshot = FileSnapshot.of(path: url.path)
        isTable = loaded.isTable
        refreshFileLock()
        applyLanguage(TextFile.language(for: url, content: data, isTable: isTable))
        RecentFilesStore.shared.record(url)
        AppEnvironment.noteRecentDocument(url)
        changed()
    }

    /// Writes the document in its encoding, through links and keeping the file's mode (FileWriter).
    func write(to url: URL) throws {
        if isTable { try TextFile.checkTable(from: fileURL, to: url) }
        let data = try TextFile.encode(view.utf8Bytes(), as: format.encoding)
        try FileWriter.write(data, to: url)
        format.markSaved()
        isMissingOnDisk = false
        view.send(SCI_SETSAVEPOINT)
        if isTable { isTable = false; applyReadOnly() }  // now an ordinary text file
        diskSnapshot = FileSnapshot.of(path: url.path)  // our own write is the new baseline
        if url != fileURL {
            fileURL = url
            applyLanguage(LanguageCatalog.shared.language(for: url, content: view.utf8Bytes()))
            RecentFilesStore.shared.record(url)
            AppEnvironment.noteRecentDocument(url)
        }
        changed()
    }

    /// Reads the file again after another program changed it, keeping the caret and the scroll
    /// position where the new text still has them.
    func reload() throws {
        guard let fileURL else { return }
        let caret = caretPosition, firstVisible = firstVisibleLine, language = language
        try load(fileURL)
        applyLanguage(language)
        restoreViewport(caretPosition: caret, firstVisibleLine: firstVisible)
    }

    func restoreViewport(caretPosition: Int, firstVisibleLine: Int) {
        view.send(SCI_GOTOPOS, min(max(caretPosition, 0), view.send(SCI_GETLENGTH)))
        view.send(SCI_SETFIRSTVISIBLELINE, min(max(firstVisibleLine, 0), max(view.send(SCI_GETLINECOUNT) - 1, 0)))
    }

    // MARK: - File Status Auto-Detection

    /// Looks at the file on disk and says what to do about any change since the last look.
    /// The new state becomes the baseline, so one change is reported once.
    func checkDisk(updateSilently: Bool) -> ExternalChangeAction {
        guard let fileURL, !isMonitoring else { return .none }
        let current = FileSnapshot.of(path: fileURL.path)
        let change = FileChange.classify(previous: diskSnapshot, current: current)
        diskSnapshot = current
        if case .missing = change, isMissingOnDisk { return .none }
        return ExternalChangePolicy.action(for: change, isModified: isModified, updateSilently: updateSilently)
    }

    /// The user kept a deleted file: it stays open, marked unsaved, so saving writes it back.
    func keepDeleted() {
        isMissingOnDisk = true
        changed()
    }

    // MARK: - Language and conversions

    func setLanguage(_ info: LanguageInfo) {
        guard info.name != language.name else { return }
        applyLanguage(info)
        changed()
        twin?.setLanguage(info)  // both views show the document's language
    }

    func applyLanguage(_ info: LanguageInfo) {
        language = info
        EditorStyler.apply(language: info, theme: ThemeManager.shared.current, to: view)
    }

    /// upstream's Encoding › Convert to …; throws, changing nothing, when the text cannot be
    /// represented in `target`.
    func convertEncoding(to target: TextEncoding) throws {
        guard target != format.encoding, !isTable else { return }
        try format.convert(view.utf8Bytes(), to: target)
        changed()
    }

    /// upstream's EOL Conversion: every line ending rewritten as one undoable edit, and `target`
    /// what Enter inserts from now on. The caret keeps its line and column.
    func convertLineEndings(to target: LineEnding) {
        guard !isTable else { return }
        view.send(SCI_SETEOLMODE, target.rawValue)
        let old = view.utf8Bytes()
        let new = LineEnding.convert(old, to: target)
        guard new != old else { changed(); return }
        let pos = view.send(SCI_GETCURRENTPOS)
        let line = view.send(SCI_LINEFROMPOSITION, pos)
        let column = view.send(SCI_GETCOLUMN, pos)
        let firstVisible = view.send(SCI_GETFIRSTVISIBLELINE)
        view.send(SCI_BEGINUNDOACTION)
        view.send(SCI_SETTARGETRANGE, 0, old.count)
        new.withUnsafeBytes { raw in _ = view.send(SCI_REPLACETARGET, raw.count, pointer: raw.baseAddress) }
        view.send(SCI_ENDUNDOACTION)
        view.send(SCI_GOTOPOS, view.send(SCI_FINDCOLUMN, line, column))
        view.send(SCI_SETFIRSTVISIBLELINE, firstVisible)
        changed()
    }

    // MARK: - Session

    var sessionEntry: SessionState.Document? {
        guard let path = fileURL?.standardizedFileURL.path else { return nil }
        return SessionState.Document(path: path, caretPosition: caretPosition, firstVisibleLine: firstVisibleLine,
                                     isMonitoring: isMonitoring, bookmarks: bookmarks, language: language.name)
    }

    func changed() { onChange?() }

    // MARK: - Monitoring (tail -f), as EditorTab's

    enum MonitoringError: LocalizedError {
        case unsavedChanges
        var errorDescription: String? { "Save the document before monitoring it." }
    }

    func startMonitoring(pollMilliseconds: UInt32 = 1000) throws {
        guard !isMonitoring, !isTable, let url = fileURL else { return }
        guard !isModified else { throw MonitoringError.unsavedChanges }
        isMonitoring = true
        do {
            try reloadForMonitoring(url)
        } catch {
            isMonitoring = false
            applyReadOnly()
            throw error
        }
        monitorTimer = every(milliseconds: pollMilliseconds) { [weak self] in
            guard let self, self.isMonitoring else { return false }
            self.checkMonitoredFile()
            return true
        }
        changed()
    }

    func stopMonitoring() {
        guard isMonitoring else { return }
        if monitorTimer != 0 { g_source_remove(monitorTimer) }
        monitorTimer = 0
        monitorSnapshot = nil
        monitorDecoder = nil
        isMonitoring = false
        applyReadOnly()
        diskSnapshot = fileURL.flatMap { FileSnapshot.of(path: $0.path) }
        changed()
    }

    func checkMonitoredFile() {
        guard isMonitoring, let url = fileURL else { return }
        switch FileChange.classify(previous: monitorSnapshot, current: FileSnapshot.of(path: url.path)) {
        case .unchanged: break
        case .appended(let from): appendFromDisk(url, from: from)
        case .replaced: try? reloadForMonitoring(url)
        case .missing: monitorSnapshot = nil
        }
    }

    private func reloadForMonitoring(_ url: URL) throws {
        let data = try TextFile.read(url)
        let loaded = TextFile.decode(data)
        replaceReadOnlyText { view.setUTF8Bytes(loaded.utf8) }
        if let eol = loaded.lineEnding { view.send(SCI_SETEOLMODE, eol.rawValue) }
        format = FileFormat(encoding: loaded.encoding)
        monitorDecoder = IncrementalDecoder(encoding: loaded.encoding)
        monitorSnapshot = FileSnapshot.of(path: url.path).map { FileSnapshot(inode: $0.inode, size: UInt64(data.count), modified: $0.modified) }
        view.send(SCI_DOCUMENTEND)
        changed()
    }

    static let maximumAppend = 64 * 1024 * 1024

    private func appendFromDisk(_ url: URL, from offset: UInt64) {
        guard let handle = try? FileHandle(forReadingFrom: url) else { return }
        defer { try? handle.close() }
        guard (try? handle.seek(toOffset: offset)) != nil, let bytes = try? handle.read(upToCount: Self.maximumAppend), !bytes.isEmpty,
              var decoder = monitorDecoder else { return }
        let text = decoder.feed(bytes)
        monitorDecoder = decoder
        if let current = FileSnapshot.of(path: url.path) {
            monitorSnapshot = FileSnapshot(inode: current.inode, size: offset + UInt64(bytes.count), modified: current.modified)
        }
        guard !text.isEmpty else { return }
        let following = view.send(SCI_GETCURRENTPOS) == view.send(SCI_GETLENGTH)
        replaceReadOnlyText {
            text.withUnsafeBytes { raw in _ = view.send(SCI_APPENDTEXT, raw.count, pointer: raw.baseAddress) }
        }
        if following { view.send(SCI_DOCUMENTEND) }
        changed()
    }

    private func replaceReadOnlyText(_ change: () -> Void) {
        view.send(SCI_SETREADONLY, 0)
        change()
        view.send(SCI_EMPTYUNDOBUFFER)
        view.send(SCI_SETSAVEPOINT)
        applyReadOnly()
    }

    var isReadOnly: Bool { isMonitoring || isReadOnlyByUser || isFileLocked || isTable }

    /// The text shows the table of a Parquet file (#23): read-only, and never saved into that file.
    private(set) var isTable = false

    /// Edit › Read-Only Attribute (MAC-95): on Linux the file's write permission bits.
    private(set) var isFileLocked = false

    func setFileLocked(_ locked: Bool) throws {
        guard let url = fileURL else { return }
        let attributes = try FileManager.default.attributesOfItem(atPath: url.path)
        let mode = (attributes[.posixPermissions] as? NSNumber)?.intValue ?? 0o644
        try FileManager.default.setAttributes([.posixPermissions: locked ? mode & ~0o222 : mode | 0o200], ofItemAtPath: url.path)
        refreshFileLock()
        changed()
    }

    func refreshFileLock() {
        let mode = fileURL.flatMap { try? FileManager.default.attributesOfItem(atPath: $0.path)[.posixPermissions] as? NSNumber }?.intValue
        isFileLocked = mode.map { $0 & 0o200 == 0 } ?? false
        applyReadOnly()
    }

    func applyReadOnly() { view.send(SCI_SETREADONLY, isReadOnly ? 1 : 0) }
}
