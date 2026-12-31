import UIKit

/// One open document of the iOS app (MAC-100): an editor and its file state. It plays the part
/// EditorTab plays on the Mac and Document on Linux, with the same shared pieces underneath
/// (TextFile, FileFormat, LanguageCatalog, EditorStyler).
///
/// Files come from the Files app (or any document provider), so access goes through a
/// security-scoped URL kept open while the document is, and every read and write is coordinated
/// with the provider (NSFileCoordinator): iCloud Drive and others see Inkpad's saves as edits.
final class Document {
    let view: ScintillaView
    let untitledNumber: Int

    private(set) var fileURL: URL?
    private(set) var format = FileFormat(encoding: .utf8)
    private(set) var language: LanguageInfo = LanguageCatalog.shared.plainText
    /// Edit › Read-Only: the user's own lock.
    var isReadOnlyByUser = false { didSet { applyReadOnly() } }

    /// The text shows the table of a Parquet file (#23): read-only, and never saved into that file.
    private(set) var isTable = false
    var isReadOnly: Bool { isReadOnlyByUser || isTable }

    /// Called after anything the title or the status bar shows has changed.
    var onChange: (() -> Void)?
    /// The editor's notifications, with this document as their sender (two views, MAC-105).
    let relay = NotificationRelay()

    /// The URL whose security scope this document holds open.
    private var scopedURL: URL?
    /// The file as last read or written: File Status Auto-Detection compares against it (MAC-101).
    private(set) var diskSnapshot: FileSnapshot?
    /// The file was deleted and the user chose to keep it: unsaved until written back.
    private(set) var isMissingOnDisk = false
    /// Names the document's kept text (UnsavedStore), and says whether it changed since it was kept.
    let unsavedID = UUID().uuidString
    var isUnsavedTextStale = true

    init(untitledNumber: Int, frame: CGRect = .zero) {
        self.untitledNumber = untitledNumber
        view = ScintillaView(frame: frame)
        EditorStyler.configureEditor(view)
        let prefs = Preferences.current
        view.send(SCI_SETEOLMODE, prefs.newDocLineEnding.rawValue)
        format = FileFormat(encoding: prefs.newDocEncoding.encoding)
        applyLanguage(LanguageCatalog.shared.language(named: prefs.newDocLanguage) ?? LanguageCatalog.shared.plainText)
        view.send(SCI_EMPTYUNDOBUFFER)
        view.send(SCI_SETSAVEPOINT)
    }

    deinit { releaseScope() }

    // MARK: - Clones (MAC-105, as the Mac's EditorTab twins and Linux's Document)

    /// The other view's editor on the same document.
    private(set) weak var twin: Document?
    /// The clone; the original owns saving, the file's security scope and the disk checks.
    private(set) var isClone = false

    /// Clone to Other View: a second editor on `original`'s document. Edits, undo and saving are
    /// shared; caret and scrolling are each view's own.
    init(cloneOf original: Document, frame: CGRect = .zero) {
        untitledNumber = original.untitledNumber
        view = ScintillaView(frame: frame)
        EditorStyler.configureEditor(view)
        view.send(SCI_SETDOCPOINTER, 0, original.view.send(SCI_GETDOCPOINTER))
        isClone = true
        twin = original
        original.twin = self
        isReadOnlyByUser = original.isReadOnlyByUser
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

    /// Closing one of two twins: the one left owns the document, and the file's access with it.
    func detachFromTwin() {
        guard let twin else { return }
        if twin.scopedURL == nil { twin.scopedURL = scopedURL }
        scopedURL = nil
        twin.twin = nil
        twin.isClone = false
        twin.changed()
        self.twin = nil
    }

    var isModified: Bool { view.send(SCI_GETMODIFY) != 0 || format.isEncodingChanged || isMissingOnDisk }
    /// An empty, untouched "new N": opening a file replaces it, as upstream.
    var isPristineUntitled: Bool { fileURL == nil && !isModified && view.send(SCI_GETLENGTH) == 0 }
    var displayName: String { TabTitle.displayName(url: fileURL, untitledNumber: untitledNumber) }
    var tabLabel: String { TabTitle.tabLabel(displayName: displayName, isModified: isModified, isReadOnly: isReadOnly) }
    var lineEnding: LineEnding { LineEnding(rawValue: view.send(SCI_GETEOLMODE)) ?? .lf }
    var text: String { String(decoding: view.utf8Bytes(), as: UTF8.self) }
    var caretPosition: Int { view.send(SCI_GETCURRENTPOS) }
    var firstVisibleLine: Int { view.send(SCI_GETFIRSTVISIBLELINE) }

    // MARK: - Files

    /// Reads `url` into the editor: its encoding detected, its line endings kept.
    func load(_ url: URL) throws {
        let scoped = beginScope(url)
        let data: Data, loaded: TextFile.Loaded
        do {
            (data, loaded) = try Self.coordinatedLoad(url)
        } catch {
            if scoped { url.stopAccessingSecurityScopedResource() }
            throw error
        }
        releaseScope()
        if scoped { scopedURL = url }
        view.send(SCI_SETREADONLY, 0)
        view.setUTF8Bytes(loaded.utf8)
        if let eol = loaded.lineEnding { view.send(SCI_SETEOLMODE, eol.rawValue) }
        view.send(SCI_EMPTYUNDOBUFFER)
        view.send(SCI_SETSAVEPOINT)
        view.send(SCI_SETEMPTYSELECTION, 0)
        view.send(SCI_SETFIRSTVISIBLELINE, 0)
        fileURL = url
        format = FileFormat(encoding: loaded.encoding)
        isTable = loaded.isTable
        applyLanguage(TextFile.language(for: url, content: data, isTable: isTable))
        isMissingOnDisk = false
        diskSnapshot = FileSnapshot.of(path: url.path)
        FileBookmarks.shared.remember(url)
        RecentFilesStore.shared.record(url)
        applyReadOnly()
        changed()
    }

    /// Writes the document in its encoding (byte-exact: TextFile.encode).
    func write(to url: URL) throws {
        if isTable { try TextFile.checkTable(from: fileURL, to: url) }
        let data = try TextFile.encode(view.utf8Bytes(), as: format.encoding)
        let scoped = url != scopedURL && beginScope(url)
        do {
            try Self.coordinatedWrite(data, to: url)
        } catch {
            if scoped { url.stopAccessingSecurityScopedResource() }
            throw error
        }
        format.markSaved()
        view.send(SCI_SETSAVEPOINT)
        isMissingOnDisk = false
        if isTable { isTable = false; applyReadOnly() }  // now an ordinary text file
        diskSnapshot = FileSnapshot.of(path: url.path)  // our own write is the new baseline
        if url != fileURL {
            releaseScope()
            if scoped { scopedURL = url }
            fileURL = url
            applyLanguage(LanguageCatalog.shared.language(for: url, content: view.utf8Bytes()))
            FileBookmarks.shared.remember(url)
            RecentFilesStore.shared.record(url)
        }
        changed()
    }

    /// Puts back text that was not saved when the app was closed (#17): the document is modified, and
    /// Undo goes back to the file's text. With `disk`, a change made to the file meanwhile is asked
    /// about, as if the app had been open.
    func restoreUnsaved(_ text: Data, from kept: UnsavedDocument) {
        let encoding = TextEncoding.named(kept.encoding) ?? .utf8
        view.send(SCI_SETREADONLY, 0)
        view.send(SCI_BEGINUNDOACTION)
        view.setUTF8Bytes(text)
        view.send(SCI_ENDUNDOACTION)
        if fileURL == nil || isMissingOnDisk { format = FileFormat(encoding: encoding) } else { try? format.convert(text, to: encoding) }
        if let eol = LineEnding(rawValue: kept.lineEnding) { view.send(SCI_SETEOLMODE, eol.rawValue) }
        if let info = LanguageCatalog.shared.language(named: kept.language) { applyLanguage(info) }
        restoreViewport(caretPosition: kept.caretPosition, firstVisibleLine: kept.firstVisibleLine)
        // The same size and time are the same file, whatever its number in the app's new container.
        if let now = diskSnapshot, let disk = kept.disk, (disk.size, disk.modified) != (now.size, now.modified) { diskSnapshot = disk }
        applyReadOnly()
        changed()
    }

    /// The document of a file that can't be read now (deleted, or its provider is away): unsaved until
    /// written.
    func adoptUnreadableFile(_ url: URL) {
        fileURL = url
        isMissingOnDisk = true
    }

    /// Reads the file again after another program changed it, keeping the caret and the scroll
    /// position where the new text still has them, and the language the user chose.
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

    /// Ends the document's access to its file (closing its tab); a twin left open keeps it.
    func close() {
        detachFromTwin()
        releaseScope()
        onChange = nil
    }

    // MARK: - File Status Auto-Detection (MAC-20's shared policy)

    /// Looks at the file and says what to do about any change since the last look. The new state
    /// becomes the baseline, so one change is reported once.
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

    /// The document's entry in the session; nil for one without a file.
    var sessionEntry: SessionState.Document? {
        guard let fileURL else { return nil }
        return SessionState.Document(path: fileURL.standardizedFileURL.path, caretPosition: caretPosition,
                                     firstVisibleLine: firstVisibleLine, language: language.name)
    }

    /// Saves to the document's own file.
    func save() throws {
        guard let fileURL else { throw SaveError.noFile }
        try write(to: fileURL)
    }

    enum SaveError: LocalizedError {
        case noFile
        var errorDescription: String? { "The document has no file yet: use Save As." }
    }

    /// A file of the app's own Documents folder for a new document ("new 1.txt"), not yet existing.
    func suggestedNewFileURL(in folder: URL = AppEnvironment.documentsDirectory) -> URL {
        let ext = LanguageCatalog.shared.languages[language.name]?.extensions.first ?? "txt"
        return Self.unusedURL(for: "\(displayName).\(ext)", in: folder)
    }

    /// `name` in `folder`, or "name (2)", "name (3)"… when there already is such a file.
    static func unusedURL(for name: String, in folder: URL) -> URL {
        let stem = (name as NSString).deletingPathExtension, ext = (name as NSString).pathExtension
        var url = folder.appendingPathComponent(name)
        var n = 2
        while FileManager.default.fileExists(atPath: url.path) {
            url = folder.appendingPathComponent("\(stem) (\(n))" + (ext.isEmpty ? "" : ".\(ext)"))
            n += 1
        }
        return url
    }

    /// Writes the text to a temporary file named like the document, for the share sheet or the
    /// document picker's "export" (Save As to another place).
    func exportCopy() throws -> URL {
        let folder = FileManager.default.temporaryDirectory.appendingPathComponent("export-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        let name = fileURL.map { isTable ? TextFile.tableName(for: $0) : $0.lastPathComponent } ?? suggestedNewFileURL(in: folder).lastPathComponent
        let url = folder.appendingPathComponent(name)
        try TextFile.encode(view.utf8Bytes(), as: format.encoding).write(to: url)
        return url
    }

    /// Deletes what `exportCopy` made, the folder with it. The picker has moved the file by then, or
    /// the user cancelled.
    static func removeExport(_ url: URL) {
        let folder = url.deletingLastPathComponent()
        guard folder.lastPathComponent.hasPrefix("export-") else { return }
        try? FileManager.default.removeItem(at: folder)
    }

    /// Deletes the private copies an earlier run left behind (iOS closed the app meanwhile).
    static func removeOldExports(in folder: URL = FileManager.default.temporaryDirectory) {
        for name in (try? FileManager.default.contentsOfDirectory(atPath: folder.path)) ?? [] where name.hasPrefix("export-") {
            try? FileManager.default.removeItem(at: folder.appendingPathComponent(name))
        }
    }

    private func beginScope(_ url: URL) -> Bool { url.startAccessingSecurityScopedResource() }

    private func releaseScope() {
        scopedURL?.stopAccessingSecurityScopedResource()
        scopedURL = nil
    }

    private static func coordinatedLoad(_ url: URL) throws -> (data: Data, loaded: TextFile.Loaded) {
        var coordinationError: NSError?
        var result: Result<(data: Data, loaded: TextFile.Loaded), Error> = .failure(CocoaError(.fileReadUnknown))
        NSFileCoordinator().coordinate(readingItemAt: url, options: [], error: &coordinationError) { readURL in
            result = Result { try TextFile.load(readURL) }
        }
        if let coordinationError { throw coordinationError }
        return try result.get()
    }

    static func coordinatedWrite(_ data: Data, to url: URL) throws {
        var coordinationError: NSError?
        var result: Result<Void, Error> = .failure(CocoaError(.fileWriteUnknown))
        NSFileCoordinator().coordinate(writingItemAt: url, options: .forReplacing, error: &coordinationError) { writeURL in
            result = Result { try FileWriter.write(data, to: writeURL) }
        }
        if let coordinationError { throw coordinationError }
        try result.get()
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
    /// what Return inserts from now on. The caret keeps its line and column.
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

    func changed() { onChange?() }

    func applyReadOnly() { view.send(SCI_SETREADONLY, isReadOnly ? 1 : 0) }
}
