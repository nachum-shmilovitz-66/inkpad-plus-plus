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
        let data = try TextFile.read(url)
        let loaded = TextFile.decode(data)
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
        applyLanguage(LanguageCatalog.shared.language(for: url, content: data))
        RecentFilesStore.shared.record(url)
        AppEnvironment.noteRecentDocument(url)
        changed()
    }

    /// Writes the document in its encoding, through links and keeping the file's mode (FileWriter).
    func write(to url: URL) throws {
        let data = try TextFile.encode(view.utf8Bytes(), as: format.encoding)
        try FileWriter.write(data, to: url)
        format.markSaved()
        isMissingOnDisk = false
        view.send(SCI_SETSAVEPOINT)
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
        guard let fileURL else { return .none }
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
    }

    func applyLanguage(_ info: LanguageInfo) {
        language = info
        EditorStyler.apply(language: info, theme: ThemeManager.shared.current, to: view)
    }

    /// upstream's Encoding › Convert to …; throws, changing nothing, when the text cannot be
    /// represented in `target`.
    func convertEncoding(to target: TextEncoding) throws {
        guard target != format.encoding else { return }
        try format.convert(view.utf8Bytes(), to: target)
        changed()
    }

    /// upstream's EOL Conversion: every line ending rewritten as one undoable edit, and `target`
    /// what Enter inserts from now on. The caret keeps its line and column.
    func convertLineEndings(to target: LineEnding) {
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
                                     bookmarks: bookmarks, language: language.name)
    }

    func changed() { onChange?() }
}
