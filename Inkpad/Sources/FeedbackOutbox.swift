import Foundation
#if canImport(Network)
import Network
#endif

/// The feedback service's answer to one try (MAC-117, Beacon's docs/cloud.md, "Sending later").
enum FeedbackAnswer: Equatable, Sendable {
    /// Our JSON with "ok": true.
    case sent
    /// Our JSON with "ok": false and no "retry": final (too large, unknown app); never tried again.
    case refused(String)
    /// Anything else (no connection, a timeout, an HTTP error, a redirect, a page that isn't our
    /// JSON, "retry": true): tried again later. `offline` when no server was reached.
    case later(offline: Bool)
}

/// Reports that couldn't be sent (MAC-117), kept in the app's private folder until they go out:
/// for each one `<id>.request` (the finished request, zip included) and `<id>.json` (what the list
/// shows and the retry state). The folder is 0700 and left out of backups, the files 0600, each
/// written to a temporary file and renamed. At most 5 reports, 14 days and 30 MB in all; one that
/// got too old isn't tried any more and is deleted once the feedback window has shown it.
final class FeedbackOutbox: @unchecked Sendable {
    struct Item: Codable, Equatable, Identifiable, Sendable {
        var id: String
        /// When the user pressed Send.
        var written: Date
        /// The message's first words, for the list.
        var preview: String
        /// The request's size, counted against the 30 MB.
        var bytes: Int
        /// Tries that reached a server (the user's own Send included).
        var tries = 0
        /// Index into `FeedbackOutbox.delays` for the next wait.
        var step = 0
        var nextTry: Date
        /// The last try found no connection (a network change may try again early).
        var lastOffline = false
        /// Why it is no longer tried (a final refusal, too many tries, too old): shown in the list.
        var problem: String?
        /// The report's zip in `zipFolder`, deleted together with the report.
        var zipName: String?

        var isWaiting: Bool { problem == nil }
    }

    static let maxItems = 5
    static let maxAge: TimeInterval = 14 * 24 * 3600
    static let maxBytes = 30 * 1024 * 1024
    static let maxServerTries = 10
    /// The waits after each failed try: 1, 5 and 30 minutes, 3 hours, then every 6 hours.
    static let delays: [TimeInterval] = [60, 300, 1800, 3 * 3600, 6 * 3600]

    /// No real index file comes near this.
    static let maxIndexBytes = 64 * 1024

    /// The app's own outbox, in its private folder.
    static let shared = FeedbackOutbox(folder: AppEnvironment.supportDirectory.appendingPathComponent("Feedback Outbox"),
                                       zipFolder: Feedback.folder)

    let folder: URL
    /// Where Send Feedback writes the reports' zips.
    let zipFolder: URL?
    var now: () -> Date = Date.init
    /// The ±20 % spread on each wait (tests pin it).
    var spread: () -> Double = { Double.random(in: 0.8...1.2) }
    private let lock = NSLock()

    init(folder: URL, zipFolder: URL? = nil) {
        self.folder = folder
        self.zipFolder = zipFolder
    }

    static func delay(step: Int) -> TimeInterval { delays[min(max(step, 0), delays.count - 1)] }

    // MARK: Reading

    /// Every kept report, oldest first; reports past 14 days are marked as too old.
    func items() -> [Item] {
        lock.lock()
        defer { lock.unlock() }
        return loadItems()
    }

    /// The reports still being tried.
    var waiting: [Item] { items().filter(\.isWaiting) }

    /// When the next waiting report is due, or nil when none waits (then nothing is scheduled).
    var nextTry: Date? { waiting.map(\.nextTry).min() }

    /// Whether a report of this size fits: at most 5 and 30 MB in all.
    func canKeep(bytes: Int) -> Bool {
        let all = items()
        return all.count < Self.maxItems && all.reduce(0) { $0 + $1.bytes } + bytes <= Self.maxBytes
    }

    /// The request to send for a kept report; nil when the file isn't a request made here (damaged,
    /// or replaced by something else), so that nothing else is ever sent. When it goes out later than it was written, its
    /// info block gets a "Written:" line (cloud.md rule 6).
    func requestForSending(_ id: String) -> Data? {
        lock.lock()
        defer { lock.unlock() }
        guard let item = loadItem(id), let data = Self.contents(of: requestURL(id), upTo: Self.maxBytes),
              var fields = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              fields["key"] as? String == FeedbackService.key, let body = fields["body"] as? String else { return nil }
        let line = "Written: " + Self.writtenText(item.written)
        if !body.contains("\n" + line) { fields["body"] = body + "\n" + line }
        return (try? JSONSerialization.data(withJSONObject: fields, options: [.sortedKeys])) ?? data
    }

    /// What "Send by email" needs: the subject, the email's text, and the zip.
    func emailParts(_ id: String) -> (subject: String, body: String, zipName: String, zip: Data)? {
        guard let data = requestForSending(id),
              let fields = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              let subject = fields["subject"] as? String, let body = fields["body"] as? String,
              let zipName = fields["zipName"] as? String, let base64 = fields["zipBase64"] as? String,
              let zip = Data(base64Encoded: base64) else { return nil }
        let name = FeedbackAttachments.fileName(zipName)
        return (subject, body, name.isEmpty ? "feedback.zip" : name, zip)
    }

    static func writtenText(_ date: Date) -> String {
        let format = DateFormatter()
        format.locale = Locale(identifier: "en_US_POSIX")
        format.timeZone = .current
        format.dateFormat = "yyyy-MM-dd HH:mm xxx"
        return format.string(from: date)
    }

    // MARK: Changing

    /// Keeps a report the user's own Send couldn't deliver (`answer` is that try's). Throws when
    /// it can't be written; the caller checks `canKeep` first.
    @discardableResult func keep(request: Data, id: String, message: String, zipName: String? = nil,
                                 after answer: FeedbackAnswer) throws -> Item {
        lock.lock()
        defer { lock.unlock() }
        try prepareFolder()
        let offline = answer == .later(offline: true)
        var item = Item(id: id, written: now(), preview: Self.preview(message), bytes: request.count,
                        tries: offline ? 0 : 1, nextTry: now(), lastOffline: offline, zipName: zipName)
        item.nextTry = now().addingTimeInterval(Self.delay(step: 0) * spread())
        try write(request, to: requestURL(id))
        try save(item)
        return item
    }

    /// Records the answer to a later try: a sent report is deleted, a refused one stops with the
    /// reason, any other waits for the next step (after 10 tries that reached a server it stops).
    /// A sent report's zip goes too, unless the user is just sending it by email.
    @discardableResult func record(_ answer: FeedbackAnswer, for id: String) -> Item? {
        lock.lock()
        defer { lock.unlock() }
        guard var item = loadItem(id) else { return nil }
        switch answer {
        case .sent:
            removeFiles(id, keepingShownZip: true)
            return nil
        case .refused(let reason):
            item.problem = reason
        case .later(let offline):
            item.lastOffline = offline
            if !offline { item.tries += 1 }
            if item.tries >= Self.maxServerTries {
                item.problem = FeedbackText.tooManyTries
            } else {
                item.step += 1
                item.nextTry = now().addingTimeInterval(Self.delay(step: item.step) * spread())
            }
        }
        try? save(item)
        return item
    }

    func remove(_ id: String) {
        lock.lock()
        defer { lock.unlock() }
        removeFiles(id)
    }

    /// Deletes the reports that got too old, once the feedback window has shown them.
    func forgetExpired() {
        lock.lock()
        defer { lock.unlock() }
        for item in loadItems() where item.problem == FeedbackText.expired { removeFiles(item.id) }
    }

    static func preview(_ message: String) -> String {
        let flat = message.split(whereSeparator: \.isNewline).joined(separator: " ").trimmingCharacters(in: .whitespaces)
        return flat.count > 60 ? String(flat.prefix(60)) + "…" : flat
    }

    // MARK: Files

    private func requestURL(_ id: String) -> URL { folder.appendingPathComponent("\(id).request") }
    private func itemURL(_ id: String) -> URL { folder.appendingPathComponent("\(id).json") }

    private static func isID(_ text: String) -> Bool {
        text.count == 32 && text.allSatisfy { ("0"..."9").contains($0) || ("a"..."f").contains($0) }
    }

    private func loadItems() -> [Item] {
        let names = (try? FileManager.default.contentsOfDirectory(atPath: folder.path)) ?? []
        return names.compactMap { name -> Item? in
            guard name.hasSuffix(".json") else { return nil }
            return loadItem(String(name.dropLast(5)))
        }.sorted { $0.written < $1.written }
    }

    /// A report's index file, its values brought back into range: a damaged one must not stop the app.
    private func loadItem(_ id: String) -> Item? {
        guard Self.isID(id), let data = Self.contents(of: itemURL(id), upTo: Self.maxIndexBytes),
              var item = try? Self.decoder.decode(Item.self, from: data), item.id == id else { return nil }
        item.bytes = min(max(item.bytes, 0), Self.maxBytes)
        item.tries = min(max(item.tries, 0), Self.maxServerTries)
        item.step = min(max(item.step, 0), Self.delays.count - 1)
        item.written = min(max(item.written, Date(timeIntervalSince1970: 0)), now())
        item.nextTry = min(item.nextTry, now().addingTimeInterval(Self.delay(step: .max) * 1.2))
        if item.problem == nil, now().timeIntervalSince(item.written) > Self.maxAge {
            item.problem = FeedbackText.expired
            try? save(item)
        }
        return item
    }

    /// A regular file's contents: no link (it could name any other file), no device or pipe, and
    /// nothing larger than `limit`.
    private static func contents(of url: URL, upTo limit: Int) -> Data? {
        let descriptor = open(url.path, O_RDONLY | O_NOFOLLOW | O_NONBLOCK | O_CLOEXEC)
        guard descriptor >= 0 else { return nil }
        var info = stat()
        guard fstat(descriptor, &info) == 0, (info.st_mode & S_IFMT) == S_IFREG, info.st_size <= limit else {
            close(descriptor)
            return nil
        }
        let handle = FileHandle(fileDescriptor: descriptor, closeOnDealloc: true)
        return (try? handle.read(upToCount: Int(info.st_size))) ?? nil
    }

    private func save(_ item: Item) throws {
        try write(Self.encoder.encode(item), to: itemURL(item.id))
    }

    private func prepareFolder() throws {
        let fm = FileManager.default
        try fm.createDirectory(at: folder, withIntermediateDirectories: true, attributes: [.posixPermissions: 0o700])
        try fm.setAttributes([.posixPermissions: 0o700], ofItemAtPath: folder.path)
        #if !os(Linux)
        var url = folder
        var values = URLResourceValues()
        values.isExcludedFromBackup = true
        try? url.setResourceValues(values)
        #endif
    }

    /// A temporary file made 0600 before anything is written, then renamed over the target.
    private func write(_ data: Data, to url: URL) throws {
        let temp = folder.appendingPathComponent(".\(url.lastPathComponent).\(UUID().uuidString).tmp")
        guard FileManager.default.createFile(atPath: temp.path, contents: nil, attributes: [.posixPermissions: 0o600]) else {
            throw CocoaError(.fileWriteUnknown)
        }
        do {
            let handle = try FileHandle(forWritingTo: temp)
            try handle.write(contentsOf: data)
            try handle.close()
            guard rename(temp.path, url.path) == 0 else { throw CocoaError(.fileWriteUnknown) }
        } catch {
            try? FileManager.default.removeItem(at: temp)
            throw error
        }
    }

    private func removeFiles(_ id: String, keepingShownZip: Bool = false) {
        guard Self.isID(id) else { return }
        if let zipFolder, let name = loadItem(id)?.zipName, Feedback.isZipName(name) {
            let zip = zipFolder.appendingPathComponent(name)
            if !(keepingShownZip && Feedback.shownZips.contains(zip)) { try? FileManager.default.removeItem(at: zip) }
        }
        try? FileManager.default.removeItem(at: requestURL(id))
        try? FileManager.default.removeItem(at: itemURL(id))
    }

    private static let encoder: JSONEncoder = {
        let e = JSONEncoder()
        e.dateEncodingStrategy = .secondsSince1970
        e.outputFormatting = [.sortedKeys]
        return e
    }()
    private static let decoder: JSONDecoder = {
        let d = JSONDecoder()
        d.dateDecodingStrategy = .secondsSince1970
        return d
    }()
}

/// Sends kept reports by itself (MAC-117) without loading the device: no process or service of
/// its own and nothing after the app quits. While nothing waits, nothing runs (no timer, no network
/// watch). While something waits: a try at app start (and, on iOS, when the app opens), then at
/// each report's next step; when the system says the network is back, a try after a random 5 to
/// 60 seconds, only if the last try found no connection and at most once in 10 minutes. Never while
/// the system says it is offline. One report at a time, off the UI thread.
final class FeedbackRetrier: @unchecked Sendable {
    let outbox: FeedbackOutbox
    var upload: ((Data) async -> FeedbackAnswer)?
    /// Runs an action on the UI thread after a delay in seconds; returns what cancels it.
    var after: (TimeInterval, @escaping () -> Void) -> (() -> Void)
    /// Runs an action on the UI thread.
    var onMain: (@escaping () -> Void) -> Void
    /// Starts watching the network (the callback gets "online"); returns what stops it. nil: none.
    var watchNetwork: ((@escaping (Bool) -> Void) -> (() -> Void))?
    /// After each change to the list (tests, and the feedback window's list).
    var onChange: () -> Void = {}
    var random: (ClosedRange<Double>) -> Double = { Double.random(in: $0) }
    var now: () -> Date = Date.init

    private(set) var isOnline = true
    private(set) var isRunning = false
    private(set) var hasTimer = false
    private(set) var isWatching = false
    private var cancelTimer: (() -> Void)?
    /// The early try after the network came back; separate, so a reschedule keeps it.
    private var cancelNetworkTimer: (() -> Void)?
    private var lastStart: Date?
    private var stopWatching: (() -> Void)?
    private var lastNetworkTry: Date?
    /// Send Now clicked while a try was running: tried right after it.
    private var queued: [String] = []

    static let networkQuiet: TimeInterval = 600

    init(outbox: FeedbackOutbox, upload: ((Data) async -> FeedbackAnswer)?,
         after: @escaping (TimeInterval, @escaping () -> Void) -> (() -> Void),
         onMain: @escaping (@escaping () -> Void) -> Void,
         watchNetwork: ((@escaping (Bool) -> Void) -> (() -> Void))? = nil) {
        self.outbox = outbox
        self.upload = upload
        self.after = after
        self.onMain = onMain
        self.watchNetwork = watchNetwork
    }

    /// Starts closer together than this only reschedule, so an app brought to the front often
    /// (iOS) doesn't use up a report's ten tries.
    static let startQuiet: TimeInterval = 300

    /// At app start, and when an iOS app opens: every waiting report is tried.
    func start() {
        if let last = lastStart, now().timeIntervalSince(last) < Self.startQuiet { reschedule(); return }
        lastStart = now()
        let ids = outbox.waiting.map(\.id)
        if ids.isEmpty { reschedule() } else { run(ids) }
    }

    /// After the feedback window kept a report.
    func didKeep() {
        AppLog.write("Feedback kept for later (\(outbox.items().count) kept)")
        reschedule()
        onChange()
    }

    /// The list's Send Now: tries this report at once (also one that was stopped).
    func sendNow(_ id: String) { run([id], force: true) }

    func delete(_ id: String) {
        outbox.remove(id)
        reschedule()
        onChange()
    }

    /// The system's word on the network.
    func networkChanged(online: Bool) {
        isOnline = online
        guard online, outbox.waiting.contains(where: \.lastOffline) else { return }
        if let last = lastNetworkTry, now().timeIntervalSince(last) < Self.networkQuiet { return }
        lastNetworkTry = now()
        cancelNetworkTimer?()
        cancelNetworkTimer = after(random(5...60)) { [weak self] in
            guard let self else { return }
            self.cancelNetworkTimer = nil
            self.run(self.outbox.waiting.map(\.id))
        }
    }

    /// The timer: the reports whose step is due.
    private func due() {
        hasTimer = false
        let ids = outbox.waiting.filter { $0.nextTry <= now() }.map(\.id)
        if ids.isEmpty { reschedule() } else { run(ids) }
    }

    private func run(_ ids: [String], force: Bool = false) {
        if isRunning {
            if force { queued.append(contentsOf: ids) }
            return
        }
        guard let upload, isOnline || force else { reschedule(); return }
        isRunning = true
        let outbox = self.outbox
        Task.detached { [weak self] in
            var sent = 0, failed = 0
            for id in ids {
                guard let request = outbox.requestForSending(id) else {
                    // Damaged: it stops here and says so (left waiting, it would be due again at once).
                    outbox.record(.refused(FeedbackText.unreadable), for: id)
                    failed += 1
                    continue
                }
                let answer = await upload(request)
                outbox.record(answer, for: id)
                if answer == .sent { sent += 1 } else { failed += 1 }
                if answer == .later(offline: true) { break }  // no connection: the rest wait too
            }
            AppLog.write("Feedback tried later: \(sent) sent, \(failed) not (\(outbox.items().count) kept)")
            self?.onMain { [weak self] in
                guard let self else { return }
                self.isRunning = false
                let next = self.queued
                self.queued = []
                if !next.isEmpty { self.run(next, force: true) }
                self.reschedule()
                self.onChange()
            }
        }
    }

    /// One timer for the next due report and the network watch while something waits; nothing otherwise.
    func reschedule() {
        cancelTimer?()
        cancelTimer = nil
        hasTimer = false
        guard let next = outbox.nextTry else {
            cancelNetworkTimer?()
            cancelNetworkTimer = nil
            stopWatching?()
            stopWatching = nil
            isWatching = false
            return
        }
        if stopWatching == nil, let watch = watchNetwork {
            stopWatching = watch { [weak self] online in self?.networkChanged(online: online) }
            isWatching = true
        }
        hasTimer = true
        cancelTimer = after(max(1, next.timeIntervalSince(now()))) { [weak self] in self?.due() }
    }
}

#if canImport(Network)
extension FeedbackRetrier {
    /// The system's network watch (NWPathMonitor), on the main queue.
    static func pathMonitor(_ changed: @escaping (Bool) -> Void) -> (() -> Void) {
        let monitor = NWPathMonitor()
        monitor.pathUpdateHandler = { path in changed(path.status == .satisfied) }
        monitor.start(queue: .main)
        return { monitor.cancel() }
    }

    /// A one-shot timer on the main queue.
    static func mainTimer(_ seconds: TimeInterval, _ action: @escaping () -> Void) -> (() -> Void) {
        let work = DispatchWorkItem(block: action)
        DispatchQueue.main.asyncAfter(deadline: .now() + seconds, execute: work)
        return { work.cancel() }
    }

    /// The app's retrier, sending through the feedback service.
    static let shared = FeedbackRetrier(outbox: .shared, upload: FeedbackService.uploader(),
                                        after: mainTimer, onMain: { DispatchQueue.main.async(execute: $0) },
                                        watchNetwork: pathMonitor)
}
#endif
