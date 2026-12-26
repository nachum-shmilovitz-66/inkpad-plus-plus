import Foundation

/// A document with changes that are not in its file, as kept between launches (#17). iOS closes apps
/// in the background without asking them, so the text the user has not saved is written next to the
/// session, and comes back as an unsaved tab.
struct UnsavedDocument: Codable, Equatable {
    /// Names the text's file; new in every run.
    var id: String
    /// The document's file; nil for a "new N".
    var path: String?
    var untitledNumber: Int
    var encoding: String
    var lineEnding: Int
    var language: String
    var caretPosition: Int
    var firstVisibleLine: Int
    /// The view (0 or 1) and the place among its tabs.
    var view: Int
    var position: Int
    /// The active tab of its view, and whether that view had the focus.
    var isActive: Bool
    var hasFocus: Bool
    /// The file as last read or written, so a change made elsewhere meanwhile is still noticed.
    var disk: FileSnapshot?
}

extension TextEncoding {
    /// The encoding with this `statusName`, the form the unsaved documents' list keeps.
    static func named(_ name: String) -> TextEncoding? {
        menuOrder.first { $0.statusName == name } ?? codePageTable.first { $0.name == name }.map { .codePage($0.codePage) }
    }
}

/// The folder with the unsaved texts: `index.json` and one UTF-8 file per document. A text is on
/// disk before the index names it, and an old one goes only after the index has stopped naming it,
/// so being closed half-way leaves the previous state whole.
final class UnsavedStore {
    let folder: URL
    private var indexURL: URL { folder.appendingPathComponent("index.json") }
    private static let options: Data.WritingOptions = [.atomic, .completeFileProtectionUntilFirstUserAuthentication]

    init(folder: URL) { self.folder = folder }

    private func textURL(_ id: String) -> URL { folder.appendingPathComponent(id + ".txt") }

    func load() -> [(document: UnsavedDocument, text: Data)] {
        guard let data = try? Data(contentsOf: indexURL),
              let list = try? JSONDecoder().decode([UnsavedDocument].self, from: data) else { return [] }
        return list.compactMap { document in
            guard UUID(uuidString: document.id) != nil, let text = try? Data(contentsOf: textURL(document.id)) else { return nil }
            return (document, text)
        }
    }

    /// Keeps exactly `documents`. `text` gives a document's text, or nil when the one on disk still
    /// is its text. False when something could not be written: what was kept before stays.
    @discardableResult
    func save(_ documents: [UnsavedDocument], text: (String) -> Data?) -> Bool {
        let files = FileManager.default
        if documents.isEmpty && !files.fileExists(atPath: folder.path) { return true }
        do {
            try files.createDirectory(at: folder, withIntermediateDirectories: true, attributes: [.posixPermissions: 0o700])
            for document in documents {
                if let data = text(document.id) { try data.write(to: textURL(document.id), options: Self.options) }
            }
            try JSONEncoder().encode(documents).write(to: indexURL, options: Self.options)
        } catch {
            AppLog.write("Unsaved text could not be kept: \((error as NSError).domain) \((error as NSError).code)")
            return false
        }
        let kept = Set(documents.map { $0.id + ".txt" } + [indexURL.lastPathComponent])
        for name in (try? files.contentsOfDirectory(atPath: folder.path)) ?? [] where !kept.contains(name) {
            try? files.removeItem(at: folder.appendingPathComponent(name))
        }
        return true
    }

    func holdsText(_ id: String) -> Bool { FileManager.default.fileExists(atPath: textURL(id).path) }
}
