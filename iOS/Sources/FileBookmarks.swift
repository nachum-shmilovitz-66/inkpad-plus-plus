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
        if url.hasDirectoryPath { rememberedNow.insert(path) }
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
    /// or updated, so a stored path into one of the app's old containers is moved to the same place in
    /// the current one. Another app's folder looks the same but must stay what it is (#17): moving it
    /// would open the app's own file of that name instead.
    static func rebased(_ path: String, home: String = NSHomeDirectory(), own: Set<String> = ownContainers) -> String {
        guard let container = container(of: path), own.contains(container.id), Self.container(of: home) != nil else { return path }
        return FileManager.default.fileExists(atPath: path) ? path : home + container.rest
    }

    /// The container a path is in: its UUID, and the path inside it ("" or "/…").
    private static func container(of path: String) -> (id: String, rest: String)? {
        guard let range = path.range(of: "/Data/Application/") else { return nil }
        let rest = path[range.upperBound...]
        let id = String(rest.prefix { $0 != "/" })
        guard UUID(uuidString: id) != nil else { return nil }
        return (id, String(rest.dropFirst(id.count)))
    }

    /// The containers this installation has had. Read once at every launch, which adds the current one;
    /// the preferences move along from container to container.
    static let ownContainers: Set<String> = recordContainer(home: NSHomeDirectory(), in: AppEnvironment.defaults)

    static func recordContainer(home: String, in defaults: UserDefaults) -> Set<String> {
        let key = "OwnContainers"
        var known = defaults.stringArray(forKey: key) ?? []
        if let current = container(of: home)?.id, !known.contains(current) {
            known.append(current)
            defaults.set(known, forKey: key)
        }
        return Set(known)
    }

    /// The folders the user gave the app: Folder as Workspace's and Find in Files'. Their bookmarks
    /// are needed as long as these name them.
    static func chosenFolders(in defaults: UserDefaults = AppEnvironment.defaults) -> [String] {
        [WorkspaceModel.rootsKey, FindReplaceCore.directoryHistoryKey].flatMap { defaults.stringArray(forKey: $0) ?? [] }
    }

    func forget(_ path: String) {
        entries.removeAll { $0.path == path }
        flush()
    }

    /// Folders chosen in this run: Find in Files may show one that nothing stored names yet.
    private var rememberedNow: Set<String> = []

    /// Drops the bookmarks of paths nothing names any more; a folder chosen in this run stays.
    func prune(keeping paths: Set<String>) {
        let before = entries.count
        entries.removeAll { !paths.contains($0.path) && !rememberedNow.contains($0.path) }
        if entries.count != before { flush() }
    }

    private func flush() {
        let list = entries.map { ["path": $0.path, "bookmark": $0.bookmark] as [String: Any] }
        guard let data = try? PropertyListSerialization.data(fromPropertyList: list, format: .binary, options: 0) else { return }
        try? FileManager.default.createDirectory(at: store.deletingLastPathComponent(), withIntermediateDirectories: true)
        try? data.write(to: store, options: [.atomic, .completeFileProtectionUntilFirstUserAuthentication])
    }
}
