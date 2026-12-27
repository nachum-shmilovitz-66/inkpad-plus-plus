#if canImport(AppKit)
import AppKit
#endif
import Foundation

/// Send Feedback (MAC-84), as RDPilot does it: the user's message, the app and system info, the
/// newest app logs, a screenshot of the main window and the files the user pasted or dropped go
/// into one zip, which is posted to the user's shared feedback service (`FeedbackService`). The
/// service keeps it in the developer's private store, so the user only presses Send. When that
/// can't be done, Gmail's new-message page opens in Chrome, addressed and filled in, and the zip is
/// shown in Finder to drag into the email (a web page can't take attachments from another program).
enum Feedback {
    static let address = "shmilovitz.feedback@gmail.com"
    /// The name the feedback service files the report under. It is
    /// always Inkpad++, whatever name this build shows (MAC-66).
    static let appName = AppName.fallback
    /// The newest logs go along, up to this much before compression (Gmail takes up to 25 MB).
    static let maxLogBytes: Int64 = 50 * 1024 * 1024
    /// Gmail's new-message link keeps the message short; the whole message is in the zip.
    static let maxBodyInLink = 1500

    #if os(Linux)
    static let platform = "Linux"
    #elseif os(iOS)
    static let platform = "iOS"
    #else
    static let platform = "macOS"
    #endif

    static func subject(version: String) -> String { "\(appName) feedback (\(version), \(platform))" }

    /// The machine's name for the info block's Machine line (#1): the Mac's name, else the host
    /// name. iOS callers pass UIDevice.current.name, which only the main actor may read.
    static var defaultMachine: String {
        #if canImport(AppKit)
        return Host.current().localizedName ?? ProcessInfo.processInfo.hostName
        #else
        return ProcessInfo.processInfo.hostName
        #endif
    }

    /// One line of at most `max` characters: control characters become spaces, then trimmed.
    static func oneLine(_ text: String?, max: Int = 100) -> String {
        let line = String((text ?? "").map { $0.unicodeScalars.contains(where: { CharacterSet.controlCharacters.contains($0) }) ? " " : $0 })
            .trimmingCharacters(in: .whitespaces)
        return line.count <= max ? line : String(line.prefix(max)).trimmingCharacters(in: .whitespaces)
    }

    /// What is kept and sent of the contact typed in Send Feedback (#1): nil once the field is empty.
    static func rememberedContact(_ typed: String) -> String? {
        let contact = oneLine(typed)
        return contact.isEmpty ? nil : contact
    }

    /// The defaults key the contact is remembered under, filled in next time (#1).
    static let contactKey = "FeedbackContact"

    /// The contact sent last time, or "".
    static func savedContact(in defaults: UserDefaults) -> String { defaults.string(forKey: contactKey) ?? "" }

    /// Remembers the contact typed for a send; an empty field forgets it.
    static func saveContact(_ typed: String, in defaults: UserDefaults) {
        if let contact = rememberedContact(typed) {
            defaults.set(contact, forKey: contactKey)
        } else {
            defaults.removeObject(forKey: contactKey)
        }
    }

    /// The app and system, plus one line of app state; never a file name or other personal data.
    static func info(version: String, openTabs: Int,
                     system: String = ProcessInfo.processInfo.operatingSystemVersionString,
                     machine: String? = defaultMachine) -> String {
        var arch = "x86_64"
        #if arch(arm64)
        arch = "arm64"
        #endif
        #if os(Linux)
        let kind = "Linux, GTK app"
        #elseif os(iOS)
        let kind = "iOS, iPhone and iPad app"
        #else
        let kind = "macOS, Mac app"
        #endif
        // Who sent it (#1): the machine's name, so the developer can tell reports apart. The app log's
        // startup line passes nil: the log never names the machine.
        var lines = ["Application: \(appName) \(version) (\(kind))", "\(platform) \(system) (\(arch))", "Open tabs: \(openTabs)"]
        if let machine { lines.append("Machine: \(oneLine(machine))") }
        return lines.joined(separator: "\n")
    }

    /// The email's text: the user's message, a line naming the zip, and the app info.
    static func body(message: String, info: String, zipName: String) -> String {
        var text = message.trimmingCharacters(in: .whitespacesAndNewlines)
        if text.count > maxBodyInLink { text = String(text.prefix(maxBodyInLink)) + "… " + FeedbackText.bodyMore }
        return [text, FeedbackText.attached(zipName), "—\n" + info].filter { !$0.isEmpty }.joined(separator: "\n\n")
    }

    /// Gmail's new-message page, addressed and filled in. Values are escaped as RFC 3986: only
    /// A–Z a–z 0–9 - . _ ~ stay (`.urlQueryAllowed` would leave & and = as they are).
    static func gmailLink(to: String, subject: String, body: String) -> URL {
        var allowed = CharacterSet.alphanumerics.intersection(CharacterSet(charactersIn: Unicode.Scalar(0)..<Unicode.Scalar(128)))
        allowed.insert(charactersIn: "-._~")
        func esc(_ s: String) -> String { s.addingPercentEncoding(withAllowedCharacters: allowed) ?? s }
        return URL(string: "https://mail.google.com/mail/?view=cm&fs=1&to=\(esc(to))&su=\(esc(subject))&body=\(esc(body))")!
    }

    // MARK: The zips' folder

    /// Zips left behind (a report handed to email, a crash) are deleted at app start after this long.
    static let maxZipAge: TimeInterval = 14 * 24 * 3600

    /// Whether this is the name of a zip made here, and nothing else.
    static func isZipName(_ name: String) -> Bool {
        name.hasPrefix("\(appName)-feedback-") && name.hasSuffix(".zip") && FeedbackAttachments.fileName(name) == name
    }

    /// The folder, private to the user also when it was already there.
    static func prepareFolder(_ folder: URL) throws {
        let fm = FileManager.default
        try fm.createDirectory(at: folder, withIntermediateDirectories: true, attributes: [.posixPermissions: 0o700])
        try fm.setAttributes([.posixPermissions: 0o700], ofItemAtPath: folder.path)
    }

    /// Deletes the zips older than `maxZipAge`, except one the user is sending by email.
    static func pruneZips(in folder: URL = folder, now: Date = Date()) {
        let fm = FileManager.default
        for name in (try? fm.contentsOfDirectory(atPath: folder.path)) ?? [] where isZipName(name) {
            let zip = folder.appendingPathComponent(name)
            guard !shownZips.contains(zip), let attributes = try? fm.attributesOfItem(atPath: zip.path),
                  let written = attributes[.modificationDate] as? Date, now.timeIntervalSince(written) > maxZipAge else { continue }
            try? fm.removeItem(at: zip)
        }
    }

    /// The zips shown to the user to drag into an email since the app started: a report that goes
    /// out by itself meanwhile leaves its zip there, for `pruneZips` to delete later.
    static let shownZips = ShownZips()

    final class ShownZips: @unchecked Sendable {
        private let lock = NSLock()
        private var paths: Set<String> = []
        func insert(_ zip: URL) {
            lock.lock()
            defer { lock.unlock() }
            paths.insert(zip.path)
        }
        func contains(_ zip: URL) -> Bool {
            lock.lock()
            defer { lock.unlock() }
            return paths.contains(zip.path)
        }
    }

    /// The zip: message.txt, info.txt, the newest logs (when given a folder), screenshot.png (when
    /// given) and attachments/<name>. Two in the same second get -2, -3, ….
    static func writeZip(folder: URL, now: Date, message: String, info: String, logDirectory: URL?, screenshot: Data?,
                         attachments: [FeedbackAttachment] = []) throws -> URL {
        let fm = FileManager.default
        try prepareFolder(folder)
        let f = DateFormatter()
        f.locale = Locale(identifier: "en_US_POSIX")
        f.dateFormat = "yyyyMMdd-HHmmss"
        let stamp = f.string(from: now)
        var zip = folder.appendingPathComponent("\(appName)-feedback-\(stamp).zip")
        var n = 2
        while fm.fileExists(atPath: zip.path) {
            zip = folder.appendingPathComponent("\(appName)-feedback-\(stamp)-\(n).zip")
            n += 1
        }
        let stage = fm.temporaryDirectory.appendingPathComponent("inkpad-feedback-\(UUID().uuidString)")
        // Private to the user: on Linux the temporary folder is shared by every account.
        try fm.createDirectory(at: stage, withIntermediateDirectories: true, attributes: [.posixPermissions: 0o700])
        defer { try? fm.removeItem(at: stage) }
        try Data(message.utf8).write(to: stage.appendingPathComponent("message.txt"))
        try Data(info.utf8).write(to: stage.appendingPathComponent("info.txt"))
        if let logDirectory {
            let logs = newestLogs(in: logDirectory, upTo: maxLogBytes)
            if !logs.isEmpty {
                let dest = stage.appendingPathComponent("logs")
                try fm.createDirectory(at: dest, withIntermediateDirectories: true)
                for log in logs { try fm.copyItem(at: log, to: dest.appendingPathComponent(log.lastPathComponent)) }
            }
        }
        if let screenshot { try screenshot.write(to: stage.appendingPathComponent("screenshot.png")) }
        if !attachments.isEmpty {
            let dest = stage.appendingPathComponent("attachments")
            try fm.createDirectory(at: dest, withIntermediateDirectories: true)
            for a in attachments {
                // The name is already a bare file name (FeedbackAttachments); never let one leave the folder.
                let name = FeedbackAttachments.fileName(a.name)
                guard !name.isEmpty else { continue }
                try a.data.write(to: dest.appendingPathComponent(name))
            }
        }
        #if os(Linux) || os(iOS)
        // No ditto on Linux, and zip(1) is not always installed; iOS runs no tools: Inkpad writes the
        // archive itself.
        try ZipArchive.write(folder: stage, to: zip)
        #else
        let ditto = Process()
        ditto.executableURL = URL(fileURLWithPath: "/usr/bin/ditto")
        ditto.arguments = ["-c", "-k", "--norsrc", stage.path, zip.path]
        try ditto.run()
        ditto.waitUntilExit()
        guard ditto.terminationStatus == 0 else {
            try? fm.removeItem(at: zip)
            throw CocoaError(.fileWriteUnknown)
        }
        #endif
        return zip
    }

    /// The folder's logs, newest first, until the next would pass `limit` (the newest always goes).
    static func newestLogs(in directory: URL, upTo limit: Int64) -> [URL] {
        var taken: Int64 = 0
        var out: [URL] = []
        for log in LogFolder.logs(in: directory).reversed() {
            if !out.isEmpty && taken + log.size > limit { break }
            taken += log.size
            out.append(log.url)
        }
        return out
    }

    /// Opens a web page in Chrome (the default browser without it) and shows a file in Finder.
    struct Opener {
        var openInChrome: (URL) -> Void
        var reveal: (URL) -> Void
    }

    /// MAC-88: where a send is, for the sheet's status area.
    enum Progress: Equatable {
        /// Step 1 of 2: writing the zip.
        case packing
        /// Step 2 of 2: posting this many bytes (the request, zip included) to the service.
        case uploading(bytes: Int)
    }

    static let progressSteps = 2

    /// A size as the status line shows it: whole KB under 1 MB (at least 1 KB), one decimal in MB.
    static func sizeText(bytes: Int) -> String {
        let mb = 1024.0 * 1024.0
        if Double(bytes) < mb { return "\(max(1, Int((Double(bytes) / 1024).rounded()))) KB" }
        return String(format: "%.1f MB", locale: Locale(identifier: "en_US_POSIX"), Double(bytes) / mb)
    }

    /// What sending did: the zip (already deleted once it was sent), what to tell the user, and how it went.
    struct Outcome: Equatable {
        enum Kind: Equatable, Sendable {
            /// The service has it.
            case sent
            /// It couldn't be sent, so it was kept and goes by itself later (MAC-117).
            case kept
            /// The service turned it down, or it is bigger than the service takes: email is offered.
            case refused
            /// It couldn't be sent and couldn't be kept (the outbox is full): email is offered.
            case notKept
            /// No service is configured: Gmail opened with the message.
            case emailed
            /// The zip couldn't be written.
            case failed
        }
        var kind: Kind
        var zip: URL?
        var message: String
        /// The Gmail page for "Send by Email Instead" (MAC-117: no browser opens by itself).
        var email: URL?

        init(kind: Kind, zip: URL?, message: String, email: URL? = nil) {
            self.kind = kind
            self.zip = zip
            self.message = message
            self.email = email
        }

        /// A simple outcome (placeholders and tests).
        init(zip: URL?, message: String, sentDirectly: Bool) {
            self.init(kind: sentDirectly ? .sent : zip == nil ? .failed : .emailed, zip: zip, message: message)
        }

        var sentDirectly: Bool { kind == .sent }
        /// Whether the form offers "Send by Email Instead".
        var offersEmail: Bool { email != nil && [.kept, .refused, .notKept].contains(kind) }
    }

    /// Writes the zip and posts it to the feedback service. With no service (`upload` nil) Gmail
    /// opens with the message and the zip is shown. A report the service can't take now is kept in
    /// `outbox` to go later (MAC-117); a refused one, one bigger than the service takes
    /// (`maxZipBytes`) and one that can't be kept offer email instead (`openEmail`). Nothing opens
    /// by itself then, and nothing when the zip can't be written. The zip holds logs and screenshots,
    /// so it is deleted once the service has the report.
    @concurrent static func deliver(message: String, includeLogs: Bool, screenshot: Data?, attachments: [FeedbackAttachment] = [],
                        version: String, openTabs: Int, folder: URL, logDirectory: URL, now: Date = Date(),
                        opener: Opener, upload: ((Data) async -> FeedbackAnswer)?, outbox: FeedbackOutbox? = nil,
                        id: String = FeedbackService.newID(), contact: String = "",
                        machine: String = defaultMachine, impact: FeedbackImpact? = nil,
                        maxZipBytes: Int = FeedbackService.maxZipBytes,
                        progress: (Progress) -> Void = { _ in }) async -> Outcome {
        let info = info(version: version, openTabs: openTabs, machine: machine)
        progress(.packing)
        let zip: URL
        do {
            zip = try writeZip(folder: folder, now: now, message: message, info: info,
                               logDirectory: includeLogs ? logDirectory : nil, screenshot: screenshot, attachments: attachments)
        } catch {
            return Outcome(kind: .failed, zip: nil, message: FeedbackText.failed(error.localizedDescription))
        }
        let emailBody = body(message: message, info: info, zipName: zip.lastPathComponent)
        let email = gmailLink(to: address, subject: subject(version: version), body: emailBody)
        guard let upload else {
            opener.openInChrome(email)
            shownZips.insert(zip)
            opener.reveal(zip)
            return Outcome(kind: .emailed, zip: zip, message: FeedbackText.sentByEmail(zip.lastPathComponent))
        }
        guard let data = try? Data(contentsOf: zip) else {
            try? FileManager.default.removeItem(at: zip)
            return Outcome(kind: .failed, zip: nil, message: FeedbackText.failed("the zip can't be read"))
        }
        guard data.count <= maxZipBytes else {
            return Outcome(kind: .refused, zip: zip, message: FeedbackText.refused(FeedbackText.tooBigForService), email: email)
        }
        let request = FeedbackService.request(app: appName, subject: subject(version: version), body: emailBody,
                                              zipName: zip.lastPathComponent, zip: data, contact: contact,
                                              impact: impact, id: id)
        progress(.uploading(bytes: request.count))
        switch await upload(request) {
        case .sent:
            try? FileManager.default.removeItem(at: zip)
            return Outcome(kind: .sent, zip: zip, message: FeedbackText.sentDirect)
        case .refused(let reason):
            return Outcome(kind: .refused, zip: zip, message: FeedbackText.refused(reason), email: email)
        case .later(let offline):
            guard let outbox, outbox.canKeep(bytes: request.count) else {
                return Outcome(kind: .notKept, zip: zip, message: FeedbackText.notKept(full: outbox != nil), email: email)
            }
            guard (try? outbox.keep(request: request, id: id, message: message, zipName: zip.lastPathComponent,
                                          after: .later(offline: offline))) != nil else {
                return Outcome(kind: .notKept, zip: zip, message: FeedbackText.notKept(full: false), email: email)
            }
            return Outcome(kind: .kept, zip: zip, message: FeedbackText.savedForLater, email: email)
        }
    }

    /// "Send by Email Instead": Gmail with the message, and the zip shown to drag into it.
    static func openEmail(_ outcome: Outcome, opener: Opener) {
        guard let email = outcome.email else { return }
        opener.openInChrome(email)
        if let zip = outcome.zip {
            shownZips.insert(zip)
            opener.reveal(zip)
        }
    }

    /// "Send by Email" for a kept report: its zip is written again and Gmail opens. The report
    /// stays kept: opening an email isn't sending it, so the user deletes it once it was sent.
    @discardableResult static func emailKept(_ id: String, outbox: FeedbackOutbox, folder: URL, opener: Opener) -> Bool {
        guard let parts = outbox.emailParts(id) else { return false }
        let zip = folder.appendingPathComponent(parts.zipName)
        do {
            try prepareFolder(folder)
            try parts.zip.write(to: zip, options: .atomic)
        } catch { return false }
        opener.openInChrome(gmailLink(to: address, subject: parts.subject, body: parts.body))
        shownZips.insert(zip)
        opener.reveal(zip)
        return true
    }

    #if canImport(AppKit)
    /// Chrome when it's installed, else the default browser; Finder for the zip.
    static let systemOpener = Opener(
        openInChrome: { url in
            DispatchQueue.main.async {
                if let chrome = NSWorkspace.shared.urlForApplication(withBundleIdentifier: "com.google.Chrome") {
                    NSWorkspace.shared.open([url], withApplicationAt: chrome, configuration: NSWorkspace.OpenConfiguration())
                } else {
                    NSWorkspace.shared.open(url)
                }
            }
        },
        reveal: { zip in DispatchQueue.main.async { NSWorkspace.shared.activateFileViewerSelecting([zip]) } })
    #endif

    /// Where the zips are written: the Mac's per-user temporary folder; on Linux, where /tmp is
    /// shared, $XDG_CACHE_HOME/Inkpad++/feedback (MAC-97).
    static var folder: URL {
        #if os(Linux)
        let env = ProcessInfo.processInfo.environment
        let cache = env["XDG_CACHE_HOME"].flatMap { $0.hasPrefix("/") ? URL(fileURLWithPath: $0) : nil }
            ?? FileManager.default.homeDirectoryForCurrentUser.appendingPathComponent(".cache")
        return cache.appendingPathComponent(appName).appendingPathComponent("feedback")
        #else
        return FileManager.default.temporaryDirectory.appendingPathComponent("\(appName) Feedback")
        #endif
    }
}

/// The user's shared feedback service on Cloudflare (MAC-115; its code and limits are in the Beacon
/// repository, docs/cloud.md). It keeps what apps post to it, zip included, in the developer's
/// private store and deletes reports after 12 months, so end users need no account. It replaced the
/// Google Apps Script, which Gmail's daily limit blocked. When it can't take a report, Send falls
/// back to Gmail.
enum FeedbackService {
    /// Empty would make Send open Gmail.
    static let url = "https://app-feedback.yuval-portfolio.workers.dev/feedback"
    /// Not a secret (it ships in every app): it only turns away random posts to the public URL.
    static let key = "shmilovitz-feedback-v1"
    static let timeout: TimeInterval = 60
    /// The biggest zip the service takes; a bigger report goes the Gmail way.
    static let maxZipBytes = 12 * 1024 * 1024
    /// The service's answer is one short line of JSON; reading stops here.
    static let maxAnswerBytes = 64 * 1024

    /// Nothing kept on disk or shared with the app's other requests: no cookies, no cache.
    static var privateConfiguration: URLSessionConfiguration {
        let configuration = URLSessionConfiguration.ephemeral
        configuration.httpShouldSetCookies = false
        configuration.httpCookieAcceptPolicy = .never
        configuration.httpCookieStorage = nil
        configuration.urlCache = nil
        return configuration
    }

    /// "contact" (#1) only when one was typed: trimmed, one line, at most 100 characters. The Gmail
    /// fallback never carries it. "impact" (MAC-116) only when one was chosen. "id" (MAC-117): the
    /// report's own, the same on every try, so the service keeps it once.
    static func request(app: String, subject: String, body: String, zipName: String, zip: Data, contact: String? = nil,
                        impact: FeedbackImpact? = nil, id: String? = nil) -> Data {
        var fields = ["key": key, "app": app, "subject": subject, "body": body,
                      "zipName": zipName, "zipBase64": zip.base64EncodedString()]
        if let who = Feedback.rememberedContact(contact ?? "") { fields["contact"] = who }
        if let impact { fields["impact"] = impact.rawValue }
        if let id { fields["id"] = id }
        return (try? JSONSerialization.data(withJSONObject: fields, options: [.sortedKeys])) ?? Data()
    }

    /// A report's id (MAC-117): 32 random lowercase hex characters from the system's
    /// cryptographic generator, made once when the user presses Send. Never logged.
    static func newID() -> String {
        var generator = SystemRandomNumberGenerator()
        return (0..<16).map { _ in String(format: "%02x", UInt8.random(in: 0...255, using: &generator)) }.joined()
    }

    /// A JSON true or false; nil for anything else (a number, a string, nothing).
    static func jsonBool(_ value: Any?) -> Bool? {
        guard let number = value as? NSNumber else { return nil }
        #if canImport(Darwin)
        guard CFGetTypeID(number) == CFBooleanGetTypeID() else { return nil }
        #else
        // swift-corelibs-foundation keeps JSON true and false as NSNumber(value: Bool), whose type
        // code is "c"; a JSON number such as 1 is "q" or "d" and is no answer.
        guard String(cString: number.objCType) == "c" else { return nil }
        #endif
        return number.boolValue
    }

    /// What the service's JSON says: sent only for "ok": true; final only for "ok": false without
    /// "retry"; anything else (not our JSON, "retry": true) is tried again.
    static func answer(to data: Data) -> FeedbackAnswer {
        guard let object = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              let ok = jsonBool(object["ok"]) else { return .later(offline: false) }
        if ok { return .sent }
        if jsonBool(object["retry"]) == true { return .later(offline: false) }
        let reason = Feedback.oneLine(object["message"] as? String)
        return .refused(reason.isEmpty ? "refused" : reason)
    }

    /// The service's answer: { "ok": true, … } when it kept the report; anything else is a failure.
    static func isSent(_ data: Data) -> Bool { answer(to: data) == .sent }

    /// Errors that mean no server was reached.
    static func isOffline(_ error: Error) -> Bool {
        guard let code = (error as? URLError)?.code else { return false }
        return [.notConnectedToInternet, .networkConnectionLost, .cannotFindHost, .cannotConnectToHost,
                .dnsLookupFailed, .timedOut, .dataNotAllowed, .internationalRoamingOff].contains(code)
    }

    /// Posts a request and reads the answer. The service answers directly with HTTP 200: a
    /// redirect is never followed (it would carry the report to another address) and counts as a
    /// failure to try again. No Origin header is sent: the service refuses web pages.
    static func send(_ request: Data, to url: URL, configuration: URLSessionConfiguration = privateConfiguration) async -> FeedbackAnswer {
        var r = URLRequest(url: url, timeoutInterval: timeout)
        r.httpMethod = "POST"
        r.setValue("application/json", forHTTPHeaderField: "Content-Type")
        r.httpBody = request
        let data: Data, response: URLResponse
        do {
            (data, response) = try await LimitedRequest.data(for: r, configuration: configuration, limit: maxAnswerBytes,
                                                             redirect: { _ in nil })
        } catch {
            return .later(offline: isOffline(error))
        }
        guard let http = response as? HTTPURLResponse, http.statusCode == 200,
              http.url == nil || http.url == url else { return .later(offline: false) }
        return answer(to: data)
    }

    /// Posts a request; true when the service says it kept the report.
    static func post(_ request: Data, to url: URL, configuration: URLSessionConfiguration = privateConfiguration) async -> Bool {
        await send(request, to: url, configuration: configuration) == .sent
    }

    /// What Send uploads with: nil when no service is configured.
    static func uploader(url: String = url, configuration: URLSessionConfiguration = privateConfiguration) -> ((Data) async -> FeedbackAnswer)? {
        guard !url.isEmpty, let target = URL(string: url) else { return nil }
        return { await send($0, to: target, configuration: configuration) }
    }
}

/// One request whose answer is never larger than `limit`: reading stops there, whatever the server
/// goes on sending. `redirect` says where a redirect may go (nil: nowhere; the redirect itself is
/// then the answer). It has a session and delegate of its own on every platform, because
/// swift-corelibs-foundation never asks a per-task delegate about a redirect, nor one that
/// implements the async form of the method, and follows it (FeedbackRedirectTests).
final class LimitedRequest: NSObject, URLSessionDataDelegate, @unchecked Sendable {
    struct TooLarge: Error {}

    private let limit: Int
    private let redirect: (URLRequest) -> URLRequest?
    // Set before the task starts, then used only on the session's serial delegate queue.
    private var data = Data()
    private var response: URLResponse?
    private var continuation: CheckedContinuation<(Data, URLResponse), Error>?

    private init(limit: Int, redirect: @escaping (URLRequest) -> URLRequest?) {
        self.limit = limit
        self.redirect = redirect
    }

    static func data(for request: URLRequest, configuration: URLSessionConfiguration, limit: Int,
                     redirect: @escaping (URLRequest) -> URLRequest?) async throws -> (Data, URLResponse) {
        let reader = LimitedRequest(limit: limit, redirect: redirect)
        let session = URLSession(configuration: configuration, delegate: reader, delegateQueue: nil)
        defer { session.finishTasksAndInvalidate() }
        return try await withCheckedThrowingContinuation { continuation in
            reader.continuation = continuation
            session.dataTask(with: request).resume()
        }
    }

    private func finish(_ result: Result<(Data, URLResponse), Error>) {
        continuation?.resume(with: result)
        continuation = nil
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
                    newRequest request: URLRequest, completionHandler: @escaping (URLRequest?) -> Void) {
        self.response = response
        data = Data()
        completionHandler(redirect(request))
    }

    func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive response: URLResponse,
                    completionHandler: @escaping (URLSession.ResponseDisposition) -> Void) {
        self.response = response
        completionHandler(.allow)
    }

    func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive data: Data) {
        guard continuation != nil else { return }  // already too large; the cancel is on its way
        guard self.data.count + data.count <= limit else {
            self.data = Data()
            finish(.failure(TooLarge()))
            dataTask.cancel()
            return
        }
        self.data.append(data)
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
        if let error {
            finish(.failure(error))
        } else if let response = response ?? task.response {
            finish(.success((data, response)))
        } else {
            finish(.failure(URLError(.badServerResponse)))
        }
    }
}

/// "How bad is it?" (MAC-116): the sender's own optional answer, sent as "impact". Nothing is chosen
/// at first, a second click clears the choice, and it is never remembered. Not a priority: users
/// know how much a problem hurts them, not how it ranks.
enum FeedbackImpact: String, CaseIterable, Sendable {
    case blocked, annoying, idea

    var title: String {
        switch self {
        case .blocked: return "Can't work"
        case .annoying: return "Annoying"
        case .idea: return "Just an idea"
        }
    }

    /// The choice after a click on `clicked`: that one, or none when it was already chosen.
    static func choice(after clicked: FeedbackImpact, current: FeedbackImpact?) -> FeedbackImpact? {
        current == clicked ? nil : clicked
    }
}

/// A screenshot or file the user pasted or dropped on Send Feedback.
struct FeedbackAttachment: Identifiable, Equatable {
    let id = UUID()
    var name: String
    var data: Data
    var isImage: Bool { FeedbackAttachments.imageExtensions.contains((name as NSString).pathExtension.lowercased()) }
}

/// Send Feedback's attachments: images and text only (the developer never gets programs or archives
/// from strangers), 12 MB in all (the service's zip limit), each named by its bare file name.
struct FeedbackAttachments {
    static let imageExtensions: Set<String> = ["png", "jpg", "jpeg", "gif", "bmp", "heic"]
    static let textExtensions: Set<String> = ["txt", "log", "json", "xml", "md", "csv"]
    static var allowedExtensions: Set<String> { imageExtensions.union(textExtensions) }
    static let maxBytes = FeedbackService.maxZipBytes

    private(set) var items: [FeedbackAttachment] = []
    /// Why the last paste or drop was left out, if it was; a file added successfully clears it.
    private(set) var note: String?
    private var pasted = 0

    /// The last part of a name, with no folder: both / and \ end a folder, and "." or ".." is no name.
    static func fileName(_ raw: String) -> String {
        let last = raw.split(whereSeparator: { $0 == "/" || $0 == "\\" }).last.map(String.init) ?? ""
        return last == "." || last == ".." ? "" : last
    }

    var totalBytes: Int { items.reduce(0) { $0 + $1.data.count } }

    /// A pasted image: "pasted-1.png", "pasted-2.png", …
    @discardableResult mutating func addPastedImage(_ png: Data) -> Bool {
        pasted += 1
        return add(name: "pasted-\(pasted).png", data: png)
    }

    /// Why a file of this name and size can't be added, or nil when it can.
    func refusal(name: String, size: Int) -> String? {
        guard Self.allowedExtensions.contains((name as NSString).pathExtension.lowercased()) else {
            return FeedbackText.notAllowed(name)
        }
        guard totalBytes + size <= Self.maxBytes else { return FeedbackText.tooBig(name) }
        return nil
    }

    /// A dropped file, by its own name (made unique), if it may be sent.
    @discardableResult mutating func add(name rawName: String, data: Data) -> Bool {
        let name = Self.fileName(rawName)
        if let why = refusal(name: name, size: data.count) {
            note = why
            return false
        }
        let ext = (name as NSString).pathExtension
        // A file name may have 255 bytes at most, also with "-2" added.
        var stem = (name as NSString).deletingPathExtension
        while stem.utf8.count > 200 { stem.removeLast() }
        var unique = ext.isEmpty ? stem : "\(stem).\(ext)"
        var n = 2
        while items.contains(where: { $0.name.caseInsensitiveCompare(unique) == .orderedSame }) {
            unique = "\(stem)-\(n).\(ext)"
            n += 1
        }
        items.append(FeedbackAttachment(name: unique, data: data))
        note = nil
        return true
    }

    /// A file from disk: its type and size are checked before it is read, so a huge file never loads.
    @discardableResult mutating func add(fileAt url: URL) -> Bool {
        let name = Self.fileName(url.lastPathComponent)
        let values = try? url.resourceValues(forKeys: [.isRegularFileKey, .fileSizeKey])
        if let why = refusal(name: name, size: values?.fileSize ?? 0) {
            note = why
            return false
        }
        guard values?.isRegularFile == true, let data = try? Data(contentsOf: url) else {
            note = FeedbackText.notAllowed(name)
            return false
        }
        return add(name: name, data: data)
    }

    mutating func remove(_ id: UUID) { items.removeAll { $0.id == id } }
}

/// Send Feedback's text. The feedback service knows the app as Inkpad++; what the user
/// reads names this build (MAC-66).
enum FeedbackText {
    static let menu = "Send Feedback…"
    static let title = "Send Feedback"
    static var intro: String { "Tell us what happened, what you expected, or what you'd like \(AppName.display) to do." }
    static let placeholder = "Your message"
    static let hint = "Paste screenshots here, or drop images and text files (logs, .txt, .json, .xml) on this window."
    static let remove = "Remove"
    static var includeLogs: String { "Include \(AppName.display)'s logs" }
    static var includeScreenshot: String { "Include a screenshot of the \(AppName.display) window" }
    static let send = "Send"
    static let cancel = "Cancel"
    static let bodyMore = "(the whole message is in the attached zip)"
    static let sentDirect = "Feedback sent. Thank you!"
    static let sending = "Sending…"
    static let contact = "Your name or email (optional)"
    static let contactHint = "Lets the developer know who sent this and reply. Remembered for next time."
    static let impact = "How bad is it? (optional)"

    // MAC-88: the status area while sending.
    static let packing = "Packing your report…"
    static func uploading(_ size: String) -> String { "Uploading \(size) to the feedback service…" }
    static func step(_ n: Int, of total: Int, _ text: String) -> String { "Step \(n) of \(total): \(text)" }
    static func elapsedShort(_ seconds: Int) -> String { "\(seconds) s" }
    static func elapsed(_ seconds: Int) -> String {
        "\(seconds) s so far. On a slow connection this can take up to a minute."
    }
    static let sent = "✓ Sent. Thank you."
    static let sentDetail = "The developer has it now. This closes by itself."

    static func attached(_ zip: String) -> String { "Attached: \(zip)" }
    static func failed(_ error: String) -> String { "Feedback could not be prepared (\(error))." }
    // MAC-117: sending later.
    static let savedForLater = "Saved. It will be sent when you're online."
    static func refused(_ reason: String) -> String {
        "The feedback service didn't take it (\(reason)). You can send it by email instead."
    }
    static var tooBigForService: String { "bigger than \(FeedbackService.maxZipBytes / (1024 * 1024)) MB" }
    static func notKept(full: Bool) -> String {
        full ? "It couldn't be sent, and no more can wait (at most \(FeedbackOutbox.maxItems) reports and \(FeedbackOutbox.maxBytes / (1024 * 1024)) MB). You can send it by email instead."
             : "It couldn't be sent. You can send it by email instead."
    }
    static let sendByEmailInstead = "Send by Email Instead"
    static let waitingTitle = "Waiting to be sent"
    static let sendNow = "Send Now"
    static let sendByEmail = "Send by Email"
    static let delete = "Delete"
    static let tooManyTries = "Not sent after 10 tries."
    static let expired = "Not sent within 14 days."
    static let unreadable = "The saved report can't be read any more."
    /// A kept report in the list: its first words, when it was written, and why it stopped, if it did.
    static func waitingLine(_ item: FeedbackOutbox.Item) -> String {
        let format = DateFormatter()
        format.dateStyle = .medium
        format.timeStyle = .short
        let words = item.preview.isEmpty ? "(no text)" : item.preview
        return "\(words) — \(format.string(from: item.written))" + (item.problem.map { "\n\($0)" } ?? "")
    }

    static func sentByEmail(_ zip: String) -> String {
        "Gmail is open with your feedback. Drag \(zip) into the email, then send it."
    }
    static func notAllowed(_ file: String) -> String {
        let types = (FeedbackAttachments.textExtensions.sorted().map { "." + $0 }).joined(separator: ", ")
        return "\(file) isn't attached: only images and text files (\(types)) can be sent."
    }
    static func tooBig(_ file: String) -> String {
        "\(file) isn't attached: attachments are limited to \(FeedbackAttachments.maxBytes / (1024 * 1024)) MB in all."
    }
    /// The note above Send: nothing to do when it goes straight to the service, otherwise how the email works.
    static func how(sendsDirectly: Bool) -> String {
        sendsDirectly
            ? "Send delivers your message, the logs and the screenshot to the \(AppName.display) developer; you don't need to do anything else. Reports are kept in the developer's private store and deleted after 12 months. The logs never contain your files' text or passwords."
            : "Send opens a new email to \(Feedback.address) in Gmail (in Chrome) with your message, and shows a zip with the logs and screenshot: drag it into the email, then send it. The logs never contain your files' text or passwords."
    }
}
