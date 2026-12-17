import Foundation

/// Reopening files across launches (MAC-101). The shared session and Recent Files keep plain paths,
/// as on the Mac and Linux, but iOS lets an app back into a file outside its own folder (another
/// app's folder in Files, iCloud Drive, a USB drive) only through a security-scoped bookmark made
/// while it had access. So every document the user opens leaves a bookmark here, keyed by its
/// path, and a path from the session or Recent Files is turned back into a URL through it.
final class FileBookmarks {
    static let shared = FileBookmarks(store: AppEnvironment.supportDirectory.appendingPathComponent("bookmarks.plist"))

    /// Kept small: only what the session and Recent Files (at most 30) can name.
    static let capacity = 100

    private let store: URL
    /// Path → bookmark, oldest first.
    private(set) var entries: [(path: String, bookmark: Data)] = []
    /// Makes and resolves bookmarks; the tests replace them (the Simulator's sandbox lets these run
    /// for real too, but a test should not depend on Files' state).
    var makeBookmark: (URL) throws -> Data = { try $0.bookmarkData(options: .minimalBookmark, includingResourceValuesForKeys: nil, relativeTo: nil) }
    var resolveBookmark: (Data) throws -> (url: URL, isStale: Bool) = { data in
        var stale = false
        let url = try URL(resolvingBookmarkData: data, options: [], relativeTo: nil, bookmarkDataIsStale: &stale)
        return (url, stale)
    }

    init(store: URL) {
        self.store = store
        if let data = try? Data(contentsOf: store),
           let dict = try? PropertyListSerialization.propertyList(from: data, format: nil) as? [[String: Any]] {
            entries = dict.compactMap { item in
                guard let path = item["path"] as? String, let bookmark = item["bookmark"] as? Data else { return nil }
                return (path, bookmark)
            }
        }
    }

    /// Records a bookmark for `url`; call it while the app has access to the file.
    func remember(_ url: URL) {
        guard url.isFileURL, let bookmark = try? makeBookmark(url) else { return }
        let path = url.standardizedFileURL.path
        entries.removeAll { $0.path == path }
        entries.append((path, bookmark))
        if entries.count > Self.capacity { entries.removeFirst(entries.count - Self.capacity) }
        flush()
    }

    /// The URL to open `path` with: the bookmark's when there is one (refreshed when stale), else
    /// the plain path, moved into the app's current container if it named an older one.
    func url(forPath path: String) -> URL {
        guard let index = entries.firstIndex(where: { $0.path == path }),
              let resolved = try? resolveBookmark(entries[index].bookmark) else {
            return URL(fileURLWithPath: Self.rebased(path))
        }
        if resolved.isStale {
            let scoped = resolved.url.startAccessingSecurityScopedResource()
            if let fresh = try? makeBookmark(resolved.url) { entries[index].bookmark = fresh; flush() }
            if scoped { resolved.url.stopAccessingSecurityScopedResource() }
        }
        return resolved.url
    }

    /// iOS gives the app a new container folder (…/Data/Application/<UUID>/) when it is reinstalled
    /// or updated, so a stored path into the old one is moved to the same place in the current one.
    static func rebased(_ path: String, home: String = NSHomeDirectory()) -> String {
        let marker = "/Data/Application/"
        guard let range = path.range(of: marker) else { return path }
        let rest = path[range.upperBound...]
        guard let slash = rest.firstIndex(of: "/"), rest.distance(from: rest.startIndex, to: slash) == 36,
              UUID(uuidString: String(rest[..<slash])) != nil, home.contains(marker) else { return path }
        let rebased = home + rest[slash...]
        return FileManager.default.fileExists(atPath: path) ? path : rebased
    }

    func forget(_ path: String) {
        entries.removeAll { $0.path == path }
        flush()
    }

    /// Drops the bookmarks of paths nothing names any more.
    func prune(keeping paths: Set<String>) {
        let before = entries.count
        entries.removeAll { !paths.contains($0.path) }
        if entries.count != before { flush() }
    }

    private func flush() {
        let list = entries.map { ["path": $0.path, "bookmark": $0.bookmark] as [String: Any] }
        guard let data = try? PropertyListSerialization.data(fromPropertyList: list, format: .binary, options: 0) else { return }
        try? FileManager.default.createDirectory(at: store.deletingLastPathComponent(), withIntermediateDirectories: true)
        try? data.write(to: store, options: [.atomic, .completeFileProtectionUntilFirstUserAuthentication])
    }
}
