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

    /// Called after anything the title or the status bar shows has changed.
    var onChange: (() -> Void)?

    /// The URL whose security scope this document holds open.
    private var scopedURL: URL?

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

    var isModified: Bool { view.send(SCI_GETMODIFY) != 0 || format.isEncodingChanged }
    /// An empty, untouched "new N": opening a file replaces it, as upstream.
    var isPristineUntitled: Bool { fileURL == nil && !isModified && view.send(SCI_GETLENGTH) == 0 }
    var displayName: String { TabTitle.displayName(url: fileURL, untitledNumber: untitledNumber) }
    var tabLabel: String { TabTitle.tabLabel(displayName: displayName, isModified: isModified, isReadOnly: isReadOnlyByUser) }
    var lineEnding: LineEnding { LineEnding(rawValue: view.send(SCI_GETEOLMODE)) ?? .lf }
    var text: String { String(decoding: view.utf8Bytes(), as: UTF8.self) }
    var caretPosition: Int { view.send(SCI_GETCURRENTPOS) }
    var firstVisibleLine: Int { view.send(SCI_GETFIRSTVISIBLELINE) }

    // MARK: - Files

    /// Reads `url` into the editor: its encoding detected, its line endings kept.
    func load(_ url: URL) throws {
        let scoped = beginScope(url)
        let data: Data
        do {
            data = try Self.coordinatedRead(url)
        } catch {
            if scoped { url.stopAccessingSecurityScopedResource() }
            throw error
        }
        releaseScope()
        if scoped { scopedURL = url }
        let loaded = TextFile.decode(data)
        let wasReadOnly = view.send(SCI_GETREADONLY) != 0
        view.send(SCI_SETREADONLY, 0)
        view.setUTF8Bytes(loaded.utf8)
        if let eol = loaded.lineEnding { view.send(SCI_SETEOLMODE, eol.rawValue) }
        view.send(SCI_EMPTYUNDOBUFFER)
        view.send(SCI_SETSAVEPOINT)
        view.send(SCI_SETEMPTYSELECTION, 0)
        view.send(SCI_SETFIRSTVISIBLELINE, 0)
        fileURL = url
        format = FileFormat(encoding: loaded.encoding)
        applyLanguage(LanguageCatalog.shared.language(for: url, content: data))
        RecentFilesStore.shared.record(url)
        if wasReadOnly { applyReadOnly() }
        changed()
    }

    /// Writes the document in its encoding (byte-exact: TextFile.encode).
    func write(to url: URL) throws {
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
        if url != fileURL {
            releaseScope()
            if scoped { scopedURL = url }
            fileURL = url
            applyLanguage(LanguageCatalog.shared.language(for: url, content: view.utf8Bytes()))
            RecentFilesStore.shared.record(url)
        }
        changed()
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
        let ext = LanguageCatalog.shared.languages[language.name]?.extensions.first.map { ".\($0)" } ?? ".txt"
        var url = folder.appendingPathComponent(displayName + ext)
        var n = 2
        while FileManager.default.fileExists(atPath: url.path) {
            url = folder.appendingPathComponent("\(displayName) (\(n))\(ext)")
            n += 1
        }
        return url
    }

    /// Writes the text to a temporary file named like the document, for the share sheet or the
    /// document picker's "export" (Save As to another place).
    func exportCopy() throws -> URL {
        let folder = FileManager.default.temporaryDirectory.appendingPathComponent("export-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        let name = fileURL?.lastPathComponent ?? suggestedNewFileURL(in: folder).lastPathComponent
        let url = folder.appendingPathComponent(name)
        try TextFile.encode(view.utf8Bytes(), as: format.encoding).write(to: url)
        return url
    }

    private func beginScope(_ url: URL) -> Bool { url.startAccessingSecurityScopedResource() }

    private func releaseScope() {
        scopedURL?.stopAccessingSecurityScopedResource()
        scopedURL = nil
    }

    static func coordinatedRead(_ url: URL) throws -> Data {
        var coordinationError: NSError?
        var result: Result<Data, Error> = .failure(CocoaError(.fileReadUnknown))
        NSFileCoordinator().coordinate(readingItemAt: url, options: [], error: &coordinationError) { readURL in
            result = Result { try TextFile.read(readURL) }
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
    /// what Return inserts from now on. The caret keeps its line and column.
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

    func changed() { onChange?() }

    func applyReadOnly() { view.send(SCI_SETREADONLY, isReadOnlyByUser ? 1 : 0) }
}
