import Foundation

/// The app's own log file, which Send Feedback can attach: `~/Library/Logs/Inkpad++/inkpad-app.log`
/// (a temp folder under test). One line per entry, `yyyy-MM-dd HH:mm:ss xxx  <message>`. A file
/// that would pass 10 MB is renamed with a time stamp and a new one starts; all the logs together
/// keep under 100 MB (`LogFolder`). It records what helps a bug report — start, update checks,
/// Send Feedback — and never a file's name, path or text, a password or any other secret.
/// Writing must never stop the app: every IO error is swallowed.
final class AppLog {
    static let shared = AppLog(directory: AppLog.defaultDirectory)

    static let fileName = "inkpad-app.log"
    static let maxFileBytes: Int64 = 10 * 1024 * 1024

    static var defaultDirectory: URL {
        if AppEnvironment.isRunningTests { return AppEnvironment.supportDirectory.appendingPathComponent("Logs") }
        #if os(Linux)
        // $XDG_STATE_HOME/Inkpad++/logs, normally ~/.local/state/Inkpad++/logs (MAC-97).
        let env = ProcessInfo.processInfo.environment
        let state = env["XDG_STATE_HOME"].flatMap { $0.hasPrefix("/") ? URL(fileURLWithPath: $0) : nil }
            ?? FileManager.default.homeDirectoryForCurrentUser.appendingPathComponent(".local/state")
        return state.appendingPathComponent(AppName.fallback).appendingPathComponent("logs")
        #endif
        let library = FileManager.default.urls(for: .libraryDirectory, in: .userDomainMask).first
            ?? URL(fileURLWithPath: NSHomeDirectory()).appendingPathComponent("Library")
        return library.appendingPathComponent("Logs").appendingPathComponent(AppName.fallback)
    }

    let directory: URL
    let maxFileBytes: Int64
    let retentionBytes: Int64
    private let lock = NSLock()
    private var pruned = false

    init(directory: URL, maxFileBytes: Int64 = AppLog.maxFileBytes, retentionBytes: Int64 = LogFolder.retentionBytes) {
        self.directory = directory
        self.maxFileBytes = maxFileBytes
        self.retentionBytes = retentionBytes
    }

    var file: URL { directory.appendingPathComponent(Self.fileName) }

    static func line(_ message: String, at date: Date) -> String {
        let f = DateFormatter()
        f.locale = Locale(identifier: "en_US_POSIX")
        f.dateFormat = "yyyy-MM-dd HH:mm:ss xxx"
        let flat = message.components(separatedBy: .newlines).filter { !$0.isEmpty }.joined(separator: " ")
        return "\(f.string(from: date))  \(flat)\n"
    }

    /// Appends one entry.
    func write(_ message: String, now: Date = Date()) {
        lock.lock()
        defer { lock.unlock() }
        let fm = FileManager.default
        let data = Data(Self.line(message, at: now).utf8)
        try? fm.createDirectory(at: directory, withIntermediateDirectories: true)
        if let size = (try? fm.attributesOfItem(atPath: file.path))?[.size] as? Int64,
           size + Int64(data.count) > maxFileBytes {
            let f = DateFormatter()
            f.locale = Locale(identifier: "en_US_POSIX")
            f.dateFormat = "yyyyMMdd-HHmmss-SSS"
            let rolled = directory.appendingPathComponent("inkpad-app-\(f.string(from: now)).log")
            try? fm.moveItem(at: file, to: rolled)
            pruned = false
        }
        if let handle = try? FileHandle(forWritingTo: file) {
            defer { try? handle.close() }
            _ = try? handle.seekToEnd()
            try? handle.write(contentsOf: data)
        } else {
            try? data.write(to: file)
        }
        if !pruned {  // at the first entry and after each new file: the folder stays under the limit
            LogFolder.prune(directory, limit: retentionBytes, keep: file)
            pruned = true
        }
    }

    /// Logs to the app's log file.
    static func write(_ message: String) { shared.write(message) }
}

/// The log folder's retention: all the logs together stay under 100 MB; the oldest go first.
enum LogFolder {
    static let retentionBytes: Int64 = 100 * 1024 * 1024

    /// The folder's *.log files, oldest first, with their sizes.
    static func logs(in directory: URL) -> [(url: URL, size: Int64, modified: Date)] {
        let keys: [URLResourceKey] = [.fileSizeKey, .contentModificationDateKey, .isRegularFileKey]
        return ((try? FileManager.default.contentsOfDirectory(at: directory, includingPropertiesForKeys: keys)) ?? [])
            .filter { $0.pathExtension.lowercased() == "log" }
            .compactMap { url -> (URL, Int64, Date)? in
                let v = try? url.resourceValues(forKeys: Set(keys))
                guard v?.isRegularFile == true else { return nil }
                return (url, Int64(v?.fileSize ?? 0), v?.contentModificationDate ?? .distantPast)
            }
            .sorted { ($0.2, $0.0.lastPathComponent) < ($1.2, $1.0.lastPathComponent) }
            .map { (url: $0.0, size: $0.1, modified: $0.2) }
    }

    /// Deletes the oldest logs until the folder's logs total at most `limit` bytes; `keep` (the
    /// log being written) stays, and so does a file that can't be deleted.
    static func prune(_ directory: URL, limit: Int64 = retentionBytes, keep: URL? = nil) {
        let all = logs(in: directory)
        var total = all.reduce(Int64(0)) { $0 + $1.size }
        for log in all where total > limit && log.url.standardizedFileURL != keep?.standardizedFileURL {
            if (try? FileManager.default.removeItem(at: log.url)) != nil { total -= log.size }
        }
    }
}
